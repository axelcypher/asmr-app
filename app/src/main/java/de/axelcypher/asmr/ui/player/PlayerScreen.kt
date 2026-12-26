package de.axelcypher.asmr.ui.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.playback.PlaybackEngine
import de.axelcypher.asmr.playback.PlayerState
import de.axelcypher.asmr.playback.SleepTimerState
import de.axelcypher.asmr.playback.TrackStatus
import de.axelcypher.asmr.ui.AppIcons
import de.axelcypher.asmr.ui.formatDuration
import de.axelcypher.asmr.ui.library.Cover
import kotlinx.coroutines.delay

@Composable
fun PlayerScreen(
    engine: PlaybackEngine,
    coverUrl: (ItemDto) -> String?,
    onClose: () -> Unit,
    onCreator: (String) -> Unit,
    onFavorite: (ItemDto) -> Unit,
    /** Sound für eine Zusatzspur aussuchen (Platz 0 ist Spur 2). */
    onPickLayer: (Int) -> Unit,
    tracksOpen: Boolean,
    onTracksOpen: (Boolean) -> Unit,
) {
    val player by engine.player.collectAsStateWithLifecycle()
    val timer by engine.sleepTimer.collectAsStateWithLifecycle()
    var showTimerSheet by remember { mutableStateOf(false) }
    var blackScreen by rememberSaveable { mutableStateOf(false) }

    BackHandler(onBack = onClose)

    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    LaunchedEffect(engine) {
        while (true) {
            position = engine.positionMs
            duration = engine.durationMs ?: 0L
            delay(500)
        }
    }

    val item = player.current
    var barHeight by remember { mutableStateOf(0.dp) }
    val density = LocalDensity.current
    Column(Modifier.fillMaxSize().scrim(tracksOpen && item != null).statusBarsPadding()) {
        val landscape = isLandscape()
        val closeButton: @Composable (Modifier) -> Unit = { modifier ->
            IconButton(onClick = onClose, modifier = modifier) { Icon(AppIcons.ArrowDown, contentDescription = "Zur Bibliothek") }
        }
        if (!landscape) closeButton(Modifier.padding(start = 8.dp, top = 4.dp))

        val controls: @Composable () -> Unit = {
            if (item != null) TitleRow(item, onCreator, onFavorite) else Text("Nichts ausgewählt", style = MaterialTheme.typography.titleLarge)
            SeekBar(position, duration, onSeek = engine::seekTo)
            Transport(engine, player.isPlaying)
            Modes(engine, player, timer, onTimer = { showTimerSheet = true }, onBlack = { blackScreen = true })
        }
        BoxWithConstraints(Modifier.weight(1f)) {
            if (landscape) {
                // Querformat: Cover links, Steuerung rechts.
                Row(Modifier.padding(start = 8.dp, end = 24.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    closeButton(Modifier)
                    Cover(
                        item?.let(coverUrl),
                        AppIcons.Headphones,
                        Modifier.align(Alignment.CenterVertically).size(min(this@BoxWithConstraints.maxHeight - 32.dp, 420.dp)),
                        RoundedCornerShape(16.dp),
                    )
                    Column(
                        Modifier
                            .weight(1f)
                            .verticalScroll(rememberScrollState())
                            .heightIn(min = this@BoxWithConstraints.maxHeight)
                            .padding(vertical = 12.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) { controls() }
                }
            } else {
                CoverAboveControls(
                    cover = { Cover(item?.let(coverUrl), AppIcons.Headphones, Modifier, RoundedCornerShape(16.dp)) },
                    controls = {
                        Column(
                            Modifier.verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) { controls() }
                    },
                )
            }
        }

        if (item != null) {
            TracksBar(
                engine, player, coverUrl, onPickLayer, tracksOpen, onTracksOpen, barHeight,
                Modifier.onSizeChanged { barHeight = with(density) { it.height.toDp() } },
            )
        } else {
            Spacer(Modifier.navigationBarsPadding())
        }
    }

    if (showTimerSheet) SleepTimerSheet(engine, onDismiss = { showTimerSheet = false })
    if (blackScreen) BlackScreen(onExit = { blackScreen = false })
}

/**
 * Die Steuerung bekommt zuerst ihren Platz (auch bei großer Schrift), das Cover den Rest; bleibt fast
 * nichts übrig, fällt es weg. Erst wenn selbst das nicht reicht, scrollt die Steuerung.
 */
@Composable
private fun CoverAboveControls(cover: @Composable () -> Unit, controls: @Composable () -> Unit) {
    Layout(contents = listOf(cover, controls), modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp)) { (coverPart, controlPart), space ->
        val gap = 16.dp.roundToPx()
        val width = space.maxWidth
        val below = controlPart.first().measure(Constraints(minWidth = width, maxWidth = width, maxHeight = space.maxHeight))
        val side = minOf(width, space.maxHeight - below.height - 2 * gap, 420.dp.roundToPx())
        val above = if (side >= 88.dp.roundToPx()) coverPart.first().measure(Constraints.fixed(side, side)) else null
        val rest = space.maxHeight - below.height - (above?.height ?: 0)
        layout(width, space.maxHeight) {
            if (above == null) {
                below.place(0, rest / 2)
            } else {
                above.place((width - side) / 2, rest / 3)
                below.place(0, space.maxHeight - below.height - rest / 3)
            }
        }
    }
}

@Composable
private fun TitleRow(item: ItemDto, onCreator: (String) -> Unit, onFavorite: (ItemDto) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f)) {
            Text(item.title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            item.creator?.let { creator ->
                Text(
                    creator,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable { onCreator(creator) }.padding(vertical = 4.dp),
                )
            }
            val triggers = item.levels.filterValues { it > 0 }.entries.sortedByDescending { it.value }
            if (triggers.isNotEmpty()) {
                Text(
                    triggers.joinToString("  ·  ") { "${it.key} ${it.value}" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(onClick = { onFavorite(item) }, modifier = Modifier.offset(x = 12.dp)) {
            Icon(
                if (item.isFavorite) AppIcons.Heart else AppIcons.HeartOutline,
                contentDescription = if (item.isFavorite) "Aus Favoriten entfernen" else "Zu Favoriten",
                tint = if (item.isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Hauptsteuerung, symmetrisch um Play/Pause. */
@Composable
private fun Transport(engine: PlaybackEngine, isPlaying: Boolean) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = engine::previous) { Icon(AppIcons.SkipPrevious, "Vorheriger Titel") }
        SeekStepButton(AppIcons.Replay, "15 Sekunden zurück", onClick = engine::seekBack)
        FilledIconButton(onClick = engine::togglePlay, modifier = Modifier.size(72.dp)) {
            Icon(
                if (isPlaying) AppIcons.Pause else AppIcons.Play,
                contentDescription = if (isPlaying) "Pause" else "Abspielen",
                modifier = Modifier.size(40.dp),
            )
        }
        SeekStepButton(AppIcons.Forward, "15 Sekunden vor", onClick = engine::seekForward)
        IconButton(onClick = engine::next) { Icon(AppIcons.SkipNext, "Nächster Titel") }
    }
}

/** Modi in eigener Zeile, jeweils Icon mit Beschriftung. */
@Composable
private fun Modes(engine: PlaybackEngine, player: PlayerState, timer: SleepTimerState?, onTimer: () -> Unit, onBlack: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        ModeButton(AppIcons.Shuffle, "Shuffle", active = player.shuffle, modifier = Modifier.weight(1f), onClick = engine::toggleShuffle)
        ModeButton(
            icon = if (player.repeatMode == Player.REPEAT_MODE_ONE) AppIcons.RepeatOne else AppIcons.Repeat,
            label = when (player.repeatMode) {
                Player.REPEAT_MODE_ONE -> "Loop: Titel"
                Player.REPEAT_MODE_ALL -> "Loop: Alle"
                else -> "Loop"
            },
            active = player.repeatMode != Player.REPEAT_MODE_OFF,
            modifier = Modifier.weight(1f),
            onClick = engine::cycleRepeatMode,
        )
        ModeButton(
            AppIcons.Timer,
            label = timer?.let { sleepLabel(it.endsAt, it.isFading).substringAfter("Stopp in ") } ?: "Timer",
            active = timer != null,
            modifier = Modifier.weight(1f),
            onClick = onTimer,
        )
        ModeButton(AppIcons.Bedtime, "Schwarz", active = false, modifier = Modifier.weight(1f), onClick = onBlack)
    }
}

@Composable
private fun SeekBar(position: Long, duration: Long, onSeek: (Long) -> Unit) {
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }
    val fraction = if (duration > 0) position.toFloat() / duration else 0f
    Column(Modifier.fillMaxWidth()) {
        SlimSlider(
            value = if (dragging) dragValue else fraction.coerceIn(0f, 1f),
            onValueChange = {
                dragging = true
                dragValue = it
            },
            onValueChangeFinished = {
                onSeek((dragValue * duration).toLong())
                dragging = false
            },
            enabled = duration > 0,
        )
        Row(Modifier.fillMaxWidth()) {
            Text(formatDuration(position / 1000.0), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.weight(1f))
            Text(formatDuration(duration / 1000.0), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Kreis-Pfeil mit "15" in der Mitte, wie in gängigen Podcast-Playern. */
@Composable
private fun SeekStepButton(icon: ImageVector, description: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(56.dp)) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = description, modifier = Modifier.size(36.dp))
            Text("15", fontSize = 9.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 3.dp))
        }
    }
}

@Composable
private fun ModeButton(icon: ImageVector, label: String, active: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, contentDescription = null, tint = color)
        Text(label, style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1, softWrap = false)
    }
}

/** Unten fest: zeigt, was gerade läuft, und öffnet das Flyout mit allen Spuren. */
@Composable
private fun TracksBar(
    engine: PlaybackEngine,
    player: PlayerState,
    coverUrl: (ItemDto) -> String?,
    onPick: (Int) -> Unit,
    open: Boolean,
    onOpen: (Boolean) -> Unit,
    height: Dp,
    modifier: Modifier,
) {
    val layers by engine.layers.collectAsStateWithLifecycle()
    val count = playingCount(player, layers)
    val color = if (count > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier.background(MaterialTheme.colorScheme.surfaceContainer).navigationBarsPadding()) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClickLabel = "Spuren anzeigen") { onOpen(!open) }
                .padding(horizontal = 24.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(AppIcons.Layers, contentDescription = null, tint = color)
            Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                Text(playingLabel(count), style = MaterialTheme.typography.bodyLarge, color = color)
                val extra = layers.filterNotNull().filter { it.status == TrackStatus.Playing }.joinToString(" · ") { it.item.title }
                // "+" nur, wenn die Hauptspur (oben zu sehen) auch wirklich läuft.
                val prefix = if (player.status == TrackStatus.Playing) "+ " else ""
                Text(
                    if (extra.isEmpty()) "Spuren anzeigen und dazulegen" else prefix + extra,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(if (open) AppIcons.ArrowDown else AppIcons.ArrowUp, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (open) TracksFlyout(engine, coverUrl, height, onPick, onDismiss = { onOpen(false) })
    }
}

/** Komplett schwarz (OLED aus), Bildschirm bleibt an; doppelt tippen beendet. */
@Composable
private fun BlackScreen(onExit: () -> Unit) {
    val view = LocalView.current
    androidx.compose.runtime.DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    BackHandler(onBack = onExit)
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { onExit() }) },
    ) {
        Text(
            "Doppelt tippen zum Beenden",
            color = Color(0xFF1A1A1A),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.align(Alignment.BottomCenter).padding(32.dp),
        )
    }
}
