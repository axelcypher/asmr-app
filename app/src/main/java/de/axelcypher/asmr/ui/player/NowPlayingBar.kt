package de.axelcypher.asmr.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.playback.PlaybackEngine
import de.axelcypher.asmr.playback.PlayerState
import de.axelcypher.asmr.playback.TrackStatus
import de.axelcypher.asmr.ui.AppIcons
import de.axelcypher.asmr.ui.library.Cover

enum class Tab { Library, Profile }

/**
 * Untere Leiste: sobald etwas geladen ist, oben der laufende Track (öffnet den Player) mit
 * Spuren-Knopf und Play/Pause, darunter die Navigation.
 */
@Composable
fun NowPlayingBar(
    engine: PlaybackEngine,
    coverUrl: (ItemDto) -> String?,
    tab: Tab,
    onTab: (Tab) -> Unit,
    onOpenPlayer: () -> Unit,
    onPickLayer: (Int) -> Unit,
    /** Flyout mit allen Spuren; der Zustand liegt außen, damit es nach dem Aussuchen wieder aufgeht. */
    tracksOpen: Boolean,
    onTracksOpen: (Boolean) -> Unit,
    /** Eigene Höhe, wie zuletzt gemessen. */
    height: Dp,
    modifier: Modifier = Modifier,
) {
    val player by engine.player.collectAsStateWithLifecycle()
    Column(
        modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .navigationBarsPadding(),
    ) {
        player.current?.let { item ->
            MiniPlayer(engine, player, item, coverUrl, onOpenPlayer, tracksOpen, onTracks = { onTracksOpen(!tracksOpen) })
            if (tracksOpen) TracksFlyout(engine, coverUrl, height, onPickLayer, onDismiss = { onTracksOpen(false) })
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
        }
        Row(Modifier.fillMaxWidth().height(60.dp), verticalAlignment = Alignment.CenterVertically) {
            TabButton(AppIcons.Library, "Bibliothek", tab == Tab.Library, Modifier.weight(1f)) { onTab(Tab.Library) }
            TabButton(AppIcons.Person, "Profil", tab == Tab.Profile, Modifier.weight(1f)) { onTab(Tab.Profile) }
        }
    }
}

@Composable
private fun MiniPlayer(
    engine: PlaybackEngine,
    player: PlayerState,
    item: ItemDto,
    coverUrl: (ItemDto) -> String?,
    onOpenPlayer: () -> Unit,
    tracksOpen: Boolean,
    onTracks: () -> Unit,
) {
    val timer by engine.sleepTimer.collectAsStateWithLifecycle()
    val layers by engine.layers.collectAsStateWithLifecycle()
    val extras = layers.filter { it?.status == TrackStatus.Playing }
        .takeIf { it.isNotEmpty() }?.joinToString(" · ", prefix = "+ ") { it!!.item.title }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = "Player öffnen", onClick = onOpenPlayer)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(coverUrl(item), AppIcons.Headphones, Modifier.size(48.dp), RoundedCornerShape(8.dp))
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(item.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            (timer?.let { sleepLabel(it.endsAt, it.isFading).replace("Stopp in", "Noch") } ?: extras ?: item.creator)?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        TracksIconButton(playingCount(player, layers), tracksOpen, onTracks)
        IconButton(onClick = engine::togglePlay) {
            Icon(
                if (player.isPlaying) AppIcons.Pause else AppIcons.Play,
                contentDescription = if (player.isPlaying) "Pause" else "Abspielen",
                modifier = Modifier.size(30.dp),
            )
        }
    }
}

@Composable
private fun TabButton(icon: ImageVector, label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, contentDescription = null, tint = color)
        Text(label, style = MaterialTheme.typography.labelSmall, color = color)
    }
}
