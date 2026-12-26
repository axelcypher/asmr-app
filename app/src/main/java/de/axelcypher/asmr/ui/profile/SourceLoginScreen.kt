package de.axelcypher.asmr.ui.profile

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import de.axelcypher.asmr.AsmrApp
import de.axelcypher.asmr.api.SourceProvider
import de.axelcypher.asmr.data.api.AsmrClient
import de.axelcypher.asmr.ui.AppIcons
import de.axelcypher.asmr.ui.theme.AsmrTheme
import io.ktor.client.plugins.ClientRequestException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

private const val POLL_MILLIS = 1500L
private const val RETRY_MILLIS = 10_000L

/** Was der Server zu einer Sitzung sagt. */
sealed interface SessionResult {
    data object Accepted : SessionResult
    data class Refused(val message: String) : SessionResult

    /** Nicht beim Server angekommen; später noch einmal. */
    data object Unreachable : SessionResult
}

/**
 * Eigenes Fenster für die Anmeldung: Drehen und ein Wechsel zum Mailprogramm lassen die Seite stehen
 * (siehe configChanges im Manifest), und die untere Leiste der App kann sie nicht verwerfen.
 */
class SourceLoginActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val provider = SourceProvider.entries.firstOrNull { it.name == intent.getStringExtra(PROVIDER) } ?: return finish()
        val client = (application as AsmrApp).container.asmrClient
        setContent {
            AsmrTheme {
                Surface(Modifier.fillMaxSize()) {
                    SourceLoginScreen(provider, onSession = { client.sendSession(provider, it) }, onClose = ::finish)
                }
            }
        }
    }

    companion object {
        private const val PROVIDER = "provider"

        fun intent(context: Context, provider: SourceProvider): Intent =
            Intent(context, SourceLoginActivity::class.java).putExtra(PROVIDER, provider.name)
    }
}

private suspend fun AsmrClient.sendSession(provider: SourceProvider, session: String): SessionResult = try {
    connectSource(provider, session)
    SessionResult.Accepted
} catch (e: CancellationException) {
    throw e
} catch (e: ClientRequestException) {
    SessionResult.Refused(serverMessage(e))
} catch (_: Exception) {
    SessionResult.Unreachable
}

/**
 * Die echte Anmeldeseite von [provider]. Sobald dort ein Konto angemeldet ist, geht die Sitzung an
 * [onSession]; das Fenster schließt sich, wenn der Server sie annimmt. Die App behält nichts davon.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SourceLoginScreen(
    provider: SourceProvider,
    onSession: suspend (String) -> SessionResult,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val messages = remember { SnackbarHostState() }
    var host by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var sending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val login = remember(provider) {
        SourceLogin(provider, WebView(context), onPage = { host = it }, onLoading = { loading = it }, onFailed = { failed = true }, onCrashed = onClose)
    }
    DisposableEffect(login) {
        login.start()
        onDispose { login.close() }
    }
    LaunchedEffect(login) {
        val refused = mutableSetOf<String>()
        while (true) {
            delay(POLL_MILLIS)
            val session = login.session()?.takeIf { it !in refused } ?: continue
            sending = true
            val result = onSession(session)
            sending = false
            when (result) {
                SessionResult.Accepted -> return@LaunchedEffect onClose()
                is SessionResult.Refused -> {
                    refused += session
                    launch {
                        // Die Seite bleibt sonst angemeldet und zeigt keine Anmeldung mehr an.
                        val answer = messages.showSnackbar(result.message, "Neu anmelden", withDismissAction = true, SnackbarDuration.Indefinite)
                        if (answer == SnackbarResult.ActionPerformed) login.start()
                    }
                }
                SessionResult.Unreachable -> {
                    launch { messages.showSnackbar("Dein Server ist gerade nicht erreichbar, neuer Versuch gleich", duration = SnackbarDuration.Long) }
                    delay(RETRY_MILLIS)
                }
            }
        }
    }
    BackHandler { if (login.view.canGoBack()) login.view.goBack() else onClose() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Bei ${provider.label} anmelden")
                        // Zeigt, auf welcher Seite das Passwort landet.
                        Text(host, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                navigationIcon = { IconButton(onClick = onClose) { Icon(AppIcons.ArrowBack, contentDescription = "Abbrechen") } },
            )
        },
        snackbarHost = { SnackbarHost(messages) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            if (loading || sending) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (sending) {
                Text(
                    "Angemeldet, der Server prüft die Sitzung …",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            if (failed) {
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Die Seite ließ sich nicht laden.", Modifier.weight(1f))
                    TextButton(onClick = {
                        failed = false
                        login.start()
                    }) { Text("Erneut laden") }
                }
            }
            AndroidView(factory = { login.view }, modifier = Modifier.fillMaxSize())
        }
    }
}

/** WebView mit der Anmeldeseite; [session] liefert die Sitzung, sobald ein Konto angemeldet ist. */
@SuppressLint("SetJavaScriptEnabled")
private class SourceLogin(
    private val provider: SourceProvider,
    val view: WebView,
    private val onPage: (String) -> Unit,
    private val onLoading: (Boolean) -> Unit,
    private val onFailed: () -> Unit,
    private val onCrashed: () -> Unit,
) {
    /** Kopfzeile der letzten Anfrage an die Fansly-API; kommt aus einem Hintergrund-Thread. */
    @Volatile
    private var fanslyHeader: String? = null
    private var closed = false

    init {
        view.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
        }
        // Die Bot-Prüfungen der Anmeldeseiten laufen in eingebetteten Seiten mit eigenen Cookies.
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.scheme != "https"

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) = onLoading(true)

            override fun onPageFinished(view: WebView, url: String) = onLoading(false)

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) onFailed()
            }

            /** Ohne Behandlung risse eine abgestürzte Seite die ganze App mit. */
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                onCrashed()
                return true
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                onPage(Uri.parse(url).host.orEmpty())
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (request.url.scheme == "https" && request.url.host == FANSLY_API) {
                    request.requestHeaders.entries.firstOrNull { it.key.equals("authorization", ignoreCase = true) }
                        ?.value?.takeIf { it.isNotBlank() }?.let { fanslyHeader = it }
                }
                return null
            }
        }
    }

    /** Beginnt immer ohne alte Anmeldung, sonst käme ein vorher getrenntes Konto von selbst wieder. */
    fun start() = forget {
        fanslyHeader = null
        if (!closed) view.loadUrl(if (provider == SourceProvider.PATREON) "https://www.patreon.com/login" else "https://fansly.com/")
    }

    suspend fun session(): String? = when (provider) {
        SourceProvider.PATREON -> cookie()?.takeIf { onSite("patreon.com") && evaluate(PATREON_LOGGED_IN) == "true" }
        SourceProvider.FANSLY -> fanslyHeader
            ?: if (onSite("fansly.com")) evaluate(FANSLY_TOKEN).trim('"').takeIf { it.isNotEmpty() && it != "null" } else null
    }

    fun close() {
        closed = true
        view.stopLoading()
        (view.parent as? ViewGroup)?.removeView(view)
        view.clearCache(true)
        view.destroy()
        // Nur hier vergessen, nicht abmelden: sonst wäre die Sitzung auch für den Server ungültig.
        forget {}
    }

    private fun forget(then: () -> Unit) {
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().removeAllCookies {
            CookieManager.getInstance().flush()
            then()
        }
    }

    private fun onSite(domain: String): Boolean {
        val uri = Uri.parse(view.url ?: return false)
        return uri.scheme == "https" && (uri.host == domain || uri.host == "www.$domain")
    }

    private fun cookie(): String? = sessionCookie(CookieManager.getInstance().getCookie("https://www.patreon.com/"))

    private suspend fun evaluate(script: String): String = suspendCancellableCoroutine { continuation ->
        view.evaluateJavascript(script) { if (continuation.isActive) continuation.resume(it ?: "null") }
    }

    private companion object {
        const val FANSLY_API = "apiv3.fansly.com"

        /**
         * Patreon vergibt Cookies auch ohne Anmeldung; erst ein Konto in der Antwort zählt. Die Abfrage läuft im
         * Hintergrund der Seite, das Ergebnis liest der nächste Aufruf.
         */
        const val PATREON_LOGGED_IN =
            "(function(){var w=window;if(!w.__asmrBusy&&!(Date.now()-w.__asmrAt<5000)){w.__asmrBusy=true;w.__asmrAt=Date.now();" +
                "fetch('/api/current_user?json-api-version=1.0',{credentials:'include'})" +
                ".then(function(r){return r.ok?r.json():null})" +
                ".then(function(d){w.__asmrIn=!!(d&&d.data&&d.data.id);w.__asmrBusy=false})" +
                ".catch(function(){w.__asmrBusy=false})}return w.__asmrIn===true})()"

        const val FANSLY_TOKEN =
            "(function(){try{return JSON.parse(localStorage.getItem('session_active_session')).token||null}catch(e){return null}})()"
    }
}

/** `session_id` aus einer Cookie-Zeile. */
internal fun sessionCookie(cookies: String?): String? = cookies?.split(';')
    ?.map { it.trim() }?.firstOrNull { it.startsWith("session_id=") }?.substringAfter('=')?.takeIf { it.isNotEmpty() }
