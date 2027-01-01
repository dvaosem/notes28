package com.dvaosem.notes28.ui

import android.annotation.SuppressLint
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.PackageManager
import android.provider.CalendarContract
import android.content.Intent
import android.speech.RecognizerIntent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialException
import androidx.lifecycle.lifecycleScope
import com.dvaosem.notes28.R
import com.dvaosem.notes28.security.BioVault
import com.dvaosem.notes28.widget.NoteWidget
import com.dvaosem.notes28.widget.WidgetPrefs
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Thin WebView shell around https://dvaosem.com/notes28.html.
 * The web app itself is updated through the hosting (service worker); the APK changes only when this shell does.
 */
class MainActivity : AppCompatActivity() {
    private var bootProc = 0L; private var bootCreate = 0L; private var bootStart = 0L; private var bootFinish = 0L

    companion object {
        const val START_URL = "https://dvaosem.com/notes28.html"
        const val EXTRA_NOTE_ID = "n28_note_id"
        const val EXTRA_QUICK = "n28_quick"
        const val EXTRA_SCAN = "n28_scan"
        const val EXTRA_NEWLIST = "n28_newlist"
        const val EXTRA_DRAW = "n28_draw"
        private val OWN_HOSTS = setOf("dvaosem.com", "www.dvaosem.com")
        private val URL_RE = Regex("https?://\\S+")
        private const val OFFLINE_HTML = "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head>" +
            "<body style='background:#0f0f0f;color:#f2f2f2;font-family:sans-serif;text-align:center;padding-top:30vh'>" +
            "<h2>Bez pripojenia</h2><p><a style='color:#c8f135;font-size:1.1em' href='$START_URL'>Skúsiť znova</a></p></body></html>"
    }

    private lateinit var webView: WebView
    private var triedCacheFallback = false
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingShare: String? = null
    private var pageLoaded = false
    private var notifAsked = false
    @Volatile private var pendingUpdateUrl: String? = null

    private val fileChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data))
        fileCallback = null
    }

    /** Hlasové zadávanie: systémové rozpoznávanie reči → window.n28OnVoice(text|null). */
    private val voiceLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val t = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        call("n28OnVoice", if (res.resultCode == RESULT_OK && !t.isNullOrBlank()) JSONObject.quote(t) else "null")
    }

    /** READ_CALENDAR permission result → window.n28OnDevCalPerm(granted). */
    private val calPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        call("n28OnDevCalPerm", if (granted) "true" else "false")
    }

    private fun hasCalPerm() = checkSelfPermission(android.Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** Google Calendar consent screen result → token for the web app. */
    private val gcalAuthLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        try {
            val r = Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(res.data)
            val t = r.accessToken
            if (t.isNullOrEmpty()) call("n28OnGcalTokenError", JSONObject.quote("no_token"))
            else call("n28OnGcalToken", JSONObject.quote(t))
        } catch (e: Exception) {
            call("n28OnGcalTokenError", JSONObject.quote("zrušené"))
        }
    }

    private fun gcalAuthorize(interactive: Boolean) {
        val req = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope("https://www.googleapis.com/auth/calendar")))
            .build()
        Identity.getAuthorizationClient(this).authorize(req)
            .addOnSuccessListener { r ->
                val pi = r.pendingIntent
                if (r.hasResolution() && pi != null) {
                    if (interactive) gcalAuthLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                    else call("n28OnGcalTokenError", JSONObject.quote("needs_consent"))
                } else {
                    val t = r.accessToken
                    if (t.isNullOrEmpty()) call("n28OnGcalTokenError", JSONObject.quote("no_token"))
                    else call("n28OnGcalToken", JSONObject.quote(t))
                }
            }
            .addOnFailureListener { e -> call("n28OnGcalTokenError", JSONObject.quote(e.message ?: "authorize_failed")) }
    }

    private fun js(code: String) {
        runOnUiThread { if (::webView.isInitialized) webView.evaluateJavascript(code, null) }
    }

    /** Calls window.fn(argJson) in the page if it exists. */
    private fun call(fn: String, argJson: String) = js("window.$fn&&window.$fn($argJson)")

    override fun onCreate(savedInstanceState: Bundle?) {
        bootCreate = android.os.SystemClock.uptimeMillis()
        bootProc = android.os.Process.getStartUptimeMillis()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        webView = findViewById(R.id.webview)
        // pozadie v tóne poslednej témy appky — žiadna čierna plocha pred prvým vykreslením
        try {
            val c = android.graphics.Color.parseColor(getSharedPreferences("n28_ui", MODE_PRIVATE).getString("bg", "#262624"))
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(c))
            webView.setBackgroundColor(c)
        } catch (e: Exception) {}
        ViewCompat.setOnApplyWindowInsetsListener(webView) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setupWebView()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })

        extractShare(intent)
        val link = viewLink(intent)
        val url = link ?: startUrlFor(intent)
        val hasLaunch = link != null || hasLaunchExtra(intent)
        clearLaunchExtras(intent)
        // obnovený stav pouzijeme len ked appku neotvara widget/skratka — inak by sa ticho stratilo, co sa malo otvorit
        if (savedInstanceState != null && !hasLaunch && webView.restoreState(savedInstanceState) != null) return
        applyCacheMode()
        webView.loadUrl(url)
    }

    private fun applyCacheMode() {
        val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val online = caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        triedCacheFallback = false
        webView.settings.cacheMode = if (online) WebSettings.LOAD_DEFAULT else WebSettings.LOAD_CACHE_ELSE_NETWORK
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::webView.isInitialized) webView.saveState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractShare(intent)
        viewLink(intent)?.let { applyCacheMode(); webView.loadUrl(it); return }
        val fn = launchCall(intent)
        val url = startUrlFor(intent)
        clearLaunchExtras(intent)
        if (fn != null) {
            // Stranka este nebezi (po dlhej necinnosti): nacitaj rovno s parametrom. Inak volaj s opakovanim,
            // lebo WebView sa po dlhom spanku budi az v onResume a funkcia este nemusi existovat.
            if (!pageLoaded) webView.loadUrl(url)
            else js("(function t(n){if(window.${fn.first}){window.${fn.first}(${fn.second})}else if(n>0){setTimeout(function(){t(n-1)},300)}})(40)")
        }
        if (pageLoaded) deliverShare()
    }

    /** An opened dvaosem.com/notes28.html link (e.g. a shared-note invite); consumed so it is not reloaded later. */
    private fun viewLink(i: Intent?): String? {
        if (i == null || i.action != Intent.ACTION_VIEW) return null
        val u = i.data ?: return null
        if (u.scheme != "https" || u.host != "dvaosem.com" || u.path != "/notes28.html") return null
        i.action = null; i.data = null
        return u.toString()
    }

    private fun hasLaunchExtra(i: Intent?): Boolean = i != null && (
        !i.getStringExtra(EXTRA_NOTE_ID).isNullOrEmpty() || i.getBooleanExtra(EXTRA_QUICK, false) ||
        i.getBooleanExtra(EXTRA_SCAN, false) || i.getBooleanExtra(EXTRA_NEWLIST, false) || i.getBooleanExtra(EXTRA_DRAW, false))

    /** JS function name + argument for the launch action carried by the intent, or null. */
    private fun launchCall(i: Intent?): Pair<String, String>? {
        val note = i?.getStringExtra(EXTRA_NOTE_ID)
        return when {
            !note.isNullOrEmpty() -> "openNoteById" to JSONObject.quote(note)
            i?.getBooleanExtra(EXTRA_QUICK, false) == true -> "openQuickNote" to ""
            i?.getBooleanExtra(EXTRA_SCAN, false) == true -> "n28Scan" to ""
            i?.getBooleanExtra(EXTRA_NEWLIST, false) == true -> "n28NewList" to ""
            i?.getBooleanExtra(EXTRA_DRAW, false) == true -> "n28Draw" to ""
            else -> null
        }
    }

    private fun startUrlFor(i: Intent?): String {
        val note = i?.getStringExtra(EXTRA_NOTE_ID)
        return when {
            !note.isNullOrEmpty() -> "$START_URL?note=" + Uri.encode(note)
            i?.getBooleanExtra(EXTRA_QUICK, false) == true -> "$START_URL?quick=1"
            i?.getBooleanExtra(EXTRA_SCAN, false) == true -> "$START_URL?scan=1"
            i?.getBooleanExtra(EXTRA_NEWLIST, false) == true -> "$START_URL?newlist=1"
            i?.getBooleanExtra(EXTRA_DRAW, false) == true -> "$START_URL?draw=1"
            else -> START_URL
        }
    }

    private fun clearLaunchExtras(i: Intent?) {
        i?.removeExtra(EXTRA_NOTE_ID)
        i?.removeExtra(EXTRA_QUICK)
        i?.removeExtra(EXTRA_SCAN)
        i?.removeExtra(EXTRA_NEWLIST)
        i?.removeExtra(EXTRA_DRAW)
    }

    /** A link shared from the browser (Share -> N28): remembered until the page is ready. */
    private fun extractShare(i: Intent?) {
        if (i == null || i.action != Intent.ACTION_SEND || i.type != "text/plain") return
        val text = i.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        if (text.isEmpty()) return
        pendingShare = (URL_RE.find(text)?.value ?: text).take(2000)
        i.action = null
    }

    private fun deliverShare() {
        val u = pendingShare ?: return
        pendingShare = null
        val q = JSONObject.quote(u)
        js("(function t(n){if(window.receiveSharedUrl){window.receiveSharedUrl($q)}else if(n>0){setTimeout(function(){t(n-1)},500)}})(40)")
    }

    inner class AndroidBridge {

        /** Schránka pre menu výberu textu (WebView nedovolí webu čítať schránku). */
        @JavascriptInterface
        fun readClipboard(): String = try {
            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString() ?: ""
        } catch (e: Exception) { "" }

        /** false = v editore skryť systémové menu výberu (Cut/Copy/Paste), true = zobraziť. */
        @JavascriptInterface
        fun nativeSelMenu(on: Boolean) {
            runOnUiThread { (webView as? N28WebView)?.hideSelMenu = !on }
        }

        @JavascriptInterface
        fun copyText(text: String): Boolean {
            runOnUiThread {
                try {
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("N28", text))
                } catch (_: Exception) {}
            }
            return true
        }

        /** Spustí systémové hlasové zadávanie (Google). Výsledok príde cez window.n28OnVoice. */
        @JavascriptInterface
        fun voiceInput(): Boolean {
            runOnUiThread {
                try {
                    val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "sk-SK")
                        putExtra(RecognizerIntent.EXTRA_PROMPT, "Hovor – text sa uloží ako poznámka")
                    }
                    voiceLauncher.launch(i)
                } catch (e: Exception) {
                    call("n28OnVoiceErr", JSONObject.quote(e.message ?: "unavailable"))
                }
            }
            return true
        }

        /** Opens Android's "Open by default" page for this app (to allow opening dvaosem.com links in N28). */
        @JavascriptInterface
        fun openLinkSettings() {
            runOnUiThread {
                try {
                    val i = if (Build.VERSION.SDK_INT >= 31) Intent(android.provider.Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, Uri.parse("package:$packageName"))
                            else Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    startActivity(i)
                } catch (e: Exception) {
                    try { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) } catch (_: Exception) {}
                }
            }
        }

        /** Fingerprint/face unlock for password-protected notes (passwords kept in the Android Keystore). */
        @JavascriptInterface
        fun bioAvailable(): Boolean = try { BioVault.available(this@MainActivity) } catch (e: Exception) { false }

        @JavascriptInterface
        fun bioHas(id: String): Boolean = BioVault.has(this@MainActivity, id)

        @JavascriptInterface
        fun bioForget(id: String) = BioVault.forget(this@MainActivity, id)

        /** Answers via window.n28BioSaved(id, ok). */
        @JavascriptInterface
        fun bioSave(id: String, pw: String) {
            runOnUiThread { BioVault.save(this@MainActivity, id, pw) { ok -> js("window.n28BioSaved&&window.n28BioSaved(" + JSONObject.quote(id) + "," + ok + ")") } }
        }

        /** Answers via window.n28BioResult(id, password|null). */
        @JavascriptInterface
        fun bioUnlock(id: String) {
            runOnUiThread { BioVault.load(this@MainActivity, id) { pw -> js("window.n28BioResult&&window.n28BioResult(" + JSONObject.quote(id) + "," + (if (pw == null) "null" else JSONObject.quote(pw)) + ")") } }
        }

        /** Startup timing (ms): process->onCreate, onCreate->pageStarted, onCreate->pageFinished. */
        @JavascriptInterface
        fun getBoot(): String = "proc " + (bootCreate - bootProc) + " · wv " + (bootStart - bootCreate) + " · load " + (bootFinish - bootCreate)

        /** Native Android share sheet for plain text (navigator.share is not available in a WebView). */
        @JavascriptInterface
        fun shareText(title: String, text: String): Boolean {
            if (text.length > 500_000) return false
            runOnUiThread {
                try {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, title)
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    startActivity(Intent.createChooser(send, title))
                } catch (e: Exception) {}
            }
            return true
        }

        /** Web app reports its current theme background so the next cold start paints it natively. */
        @JavascriptInterface
        fun setBg(color: String) {
            if (!Regex("#[0-9a-fA-F]{6}").matches(color)) return
            getSharedPreferences("n28_ui", MODE_PRIVATE).edit().putString("bg", color).apply()
        }

        /** Compact notes list for the widget (pushed by the web app after every Firestore update). */
        @JavascriptInterface
        fun saveNotes(json: String) {
            if (json.length > 2_000_000) return
            if (WidgetPrefs.saveNotesJson(this@MainActivity, json)) NoteWidget.refreshAll(this@MainActivity)
        }

        /** Checklist ticks made in the home-screen widget, waiting to be written to the note. */
        @JavascriptInterface
        fun getToggles(): String = WidgetPrefs.togglesJson(this@MainActivity)

        @JavascriptInterface
        fun clearToggles(n: Int) {
            WidgetPrefs.clearToggles(this@MainActivity, n)
            NoteWidget.refreshAll(this@MainActivity)
        }

        /** Native Google sign-in; answers via window.n28OnNativeLogin(idToken) / n28OnNativeLoginError(msg). */
        @JavascriptInterface
        fun googleSignIn() {
            runOnUiThread { nativeGoogleSignIn() }
        }

        /** Calendars synced on the phone (Google, Exchange/Office 365, …); "" when READ_CALENDAR is not granted. */
        @JavascriptInterface
        fun devCalList(): String {
            if (!hasCalPerm()) return ""
            val arr = JSONArray()
            try {
                contentResolver.query(
                    CalendarContract.Calendars.CONTENT_URI,
                    arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                        CalendarContract.Calendars.ACCOUNT_NAME, CalendarContract.Calendars.CALENDAR_COLOR),
                    null, null, CalendarContract.Calendars.ACCOUNT_NAME + " ASC"
                )?.use { c ->
                    while (c.moveToNext()) {
                        arr.put(JSONObject().apply {
                            put("id", c.getLong(0).toString())
                            put("name", c.getString(1) ?: "")
                            put("account", c.getString(2) ?: "")
                            put("color", String.format("#%06X", 0xFFFFFF and c.getInt(3)))
                        })
                    }
                }
            } catch (e: Exception) { return "[]" }
            return arr.toString()
        }

        @JavascriptInterface
        fun devCalRequest() {
            runOnUiThread { if (hasCalPerm()) call("n28OnDevCalPerm", "true") else calPermLauncher.launch(android.Manifest.permission.READ_CALENDAR) }
        }

        /** Event instances (recurrences expanded by Android) between from..to (ms) for the given calendar ids (comma separated). */
        @JavascriptInterface
        fun devCalEvents(from: Double, to: Double, ids: String): String {
            if (!hasCalPerm()) return "[]"
            val idSet = ids.split(",").mapNotNull { it.trim().toLongOrNull() }.toSet()
            if (idSet.isEmpty()) return "[]"
            val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
                ContentUris.appendId(it, from.toLong()); ContentUris.appendId(it, to.toLong())
            }.build()
            val arr = JSONArray()
            try {
                contentResolver.query(
                    uri,
                    arrayOf(CalendarContract.Instances.CALENDAR_ID, CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
                        CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION,
                        CalendarContract.Instances.STATUS, CalendarContract.Instances.EVENT_ID),
                    null, null, CalendarContract.Instances.BEGIN + " ASC"
                )?.use { c ->
                    while (c.moveToNext() && arr.length() < 4000) {
                        val cal = c.getLong(0)
                        if (cal !in idSet || (!c.isNull(6) && c.getInt(6) == CalendarContract.Events.STATUS_CANCELED)) continue
                        arr.put(JSONObject().apply {
                            put("cal", cal.toString()); put("title", c.getString(1) ?: "")
                            put("begin", c.getLong(2)); put("end", c.getLong(3))
                            put("allDay", c.getInt(4) == 1); put("loc", c.getString(5) ?: "")
                            put("id", c.getLong(7).toString())
                        })
                    }
                }
            } catch (e: Exception) { return "[]" }
            return arr.toString()
        }

        /** Opens a phone calendar event in the system calendar app (view → edit there). */
        @JavascriptInterface
        fun openDevEvent(id: String, begin: Double, end: Double) {
            val eid = id.toLongOrNull() ?: return
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eid)).apply {
                        putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin.toLong())
                        putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end.toLong())
                    })
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Kalendár sa nepodarilo otvoriť", Toast.LENGTH_SHORT).show()
                }
            }
        }

        /** Google Calendar access token (scope calendar); answers via window.n28OnGcalToken(token) / n28OnGcalTokenError(msg). */
        @JavascriptInterface
        fun gcalToken(interactive: Boolean) {
            runOnUiThread { gcalAuthorize(interactive) }
        }

        @JavascriptInterface
        fun getAppBuild(): Int = UpdateManager.currentBuild(this@MainActivity)

        @JavascriptInterface
        fun getAppVersion(): String = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (e: Exception) { "" }

        /** Checks GitHub Releases; answers via window.n28OnUpdate({current, latest, notes, manual, error}). */
        @JavascriptInterface
        fun checkUpdate(manual: Boolean) {
            Thread {
                val cur = UpdateManager.currentBuild(this@MainActivity)
                val rel = UpdateManager.latest()
                pendingUpdateUrl = rel?.apkUrl
                val json = JSONObject().apply {
                    put("current", cur); put("latest", rel?.build ?: 0)
                    put("notes", rel?.notes ?: ""); put("manual", manual); put("error", rel == null); put("detail", UpdateManager.lastError)
                }
                call("n28OnUpdate", json.toString())
            }.start()
        }

        /** Progress via window.n28OnUpdateProgress(p): 0..100 download, 101 installer opened,
         *  -1 failed, -2 needs "install unknown apps" permission. */
        @JavascriptInterface
        fun installUpdate() {
            val url = pendingUpdateUrl ?: return call("n28OnUpdateProgress", "-1")
            if (!UpdateManager.canInstall(this@MainActivity)) {
                runOnUiThread { UpdateManager.openInstallPermissionSettings(this@MainActivity) }
                return call("n28OnUpdateProgress", "-2")
            }
            Thread {
                val apk = UpdateManager.download(this@MainActivity, url) { p -> call("n28OnUpdateProgress", p.toString()) }
                if (apk == null) { call("n28OnUpdateProgress", "-1"); return@Thread }
                runOnUiThread { UpdateManager.installSession(this@MainActivity, apk) }
                call("n28OnUpdateProgress", "101")
            }.start()
        }

        @JavascriptInterface
        fun openUpdatePage() {
            runOnUiThread {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/dvaosem/notes28/releases/latest")))
            }
        }

        /** Share an attachment (Cloudinary URL) through the system share sheet, e.g. "Save to Drive". Only https Cloudinary hosts. */
        @JavascriptInterface
        fun shareUrl(name: String, url: String): Boolean {
            val u = try { Uri.parse(url) } catch (e: Exception) { return false }
            if (u.scheme != "https" || !(u.host ?: "").endsWith("cloudinary.com")) return false
            val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifEmpty { "n28-subor" }
            Thread {
                try {
                    val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    conn.connectTimeout = 10000; conn.readTimeout = 30000
                    val type = (conn.contentType ?: "application/octet-stream").substringBefore(';')
                    val dir = java.io.File(cacheDir, "shared").apply { mkdirs() }
                    val f = java.io.File(dir, safe)
                    conn.inputStream.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                    conn.disconnect()
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", f)
                    runOnUiThread {
                        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                            this.type = type
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }, safe))
                    }
                } catch (e: Exception) {
                    runOnUiThread { Toast.makeText(this@MainActivity, "Súbor sa nepodarilo stiahnuť", Toast.LENGTH_SHORT).show() }
                }
            }.start()
            return true
        }

        /** Downloads a Cloudinary image into the app cache; null when the URL is not allowed or the download fails. */
        private fun fetchCloudinary(name: String, url: String): Pair<java.io.File, String>? {
            val u = try { Uri.parse(url) } catch (e: Exception) { return null }
            if (u.scheme != "https" || !(u.host ?: "").endsWith("cloudinary.com")) return null
            val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifEmpty { "n28-obrazok" }
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 10000; conn.readTimeout = 30000
            return try {
                val type = (conn.contentType ?: "image/jpeg").substringBefore(';')
                val dir = java.io.File(cacheDir, "shared").apply { mkdirs() }
                val f = java.io.File(dir, safe)
                conn.inputStream.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                Pair(f, type)
            } finally { conn.disconnect() }
        }

        /** Saves an image attachment into the gallery (Pictures/N28); older Androids get the share sheet. */
        @JavascriptInterface
        fun saveImageUrl(name: String, url: String): Boolean {
            if (Build.VERSION.SDK_INT < 29) return shareUrl(name, url)
            Thread {
                val ok = try {
                    val (f, type) = fetchCloudinary(name, url) ?: throw Exception("url")
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, f.name)
                        put(MediaStore.Images.Media.MIME_TYPE, if (type.startsWith("image/")) type else "image/jpeg")
                        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/N28")
                    }
                    val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: throw Exception("insert")
                    contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } } ?: throw Exception("open")
                    true
                } catch (e: Exception) { false }
                runOnUiThread { Toast.makeText(this@MainActivity, if (ok) "Uložené do Galérie (Pictures/N28)" else "Obrázok sa nepodarilo uložiť", Toast.LENGTH_SHORT).show() }
            }.start()
            return true
        }

        /** Copies an image attachment to the clipboard (as a content URI) so it can be pasted into other apps. */
        @JavascriptInterface
        fun copyImageUrl(name: String, url: String): Boolean {
            Thread {
                val ok = try {
                    val (f, _) = fetchCloudinary(name, url) ?: throw Exception("url")
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", f)
                    runOnUiThread {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newUri(contentResolver, f.name, uri))
                        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this@MainActivity, "Obrázok skopírovaný", Toast.LENGTH_SHORT).show()
                    }
                    true
                } catch (e: Exception) { false }
                if (!ok) runOnUiThread { Toast.makeText(this@MainActivity, "Obrázok sa nepodarilo skopírovať", Toast.LENGTH_SHORT).show() }
            }.start()
            return true
        }

        /** Export files from the web app (blob/data downloads): saved to Downloads, older Androids get the share sheet. */
        @JavascriptInterface
        fun saveFile(name: String, mime: String, base64: String): Boolean {
            val bytes = try { Base64.decode(base64, Base64.DEFAULT) } catch (e: Exception) { return false }
            val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifEmpty { "n28-export" }
            val type = mime.ifEmpty { "application/octet-stream" }
            return try {
                if (Build.VERSION.SDK_INT >= 29) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safe)
                        put(MediaStore.Downloads.MIME_TYPE, type)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return false
                    runOnUiThread { Toast.makeText(this@MainActivity, "Uložené do Stiahnutých: $safe", Toast.LENGTH_LONG).show() }
                } else {
                    val dir = java.io.File(cacheDir, "shared").apply { mkdirs() }
                    val f = java.io.File(dir, safe)
                    f.writeBytes(bytes)
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", f)
                    runOnUiThread {
                        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                            this.type = type
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }, safe))
                    }
                }
                true
            } catch (e: Exception) {
                false
            }
        }

        /** Texts typed in the quick-note widget dialog (JSON array of strings) waiting to be written to Firestore. */
        @JavascriptInterface
        fun getInbox(): String = org.json.JSONArray(WidgetPrefs.inboxList(this@MainActivity)).toString()

        /** The web app wrote the first n inbox texts to Firestore. */
        @JavascriptInterface
        fun clearInbox(n: Int) {
            WidgetPrefs.clearInbox(this@MainActivity, n)
            NoteWidget.refreshAll(this@MainActivity)
        }

        /** Widget notes typed with a title: JSON array of {n: title, t: text}; each becomes its own note. */
        @JavascriptInterface
        fun getTitledInbox(): String = WidgetPrefs.titledJson(this@MainActivity)

        @JavascriptInterface
        fun clearTitledInbox(n: Int) {
            WidgetPrefs.clearTitled(this@MainActivity, n)
            NoteWidget.refreshAll(this@MainActivity)
        }

        /** Full list of timed reminders [{id,title,text,at}] from the web app; (re)schedules the alarms. */
        @JavascriptInterface
        fun scheduleReminders(json: String) {
            if (json.length > 500_000) return
            com.dvaosem.notes28.reminder.Reminders.ensureChannel(this@MainActivity)
            com.dvaosem.notes28.reminder.Reminders.apply(this@MainActivity, json)
            if (android.os.Build.VERSION.SDK_INT >= 33 && json.length > 2 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
                !notifAsked
            ) {
                notifAsked = true
                runOnUiThread { requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 77) }
            }
        }

        @JavascriptInterface
        fun canExactAlarms(): Boolean = com.dvaosem.notes28.reminder.Reminders.canExact(this@MainActivity)

        @JavascriptInterface
        fun openExactAlarmSettings() {
            if (android.os.Build.VERSION.SDK_INT >= 31) runOnUiThread {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
                } catch (e: Exception) { }
            }
        }

        @JavascriptInterface
        fun hasWidget(): Boolean = NoteWidget.hasWidgets(this@MainActivity)

        @JavascriptInterface
        fun pinQuickWidget(): Boolean {
            val mgr = AppWidgetManager.getInstance(this@MainActivity)
            if (!mgr.isRequestPinAppWidgetSupported) return false
            runOnUiThread {
                mgr.requestPinAppWidget(ComponentName(this@MainActivity, com.dvaosem.notes28.widget.NotesListWidget::class.java), null, null)
            }
            return true
        }

        /** Asks the launcher to pin a new widget (the config screen then lets you pick the note). */
        @JavascriptInterface
        fun pinWidget(): Boolean {
            val mgr = AppWidgetManager.getInstance(this@MainActivity)
            if (!mgr.isRequestPinAppWidgetSupported) return false
            runOnUiThread {
                mgr.requestPinAppWidget(ComponentName(this@MainActivity, NoteWidget::class.java), null, null)
            }
            return true
        }
    }

    private fun nativeGoogleSignIn() {
        val clientId = getString(R.string.google_web_client_id)
        if (clientId.isBlank()) {
            call("n28OnNativeLoginError", JSONObject.quote("no_client_id"))
            return
        }
        val option = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(false)
            .setServerClientId(clientId)
            .setAutoSelectEnabled(false)
            .build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        lifecycleScope.launch {
            try {
                val result = CredentialManager.create(this@MainActivity).getCredential(this@MainActivity, request)
                val cred = result.credential
                if (cred is CustomCredential && cred.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    val g = GoogleIdTokenCredential.createFrom(cred.data)
                    call("n28OnNativeLogin", JSONObject.quote(g.idToken))
                } else {
                    call("n28OnNativeLoginError", JSONObject.quote("unexpected_credential"))
                }
            } catch (e: GetCredentialException) {
                call("n28OnNativeLoginError", JSONObject.quote(e.type + ": " + (e.message ?: "")))
            } catch (e: GoogleIdTokenParsingException) {
                call("n28OnNativeLoginError", JSONObject.quote("parse: " + (e.message ?: "")))
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun setupWebView() {
        CookieManager.getInstance().setAcceptCookie(true)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            setSupportMultipleWindows(false)
            userAgentString = userAgentString + " N28App"
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    fileChooser.launch(params.createIntent())
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    false
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                val u = request.url
                if (u.scheme == "https" && u.host in OWN_HOSTS) return false
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (e: Exception) { }
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                if (bootStart == 0L) bootStart = android.os.SystemClock.uptimeMillis()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (bootFinish == 0L) bootFinish = android.os.SystemClock.uptimeMillis()
                pageLoaded = true
                view.settings.cacheMode = WebSettings.LOAD_DEFAULT // cache-only rezim len na nacitanie stranky, nie pre sync
                CookieManager.getInstance().flush()
                deliverShare()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    // offline: skus ulozenu kopiu appky (HTTP cache), az potom "Bez pripojenia"
                    if (!triedCacheFallback && view.settings.cacheMode != WebSettings.LOAD_CACHE_ONLY) {
                        triedCacheFallback = true
                        view.settings.cacheMode = WebSettings.LOAD_CACHE_ONLY
                        view.loadUrl(request.url.toString())
                        return
                    }
                    view.loadDataWithBaseURL(null, OFFLINE_HTML, "text/html", "utf-8", null)
                }
            }
        }

        webView.setDownloadListener { url, _, _, _, _ ->
            if (url.startsWith("http")) {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: Exception) { }
            } else {
                runOnUiThread { Toast.makeText(this, "Export súboru v appke zatiaľ nepodporujem", Toast.LENGTH_LONG).show() }
            }
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        js("window.n28FlushInbox&&window.n28FlushInbox()")
    }
    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
        webView.onPause()
    }
    override fun onDestroy() {
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }
}
