package de.axelcypher.asmr.ui.profile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.axelcypher.asmr.BuildConfig
import de.axelcypher.asmr.api.UserDto
import de.axelcypher.asmr.data.settings.UpdateChannel
import de.axelcypher.asmr.ui.AppIcons
import de.axelcypher.asmr.update.AppUpdate
import kotlinx.coroutines.launch

private const val MIN_PASSWORD_LENGTH = 10

/** Alles auf der Profilseite, was nicht zum Konto gehört: Downloads, Importe und App-Updates. */
class AppSection(
    val downloads: Int,
    val runningImports: Int,
    val channel: UpdateChannel,
    val update: AppUpdate?,
    val isDownloadingUpdate: Boolean,
    val onDownloads: () -> Unit,
    val onImports: () -> Unit,
    val onChannel: (UpdateChannel) -> Unit,
    val onCheckUpdate: () -> Unit,
    val onInstallUpdate: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileScreen(viewModel: ProfileViewModel, app: AppSection, onClose: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) { viewModel.messages.collect { snackbar.showSnackbar(it) } }
    BackHandler(onBack = onClose)

    val context = LocalContext.current
    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        onPauseOrDispose {}
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Profil") },
                navigationIcon = { IconButton(onClick = onClose) { Icon(AppIcons.ArrowBack, contentDescription = "Zurück") } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
        ) {
            val me = state.me
            if (me != null) ProfileHeader(me)

            SectionLabel("Inhalte")
            ProfileRow("Heruntergeladen", if (app.downloads == 1) "1 Track" else "${app.downloads} Tracks", onClick = app.onDownloads) { Chevron() }
            ProfileRow(
                "Importe",
                when (app.runningImports) {
                    0 -> "Gerade läuft keiner"
                    1 -> "1 läuft"
                    else -> "${app.runningImports} laufen"
                },
                onClick = app.onImports,
            ) { Chevron() }

            SectionDivider()
            SectionLabel("App")
            UpdateRows(app)

            SectionDivider()
            SectionLabel("Konto")
            if (me != null) PasswordSection(hasPassword = me.hasPassword, busy = state.isBusy, onChange = viewModel::changePassword)
            ProfileRow("Abmelden", onClick = viewModel::logout)

            if (state.sources.isNotEmpty()) {
                SectionDivider()
                SourcesSection(state.sources, state.isBusy, onConnect = { context.startActivity(SourceLoginActivity.intent(context, it)) }, onDisconnect = viewModel::disconnectSource)
            }
            if (me != null && me.isAdmin) {
                SectionDivider()
                AdminSection(me, state.users, state.isBusy, viewModel)
            }

            SectionDivider()
            DiagnosticsSection()
        }
    }
}

@Composable
private fun ProfileHeader(me: UserDto) {
    val name = me.displayName ?: me.username
    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp)) {
        Text(name, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Light)
        val details = listOfNotNull("@${me.username}".takeIf { name != me.username }, "Admin".takeIf { me.isAdmin })
        if (details.isNotEmpty()) {
            Text(
                details.joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun SectionLabel(text: String) = Text(
    text,
    style = MaterialTheme.typography.titleSmall,
    color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp).semantics { heading() },
)

@Composable
private fun SectionDivider() = HorizontalDivider(
    Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
)

@Composable
private fun Chevron(modifier: Modifier = Modifier) =
    Icon(AppIcons.ArrowRight, null, modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)

/** Eine Zeile der Profilseite: Titel, darunter ein Zustand, rechts Platz für Knopf oder Pfeil. */
@Composable
internal fun ProfileRow(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    subtitleColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
) {
    Row(
        modifier
            .fillMaxWidth()
            .then(if (onClick == null) Modifier else Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick))
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = titleColor)
            if (!subtitle.isNullOrEmpty()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = subtitleColor)
        }
        trailing()
    }
}

@Composable
private fun UpdateRows(app: AppSection) {
    val nightly = app.channel == UpdateChannel.NIGHTLY
    ProfileRow("Update-Kanal", if (nightly) "Jede neue Änderung sofort" else "Nur fertige Versionen") {
        ChannelSwitch(app.channel, app.onChannel)
    }
    val installed = "Installiert: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
    ProfileRow("Nach Updates suchen", installed, onClick = app.onCheckUpdate)
    if (app.update != null) {
        ProfileRow("Update verfügbar", app.update.versionName) {
            if (app.isDownloadingUpdate) {
                CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), strokeWidth = 3.dp)
            } else {
                TextButton(onClick = app.onInstallUpdate) { Text("Installieren") }
            }
        }
    }
}

/** Flacher Umschalter: sichtbar 32 dp hoch, Tippfläche 48 dp. */
@Composable
private fun ChannelSwitch(selected: UpdateChannel, onSelect: (UpdateChannel) -> Unit) {
    val track = MaterialTheme.colorScheme.surfaceVariant
    Row(
        Modifier
            .selectableGroup()
            .drawBehind {
                val height = 32.dp.toPx()
                drawRoundRect(track, Offset(0f, (size.height - height) / 2), Size(size.width, height), CornerRadius(height / 2))
            },
    ) {
        listOf(UpdateChannel.STABLE to "Stabil", UpdateChannel.NIGHTLY to "Nightly").forEach { (channel, label) ->
            val active = channel == selected
            Box(
                Modifier
                    .height(48.dp)
                    .clip(CircleShape)
                    .selectable(active, role = Role.RadioButton) { if (!active) onSelect(channel) },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .height(32.dp)
                        .clip(CircleShape)
                        .background(if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Bildfehler und ein Test, der ein Cover am Cache vorbei über denselben Bildlader lädt. */
@Composable
private fun DiagnosticsSection() {
    val context = LocalContext.current
    val container = (context.applicationContext as de.axelcypher.asmr.AsmrApp).container
    val errors by container.imageErrors.collectAsStateWithLifecycle()
    var result by remember { mutableStateOf<String?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    SectionLabel("Diagnose")
    ProfileRow("Bild testen", if (errors.isEmpty()) "Letzte Bildfehler: keine" else "Letzte Bildfehler:", onClick = {
        result = "Läuft …"
        scope.launch {
            result = runCatching {
                val session = container.sessionStore.current() ?: return@runCatching "Nicht angemeldet"
                val home = container.asmrClient.home()
                val item = (home.favorites + home.ambient).firstOrNull { it.hasCover }
                    ?: return@runCatching "Kein Track mit Cover in der Übersicht"
                val url = de.axelcypher.asmr.data.api.AsmrClient.coverUrl(session.serverUrl, item.id)
                val request = coil3.request.ImageRequest.Builder(context)
                    .data(url)
                    .memoryCachePolicy(coil3.request.CachePolicy.DISABLED)
                    .diskCachePolicy(coil3.request.CachePolicy.DISABLED)
                    .build()
                when (val r = coil3.SingletonImageLoader.get(context).execute(request)) {
                    is coil3.request.SuccessResult -> "OK: ${r.image.width}×${r.image.height} von $url"
                    is coil3.request.ErrorResult -> "Fehler bei $url: ${r.throwable}"
                }
            }.getOrElse { "Fehler: $it" }
        }
    })
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        errors.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        result?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

/** Zeile, die beim Antippen das Formular aufklappt. */
@Composable
private fun PasswordSection(hasPassword: Boolean, busy: Boolean, onChange: (String?, String, () -> Unit) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    ProfileRow(
        if (hasPassword) "Passwort ändern" else "Passwort festlegen",
        if (hasPassword) null else "Dein Konto meldet sich per SSO an. Mit einem Passwort geht es auch ohne.",
        modifier = Modifier.semantics { stateDescription = if (open) "Ausgeklappt" else "Eingeklappt" },
        onClick = { open = !open },
    ) { Chevron(Modifier.rotate(if (open) 90f else 0f)) }
    if (open) PasswordForm(hasPassword, busy) { current, new -> onChange(current, new) { open = false } }
}

@Composable
private fun PasswordForm(hasPassword: Boolean, busy: Boolean, onSave: (String?, String) -> Unit) {
    var current by remember { mutableStateOf("") }
    var new by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    val mismatch = repeat.isNotEmpty() && new != repeat
    val tooShort = new.isNotEmpty() && new.length < MIN_PASSWORD_LENGTH
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (hasPassword) PasswordField("Aktuelles Passwort", current) { current = it }
        PasswordField("Neues Passwort", new, error = if (tooShort) "Mindestens $MIN_PASSWORD_LENGTH Zeichen" else null) { new = it }
        PasswordField("Wiederholen", repeat, error = if (mismatch) "Stimmt nicht überein" else null) { repeat = it }
        Button(
            onClick = { onSave(current.takeIf { hasPassword }, new) },
            enabled = !busy && new.length >= MIN_PASSWORD_LENGTH && new == repeat && (!hasPassword || current.isNotEmpty()),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Speichern") }
    }
}

@Composable
private fun AdminSection(me: UserDto, users: List<UserDto>, busy: Boolean, viewModel: ProfileViewModel) {
    var showCreate by remember { mutableStateOf(false) }
    var toDelete by remember { mutableStateOf<UserDto?>(null) }
    SectionLabel("Verwaltung")
    ProfileRow("Medienordner jetzt scannen", enabled = !busy, onClick = viewModel::scanLibrary)
    Text(
        "Konten",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 2.dp),
    )
    users.forEach { user ->
        ProfileRow(
            user.username,
            listOfNotNull("Admin".takeIf { user.isAdmin }, "nur SSO".takeIf { !user.hasPassword }).joinToString(" · "),
        ) {
            if (user.id != me.id) {
                TextButton(
                    onClick = { toDelete = user },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("Löschen") }
            }
        }
    }
    ProfileRow("Konto anlegen", titleColor = MaterialTheme.colorScheme.primary, onClick = { showCreate = true }) {
        Icon(AppIcons.Add, null, tint = MaterialTheme.colorScheme.primary)
    }

    if (showCreate) CreateUserDialog(onCreate = { name, pw, admin ->
        viewModel.createUser(name, pw, admin) { showCreate = false }
    }, onDismiss = { showCreate = false })

    toDelete?.let { user ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("${user.username} löschen?") },
            text = { Text("Das Konto und seine Favoriten werden entfernt.") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteUser(user)
                    toDelete = null
                }) { Text("Löschen") }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Abbrechen") } },
        )
    }
}

@Composable
private fun CreateUserDialog(onCreate: (String, String, Boolean) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var admin by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Konto anlegen") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Benutzername") }, singleLine = true)
                PasswordField("Passwort (min. $MIN_PASSWORD_LENGTH Zeichen)", password) { password = it }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = admin, onCheckedChange = { admin = it })
                    Text("Admin")
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onCreate(name, password, admin) },
                enabled = name.isNotBlank() && password.length >= MIN_PASSWORD_LENGTH,
            ) { Text("Anlegen") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )
}

@Composable
private fun PasswordField(label: String, value: String, error: String? = null, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        isError = error != null,
        supportingText = error?.let { { Text(it) } },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
    )
}
