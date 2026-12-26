package de.axelcypher.asmr.ui.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import de.axelcypher.asmr.api.ItemDto
import de.axelcypher.asmr.api.playedSeconds
import de.axelcypher.asmr.playback.trackNumber
import de.axelcypher.asmr.ui.AppIcons
import de.axelcypher.asmr.ui.formatDuration
import de.axelcypher.asmr.ui.library.Cover
import kotlinx.coroutines.delay

/**
 * Sound für den Platz [slot] aussuchen: ohne Suchtext die Ambiente-Sounds, sonst die ganze Bibliothek.
 * [load] liefert die Liste zu einem Suchtext und fällt ohne Server auf Heruntergeladenes zurück.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LayerPickerSheet(
    slot: Int,
    load: suspend (query: String) -> LayerSounds,
    /** Nummer der Spur, auf der ein Sound schon liegt; die Hauptspur (1) ist nicht wählbar. */
    trackOf: (ItemDto) -> Int?,
    coverUrl: (ItemDto) -> String?,
    onPick: (ItemDto) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        LayerPicker(slot, load, trackOf, coverUrl, onPick, Modifier.fillMaxHeight(0.85f).navigationBarsPadding().imePadding())
    }
}

@Composable
fun LayerPicker(
    slot: Int,
    load: suspend (query: String) -> LayerSounds,
    /** Nummer der Spur, auf der ein Sound schon liegt; die Hauptspur (1) ist nicht wählbar. */
    trackOf: (ItemDto) -> Int?,
    coverUrl: (ItemDto) -> String?,
    onPick: (ItemDto) -> Unit,
    modifier: Modifier = Modifier,
) {
    var query by remember { mutableStateOf("") }
    var sounds by remember { mutableStateOf<LayerSounds?>(null) }
    LaunchedEffect(query) {
        if (query.isNotEmpty()) delay(SEARCH_DEBOUNCE_MS)
        sounds = load(query.trim())
    }

    Column(modifier.fillMaxWidth()) {
        Text(
            "Sound für Spur ${trackNumber(slot)}",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Ganze Bibliothek durchsuchen") },
            leadingIcon = { Icon(AppIcons.Search, null) },
            trailingIcon = {
                if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(AppIcons.Close, "Suche leeren") }
            },
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
        )
        val shown = sounds?.items
        if (sounds?.offline == true) {
            Text(
                "Bibliothek nicht erreichbar, nur Heruntergeladenes",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
            )
        }
        when {
            shown == null -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            shown.isEmpty() -> Text(
                if (query.isBlank() && sounds?.offline != true) "Noch keine Ambiente-Sounds. Such oben nach einem beliebigen Track." else "Nichts gefunden.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
            )
            else -> LazyColumn(Modifier.fillMaxWidth()) {
                items(shown, key = { it.id }) { item -> SoundRow(item, coverUrl(item), trackOf(item), onClick = { onPick(item) }) }
            }
        }
    }
}

@Composable
private fun SoundRow(item: ItemDto, coverUrl: String?, track: Int?, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = track != 1, onClick = onClick).padding(horizontal = 24.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(coverUrl, AppIcons.Music, Modifier.size(48.dp), RoundedCornerShape(8.dp))
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            Text(item.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val details = listOfNotNull(item.creator, item.playedSeconds?.let(::formatDuration))
            if (details.isNotEmpty()) {
                Text(
                    details.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (track != null) {
            Text("Auf Spur $track", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
}

/** Auswahl für eine Zusatzspur; [offline]: der Server fehlt, es sind nur die Downloads. */
data class LayerSounds(val items: List<ItemDto>, val offline: Boolean = false)

private const val SEARCH_DEBOUNCE_MS = 300L
