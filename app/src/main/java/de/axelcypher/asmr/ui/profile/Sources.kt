package de.axelcypher.asmr.ui.profile

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import de.axelcypher.asmr.api.SourceAccountDto
import de.axelcypher.asmr.api.SourceProvider
import java.text.DateFormat
import java.util.Date

val SourceProvider.label: String
    get() = when (this) {
        SourceProvider.PATREON -> "Patreon"
        SourceProvider.FANSLY -> "Fansly"
    }

/** Anmeldungen des Servers, mit denen er Abo-Inhalte importiert. */
@Composable
fun SourcesSection(
    sources: List<SourceAccountDto>,
    busy: Boolean,
    onConnect: (SourceProvider) -> Unit,
    onDisconnect: (SourceProvider) -> Unit,
) {
    var toDisconnect by remember { mutableStateOf<SourceProvider?>(null) }
    Column(Modifier.fillMaxWidth()) {
        Text("Abo-Inhalte", style = MaterialTheme.typography.titleMedium)
        Text(
            "Für Importe deiner Abos meldet sich der Server mit deinem Konto an. Er speichert nur die Sitzung, kein Passwort.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
        )
        sources.forEach { source ->
            HorizontalDivider()
            Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(source.provider.label)
                    Text(
                        statusText(source),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (source.expired) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (source.connected) {
                    TextButton(onClick = { toDisconnect = source.provider }, enabled = !busy) { Text("Trennen") }
                }
                if (!source.connected || source.expired || !source.verified) {
                    TextButton(onClick = { onConnect(source.provider) }, enabled = !busy) {
                        Text(if (source.connected) "Neu verbinden" else "Verbinden")
                    }
                }
            }
        }
        HorizontalDivider()
    }

    toDisconnect?.let { provider ->
        AlertDialog(
            onDismissRequest = { toDisconnect = null },
            title = { Text("${provider.label} trennen?") },
            text = { Text("Der Server löscht die Sitzung. Schon importierte Clips bleiben.") },
            confirmButton = {
                TextButton(onClick = {
                    onDisconnect(provider)
                    toDisconnect = null
                }) { Text("Trennen") }
            },
            dismissButton = { TextButton(onClick = { toDisconnect = null }) { Text("Abbrechen") } },
        )
    }
}

internal fun statusText(source: SourceAccountDto): String = when {
    !source.connected -> "Nicht verbunden"
    source.expired -> "Anmeldung abgelaufen"
    !source.verified -> "Gespeichert, aber noch nicht bestätigt. Das zeigt der erste Import eines Abo-Beitrags"
    else -> "Verbunden" + source.account?.let { " als $it" }.orEmpty() +
        source.connectedAt?.let { " seit ${DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it))}" }.orEmpty()
}
