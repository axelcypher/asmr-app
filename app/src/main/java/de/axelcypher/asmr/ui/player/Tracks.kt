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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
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

/** Was das Flyout auslösen kann; das Auswählen eines Sounds übernimmt der umgebende Bildschirm. */
class TrackActions(
    val onToggle: (Int) -> Unit,
    val onVolume: (Int, Float) -> Unit,
    val onVolumeDone: (Int) -> Unit,
    val onRemove: (Int) -> Unit,
    val onPick: (Int) -> Unit,
)

/**
 * Flyout über dem Knopf, in dem es aufgerufen wird: alle Spuren mit Zustand und, bei den Zusatzspuren,
 * Schalter und Lautstärke.
 */
@Composable
fun TracksFlyout(engine: PlaybackEngine, coverUrl: (ItemDto) -> String?, onPick: (Int) -> Unit, onDismiss: () -> Unit) {
    val player by engine.player.collectAsStateWithLifecycle()
    val layers by engine.layers.collectAsStateWithLifecycle()
    val actions = remember(engine, onPick, onDismiss) {
        TrackActions(
            onToggle = engine::toggleLayer,
            onVolume = engine::setLayerVolume,
            onVolumeDone = engine::saveLayerVolume,
            onRemove = engine::clearLayer,
            onPick = {
                onDismiss()
                onPick(it)
            },
        )
    }
    val gap = with(LocalDensity.current) { 16.dp.roundToPx() }
    Popup(
        popupPositionProvider = remember(gap) { AboveAnchor(gap) },
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Surface(
            Modifier.padding(horizontal = 8.dp).widthIn(max = 440.dp).fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shadowElevation = 12.dp,
        ) {
            TracksPanel(player, layers, coverUrl, actions)
        }
    }
}

/** Mittig im Fenster, direkt über dem Knopf; passt es dort nicht, so weit oben wie möglich. */
private class AboveAnchor(private val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ) = IntOffset(
        x = ((windowSize.width - popupContentSize.width) / 2).coerceAtLeast(0),
        y = (anchorBounds.top - gap - popupContentSize.height).coerceAtLeast(0),
    )
}

@Composable
fun TracksPanel(
    player: PlayerState,
    layers: List<LayerState?>,
    coverUrl: (ItemDto) -> String?,
    actions: TrackActions,
    modifier: Modifier = Modifier,
) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp)) {
        Text(playingLabel(playingCount(player, layers)), style = MaterialTheme.typography.titleMedium)

        TrackRow(1, player.current, player.status, coverUrl, Modifier.padding(vertical = 12.dp))

        layers.forEachIndexed { slot, layer ->
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            if (layer == null) {
                EmptyTrackRow(trackNumber(slot), onClick = { actions.onPick(slot) })
            } else {
                LayerRow(slot, layer, coverUrl, actions)
            }
        }
    }
}

@Composable
private fun LayerRow(slot: Int, layer: LayerState, coverUrl: (ItemDto) -> String?, actions: TrackActions) {
    val number = trackNumber(slot)
    Column(Modifier.padding(top = 12.dp, bottom = 4.dp)) {
        TrackRow(number, layer.item, layer.status, coverUrl) {
            Switch(
                checked = layer.enabled,
                onCheckedChange = { actions.onToggle(slot) },
                modifier = Modifier.semantics { contentDescription = "Spur $number an oder aus" },
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            SlimSlider(
                value = layer.volume,
                onValueChange = { actions.onVolume(slot, it) },
                onValueChangeFinished = { actions.onVolumeDone(slot) },
                active = layer.enabled,
                modifier = Modifier.weight(1f).semantics { contentDescription = "Lautstärke Spur $number" },
            )
            Text(
                "${(layer.volume * 100).roundToInt()} %",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier.padding(start = 12.dp).widthIn(min = 40.dp),
            )
            IconButton(onClick = { actions.onPick(slot) }) {
                Icon(AppIcons.Swap, "Sound für Spur $number wechseln", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = { actions.onRemove(slot) }) {
                Icon(AppIcons.Close, "Spur $number entfernen", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Nummer, Cover, Titel und Zustand einer Spur; rechts Platz für einen Schalter. */
@Composable
private fun TrackRow(
    number: Int,
    item: ItemDto?,
    status: TrackStatus,
    coverUrl: (ItemDto) -> String?,
    modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit = {},
) {
    val playing = item != null && status == TrackStatus.Playing
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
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
            }
        }
        trailing()
    }
}

@Composable
private fun EmptyTrackRow(number: Int, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .heightIn(min = 60.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TrackNumber(number, playing = false)
        Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
            Icon(AppIcons.Add, null, tint = MaterialTheme.colorScheme.primary)
        }
        Text(
            "Spur $number hinzufügen",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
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
fun TracksIconButton(count: Int, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.semantics { stateDescription = playingLabel(count) }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val color = if (count > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            Icon(AppIcons.Layers, "Spuren", tint = color)
            Text("$count", style = MaterialTheme.typography.labelLarge, color = color, modifier = Modifier.padding(start = 2.dp))
        }
    }
}
