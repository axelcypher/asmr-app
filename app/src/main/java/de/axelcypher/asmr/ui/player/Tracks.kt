package de.axelcypher.asmr.ui.player

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.playback.LayerState
import de.axelcypher.asmr.playback.PlaybackEngine
import de.axelcypher.asmr.playback.PlayerState
import de.axelcypher.asmr.playback.TrackStatus
import de.axelcypher.asmr.playback.trackNumber
import de.axelcypher.asmr.ui.AppIcons
import de.axelcypher.asmr.ui.library.Cover
import kotlin.math.roundToInt

/** Wie viele Spuren man gerade hört. */
fun playingCount(player: PlayerState, layers: List<LayerState?>): Int =
    (if (player.current != null && player.status == TrackStatus.Playing) 1 else 0) +
        layers.count { it?.status == TrackStatus.Playing }

fun playingLabel(count: Int) = when (count) {
    0 -> "Keine Spur läuft"
    1 -> "1 Spur läuft"
    else -> "$count Spuren laufen"
}

/** Was das Flyout auslösen kann. */
class TrackActions(
    val onPlayPause: () -> Unit,
    val onClose: () -> Unit,
    val onMainVolume: (Float) -> Unit,
    val onMainVolumeDone: () -> Unit,
    val onToggle: (Int) -> Unit,
    val onVolume: (Int, Float) -> Unit,
    val onVolumeDone: (Int) -> Unit,
    val onRemove: (Int) -> Unit,
    val onRestore: (Int, LayerState) -> Unit,
    val onPick: (Int) -> Unit,
)

/**
 * Flyout, das bündig aus der unteren Leiste wächst: alle Spuren mit Zustand, Lautstärke und Schalter.
 * Muss direkt in der Leiste aufgerufen werden, sie ist der Anker; [barHeight] hält den Platz frei.
 * Das Aussuchen eines Sounds übernimmt der umgebende Bildschirm.
 */
@Composable
fun TracksFlyout(
    engine: PlaybackEngine,
    coverUrl: (ItemDto) -> String?,
    barHeight: Dp,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val player by engine.player.collectAsStateWithLifecycle()
    val layers by engine.layers.collectAsStateWithLifecycle()
    val actions = remember(engine, onPick, onDismiss) {
        TrackActions(
            onPlayPause = engine::togglePlay,
            onClose = onDismiss,
            onMainVolume = engine::setMainVolume,
            onMainVolumeDone = engine::saveMainVolume,
            onToggle = engine::toggleLayer,
            onVolume = engine::setLayerVolume,
            onVolumeDone = engine::saveLayerVolume,
            onRemove = engine::clearLayer,
            onRestore = { slot, layer ->
                engine.setLayer(slot, layer.item, layer.volume)
                if (!layer.enabled) engine.toggleLayer(slot)
            },
            onPick = {
                onDismiss()
                onPick(it)
            },
        )
    }
    val maxHeight = (LocalConfiguration.current.screenHeightDp.dp - barHeight).coerceAtLeast(160.dp)
    Popup(popupPositionProvider = AboveAnchor, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        Surface(
            Modifier.fillMaxWidth().heightIn(max = maxHeight),
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                TracksPanel(player, layers, coverUrl, actions, Modifier.weight(1f, fill = false).widthIn(max = 840.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            }
        }
    }
}

/** Direkt über der Leiste. */
private object AboveAnchor : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ) = IntOffset(x = anchorBounds.left, y = (anchorBounds.top - popupContentSize.height).coerceAtLeast(0))
}

/** Dunkelt ab, solange das Flyout offen ist: ein Tipp daneben schließt es nur. */
fun Modifier.scrim(visible: Boolean) = drawWithContent {
    drawContent()
    if (visible) drawRect(Color.Black.copy(alpha = 0.5f))
}

@Composable
fun TracksPanel(
    player: PlayerState,
    layers: List<LayerState?>,
    coverUrl: (ItemDto) -> String?,
    actions: TrackActions,
    modifier: Modifier = Modifier,
) {
    // Eben entfernte Spuren, solange das Flyout offen ist: für "Rückgängig".
    val removed = remember { mutableStateMapOf<Int, LayerState>() }
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                playingLabel(playingCount(player, layers)),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = actions.onPlayPause) {
                Icon(
                    if (player.isPlaying) AppIcons.Pause else AppIcons.Play,
                    if (player.isPlaying) "Alle Spuren pausieren" else "Alle Spuren abspielen",
                )
            }
            IconButton(onClick = actions.onClose, modifier = Modifier.offset(x = 12.dp)) {
                Icon(AppIcons.ArrowDown, "Schließen", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        TrackLayout(
            title = { TrackRow(1, player.current, player.status, coverUrl) },
            volume = {
                VolumeRow(
                    1, player.volume, active = player.status != TrackStatus.Ended,
                    onChange = actions.onMainVolume, onDone = actions.onMainVolumeDone,
                )
            },
        )
        layers.forEachIndexed { slot, layer ->
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            if (layer == null) {
                val undo = removed[slot]?.takeIf { old -> layers.none { it?.item?.id == old.item.id } }?.let { old -> { actions.onRestore(slot, old) } }
                EmptyTrackRow(trackNumber(slot), onClick = { actions.onPick(slot) }, onUndo = undo)
            } else {
                LayerRow(slot, layer, coverUrl, actions, onRemove = {
                    removed[slot] = layer
                    actions.onRemove(slot)
                })
            }
        }
    }
}

@Composable
private fun LayerRow(
    slot: Int,
    layer: LayerState,
    coverUrl: (ItemDto) -> String?,
    actions: TrackActions,
    onRemove: () -> Unit,
) {
    val number = trackNumber(slot)
    TrackLayout(title = {
        TrackRow(number, layer.item, layer.status, coverUrl, onClick = { actions.onPick(slot) }) {
            Switch(
                checked = layer.enabled,
                onCheckedChange = { actions.onToggle(slot) },
                // Gedämpft: im Dunkeln soll nicht der Schalter am hellsten leuchten.
                colors = SwitchDefaults.colors(
                    checkedTrackColor = MaterialTheme.colorScheme.primaryContainer,
                    checkedThumbColor = MaterialTheme.colorScheme.primary,
                ),
                modifier = Modifier.semantics { contentDescription = "Spur $number an oder aus" },
            )
        }
    }, volume = {
        VolumeRow(
            number, layer.volume, active = layer.enabled,
            onChange = { actions.onVolume(slot, it) },
            onDone = { actions.onVolumeDone(slot) },
        ) {
            IconButton(onClick = onRemove, modifier = Modifier.offset(x = 12.dp)) {
                Icon(AppIcons.Close, "Spur $number entfernen", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    })
}

/** Titelzeile über dem Regler; auf breiten, niedrigen Bildschirmen (Querformat) nebeneinander. */
@Composable
private fun TrackLayout(title: @Composable () -> Unit, volume: @Composable () -> Unit) {
    if (isLandscape()) {
        Row(
            Modifier.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Box(Modifier.weight(1f)) { title() }
            Box(Modifier.weight(1f)) { volume() }
        }
    } else {
        Column(Modifier.padding(top = 8.dp, bottom = 4.dp)) {
            title()
            volume()
        }
    }
}

@Composable
fun isLandscape() = LocalConfiguration.current.let { it.screenWidthDp > it.screenHeightDp }

@Composable
private fun VolumeRow(
    number: Int,
    volume: Float,
    active: Boolean,
    onChange: (Float) -> Unit,
    onDone: () -> Unit,
    /** Ohne Knopf bleibt der Platz frei, damit alle Regler gleich lang sind. */
    trailing: @Composable () -> Unit = { Spacer(Modifier.width(48.dp)) },
) {
    Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        SlimSlider(
            value = volume,
            onValueChange = onChange,
            onValueChangeFinished = onDone,
            active = active,
            modifier = Modifier.weight(1f).semantics { contentDescription = "Lautstärke Spur $number" },
        )
        Text(
            "${(volume * 100).roundToInt()} %",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            textAlign = TextAlign.End,
            modifier = Modifier.padding(start = 12.dp).widthIn(min = 40.dp),
        )
        trailing()
    }
}

/** Nummer, Cover, Titel und Zustand einer Spur; rechts Platz für einen Schalter. */
@Composable
private fun TrackRow(
    number: Int,
    item: ItemDto?,
    status: TrackStatus,
    coverUrl: (ItemDto) -> String?,
    onClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
) {
    val playing = item != null && status == TrackStatus.Playing
    val tap = if (onClick == null) Modifier else Modifier.clickable(onClickLabel = "Sound wechseln", onClick = onClick)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).then(tap), verticalAlignment = Alignment.CenterVertically) {
            TrackNumber(number, playing)
            Cover(item?.let(coverUrl), AppIcons.Music, Modifier.size(44.dp), RoundedCornerShape(8.dp))
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(
                    item?.title ?: "Nichts ausgewählt",
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (playing) PlayingBars()
                    Text(
                        if (item == null) "Spur $number" else status.label,
                        style = MaterialTheme.typography.bodySmall,
                        color = when {
                            playing -> MaterialTheme.colorScheme.primary
                            status == TrackStatus.Error -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                    )
                    if (onClick != null) {
                        Icon(AppIcons.Swap, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        trailing()
    }
}

@Composable
private fun EmptyTrackRow(number: Int, onClick: () -> Unit, onUndo: (() -> Unit)?) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClickLabel = "Sound für Spur $number aussuchen", onClick = onClick)
            .heightIn(min = 60.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TrackNumber(number, playing = false)
        Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
            Icon(AppIcons.Add, null, tint = MaterialTheme.colorScheme.primary)
        }
        Text(
            if (onUndo == null) "Spur $number hinzufügen" else "Leer",
            style = MaterialTheme.typography.bodyLarge,
            color = if (onUndo == null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
        )
        if (onUndo != null) TextButton(onClick = onUndo) { Text("Rückgängig") }
    }
}

@Composable
private fun TrackNumber(number: Int, playing: Boolean) = Text(
    "$number",
    style = MaterialTheme.typography.titleMedium,
    color = if (playing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.width(24.dp),
)

val TrackStatus.label
    get() = when (this) {
        TrackStatus.Playing -> "Läuft"
        TrackStatus.Loading -> "Lädt …"
        TrackStatus.Paused -> "Pausiert"
        TrackStatus.Off -> "Aus"
        TrackStatus.Ended -> "Zu Ende"
        TrackStatus.Error -> "Kann nicht abgespielt werden"
    }

/** Drei hüpfende Balken; nur im offenen Flyout, damit nachts nichts dauerhaft animiert. */
@Composable
private fun PlayingBars() {
    val color = MaterialTheme.colorScheme.primary
    val transition = rememberInfiniteTransition(label = "Balken")
    // Verschiedene Startwerte, damit es auch bei abgeschalteten Animationen nach Pegel aussieht.
    val heights = listOf(Triple(420, 0.6f, 0.25f), Triple(560, 0.4f, 1f), Triple(490, 0.8f, 0.3f)).map { (millis, from, to) ->
        transition.animateFloat(from, to, infiniteRepeatable(tween(millis), RepeatMode.Reverse), label = "Balken $millis")
    }
    Canvas(Modifier.size(12.dp)) {
        val bar = size.width / 5
        heights.forEachIndexed { index, height -> drawBar(color, bar, index, height.value) }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawBar(color: Color, bar: Float, index: Int, height: Float) =
    drawRoundRect(
        color,
        topLeft = Offset(index * 2 * bar, size.height * (1 - height)),
        size = Size(bar, size.height * height),
        cornerRadius = CornerRadius(bar / 2),
    )

/** Kompakter Knopf in der Leiste: Symbol und Zahl der laufenden Spuren. */
@Composable
fun TracksIconButton(count: Int, open: Boolean, onClick: () -> Unit) {
    val color = if (count > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .clip(CircleShape)
            .clickable(onClickLabel = "Spuren anzeigen", role = Role.Button, onClick = onClick)
            .semantics { stateDescription = "${playingLabel(count)}, ${if (open) "geöffnet" else "geschlossen"}" }
            .heightIn(min = 48.dp)
            .padding(start = 10.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(AppIcons.Layers, "Spuren", tint = color)
        Text("$count", style = MaterialTheme.typography.titleSmall, color = color, modifier = Modifier.padding(start = 6.dp))
        Icon(if (open) AppIcons.ArrowDown else AppIcons.ArrowUp, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
