package com.rliciotti.stardewfarmeditor

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPairingAfterNotifPermission = false
    private var pendingInstallApkPath: String? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        fileChooserCallback?.onReceiveValue(uris)
        fileChooserCallback = null
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (pendingPairingAfterNotifPermission) {
            pendingPairingAfterNotifPermission = false
            launchPairingFlow(granted)
        }
    }

    private val installPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val pendingPath = pendingInstallApkPath
        if (pendingPath != null) {
            pendingInstallApkPath = null
            if (AppUpdater.canRequestPackageInstalls(this)) {
                val apkFile = File(pendingPath)
                val res = AppUpdater.launchApkInstaller(this, apkFile)
                emitToWeb("updateInstallResult", res)
            } else {
                emitToWeb(
                    "updateInstallResult",
                    JSONObject().apply {
                        put("ok", false)
                        put("needsPermission", true)
                        put("error", "Permesso 'Consenti da questa origine' non attivato. Attivalo per installare l'aggiornamento.")
                    }
                )
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#2b180e"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        rootContainer.addView(webView)
        setContentView(rootContainer)

        // Android 15/16/17 (Pixel 9 Pro) forza edge-to-edge: applica i margini di status bar, cutout e barra gesti
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            WindowInsetsCompat.CONSUMED
        }

        val stagingDir = AdbSaveRepository.getStagingDir(this)
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/staging/") { path ->
                try {
                    val cleanName = path.substringBefore('?').trimStart('/')
                    if (cleanName.contains("..") || cleanName.contains('/')) return@addPathHandler null
                    val file = File(stagingDir, cleanName)
                    if (!file.exists() || !file.isFile) return@addPathHandler null
                    val mime = if (cleanName.endsWith(".xml")) "application/xml" else "application/octet-stream"
                    WebResourceResponse(mime, "UTF-8", FileInputStream(file))
                } catch (_: Exception) {
                    null
                }
            }
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                ioScope.launch {
                    emitToWeb("status", AdbSaveRepository.buildStatusJson(applicationContext))
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    fileChooserCallback = null
                    false
                }
            }
        }

        webView.addJavascriptInterface(AndroidBridge(), "StardewAndroid")

        AdbSaveRepository.statusListener = { statusJson ->
            emitToWeb("status", statusJson)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(function(){ if (window.__stardewHandleBack && window.__stardewHandleBack()) return 'handled'; return 'exit'; })()"
                ) { res ->
                    if (res != "\"handled\"") {
                        finish()
                    }
                }
            }
        })

        webView.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")
    }

    override fun onResume() {
        super.onResume()
        ioScope.launch {
            emitToWeb("status", AdbSaveRepository.buildStatusJson(applicationContext))
        }
    }

    override fun onDestroy() {
        AdbSaveRepository.statusListener = null
        ioScope.cancel()
        webView.destroy()
        super.onDestroy()
    }

    private fun emitToWeb(eventType: String, payload: JSONObject) {
        val safeType = JSONObject.quote(eventType)
        val safePayload = JSONObject.quote(payload.toString())
        val js = "if (window.__stardewNativeEvent) window.__stardewNativeEvent($safeType, JSON.parse($safePayload));"
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    private fun launchPairingFlow(notifGranted: Boolean) {
        if (!notifGranted) {
            runOnUiThread {
                Toast.makeText(
                    this,
                    "Concedi il permesso Notifiche per inserire il codice comodamente, oppure usa l'abbinamento manuale.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        try {
            val svcIntent = Intent(this, PairingService::class.java).setAction(PairingService.ACTION_START)
            ContextCompat.startForegroundService(this, svcIntent)
        } catch (_: Exception) {
        }
        openDeveloperOptions()
    }

    private fun startApkInstallFlow(apkFile: File) {
        runOnUiThread {
            if (!AppUpdater.canRequestPackageInstalls(this)) {
                pendingInstallApkPath = apkFile.absolutePath
                emitToWeb(
                    "updateInstallResult",
                    JSONObject().apply {
                        put("ok", false)
                        put("needsPermission", true)
                        put("message", "Attiva «Consenti da questa origine» nella schermata Android, poi torna indietro: l'installazione partirà subito!")
                    }
                )
                try {
                    installPermissionLauncher.launch(AppUpdater.createUnknownSourcesIntent(this))
                } catch (t: Throwable) {
                    AppLogger.logError("UPDATER", "Impossibile aprire impostazioni origini sconosciute", t)
                    emitToWeb(
                        "updateInstallResult",
                        JSONObject().apply {
                            put("ok", false)
                            put("error", "Apri Impostazioni → App → Stardew Farm Editor → Installa app sconosciute e attivalo.")
                        }
                    )
                }
                return@runOnUiThread
            }
            val res = AppUpdater.launchApkInstaller(this, apkFile)
            emitToWeb("updateInstallResult", res)
        }
    }

    private fun openDeveloperOptions() {
        val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(devIntent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
            }
        }
    }

    private inner class AndroidBridge {

        @JavascriptInterface
        fun getStatus(): String {
            return AdbSaveRepository.buildStatusJson(applicationContext).toString()
        }

        @JavascriptInterface
        fun connectAsync() {
            ioScope.launch {
                val res = AdbSaveRepository.connectAdb(applicationContext)
                emitToWeb("connectResult", res)
                if (res.optBoolean("ok", false)) {
                    val listRes = AdbSaveRepository.listSaves(applicationContext)
                    emitToWeb("savesList", listRes)
                }
            }
        }

        @JavascriptInterface
        fun startPairing() {
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val granted = ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!granted) {
                        pendingPairingAfterNotifPermission = true
                        notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        return@runOnUiThread
                    }
                }
                launchPairingFlow(true)
            }
        }

        @JavascriptInterface
        fun stopPairing() {
            try {
                applicationContext.stopService(Intent(applicationContext, PairingService::class.java))
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun connectManualAsync(port: Int) {
            ioScope.launch {
                val res = AdbSaveRepository.connectManual(applicationContext, port)
                emitToWeb("connectResult", res)
                if (res.optBoolean("ok", false)) {
                    val listRes = AdbSaveRepository.listSaves(applicationContext)
                    emitToWeb("savesList", listRes)
                }
            }
        }

        @JavascriptInterface
        fun getLogs(): String {
            return AppLogger.getLogsText()
        }

        @JavascriptInterface
        fun copyLogsToClipboard(): Boolean {
            return try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("StardewFarmEditor Logs", AppLogger.getLogsText()))
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Log copiati negli appunti!", Toast.LENGTH_SHORT).show()
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun clearLogs() {
            AppLogger.clear()
            emitToWeb("status", AdbSaveRepository.buildStatusJson(applicationContext))
        }

        @JavascriptInterface
        fun pairManualAsync(port: Int, code: String) {
            ioScope.launch {
                val res = AdbSaveRepository.pairAndConnect(applicationContext, "127.0.0.1", port, code)
                emitToWeb("pairResult", res)
                if (res.optBoolean("ok", false)) {
                    val listRes = AdbSaveRepository.listSaves(applicationContext)
                    emitToWeb("savesList", listRes)
                }
            }
        }

        @JavascriptInterface
        fun listSavesAsync() {
            ioScope.launch {
                val res = AdbSaveRepository.listSaves(applicationContext)
                emitToWeb("savesList", res)
            }
        }

        @JavascriptInterface
        @JvmOverloads
        fun loadSaveAsync(folderName: String, fullPath: String = "") {
            ioScope.launch {
                val res = AdbSaveRepository.stageSaveForWebView(
                    applicationContext,
                    folderName,
                    fullPath.ifBlank { null }
                )
                emitToWeb("loadSaveResult", res)
            }
        }

        @JavascriptInterface
        fun beginSaveWrite(): Boolean {
            return AdbSaveRepository.beginSaveWrite(applicationContext)
        }

        @JavascriptInterface
        fun appendSaveChunk(chunk: String): Boolean {
            return AdbSaveRepository.appendSaveChunk(chunk)
        }

        @JavascriptInterface
        @JvmOverloads
        fun commitSaveWriteAsync(folderName: String, fullPath: String = "") {
            ioScope.launch {
                val res = AdbSaveRepository.commitSaveWrite(
                    applicationContext,
                    folderName,
                    fullPath.ifBlank { null }
                )
                emitToWeb("saveWriteResult", res)
            }
        }

        @JavascriptInterface
        @JvmOverloads
        fun restoreBackupAsync(backupName: String, folderName: String, fullPath: String = "") {
            ioScope.launch {
                val res = AdbSaveRepository.restoreBackup(
                    applicationContext,
                    backupName,
                    folderName,
                    fullPath.ifBlank { null }
                )
                emitToWeb("restoreBackupResult", res)
            }
        }

        @JavascriptInterface
        fun openWirelessSettings() {
            runOnUiThread { openDeveloperOptions() }
        }

        @JavascriptInterface
        @JvmOverloads
        fun checkForUpdateAsync(silent: Boolean = false) {
            ioScope.launch {
                val res = AppUpdater.checkLatestRelease(applicationContext, silent)
                emitToWeb("updateCheckResult", res)
            }
        }

        @JavascriptInterface
        fun downloadAndInstallUpdateAsync(apkUrl: String, apkName: String, expectedSize: Long) {
            ioScope.launch {
                val res = AppUpdater.downloadApk(
                    applicationContext,
                    apkUrl,
                    apkName,
                    expectedSize
                ) { downloaded, total, percent ->
                    emitToWeb(
                        "updateDownloadProgress",
                        JSONObject().apply {
                            put("downloaded", downloaded)
                            put("total", total)
                            put("percent", percent)
                        }
                    )
                }
                emitToWeb("updateDownloadResult", res)
                if (res.optBoolean("ok", false)) {
                    val apkPath = res.optString("apkPath", "")
                    if (apkPath.isNotBlank()) {
                        startApkInstallFlow(File(apkPath))
                    }
                }
            }
        }

        @JavascriptInterface
        fun installDownloadedUpdate() {
            val file = AppUpdater.getLastDownloadedApk()
            if (file != null) {
                startApkInstallFlow(file)
            } else {
                emitToWeb(
                    "updateInstallResult",
                    JSONObject().apply {
                        put("ok", false)
                        put("error", "Nessun APK pronto in cache. Tocca di nuovo Scarica e installa.")
                    }
                )
            }
        }

        @JavascriptInterface
        fun openExternalUrl(url: String) {
            if (!url.startsWith("https://")) return
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                }
            }
        }
    }
}
