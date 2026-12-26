package com.rliciotti.stardewfarmeditor

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

object AppUpdater {
    private const val GITHUB_LATEST_RELEASE_URL =
        "https://api.github.com/repos/r-liciotti/stardew-farm-editor/releases/latest"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 6

    @Volatile
    private var downloadInProgress = false

    @Volatile
    private var lastDownloadedApkPath: String? = null

    fun getCurrentVersionName(context: Context): String {
        return try {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            info.versionName ?: "0.0.0"
        } catch (_: Exception) {
            "0.0.0"
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun getUpdatesDir(context: Context): File {
        val dir = File(context.cacheDir, "updates")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /**
     * Confronta due versioni semver (es. "v3.1.0" vs "3.0.1").
     * Restituisce > 0 se candidate > current, 0 se uguali, < 0 se candidate < current.
     */
    fun compareVersions(candidate: String, current: String): Int {
        val a = parseVersionParts(candidate)
        val b = parseVersionParts(current)
        val maxLen = maxOf(a.size, b.size)
        for (i in 0 until maxLen) {
            val va = if (i < a.size) a[i] else 0
            val vb = if (i < b.size) b[i] else 0
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun parseVersionParts(raw: String): List<Int> {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V").substringBefore('-')
        return cleaned.split('.').map { part ->
            part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    fun checkLatestRelease(context: Context, silent: Boolean): JSONObject {
        val currentVersion = getCurrentVersionName(context)
        val result = JSONObject().apply {
            put("ok", false)
            put("silent", silent)
            put("currentVersion", currentVersion)
            put("updateAvailable", false)
            put("canInstallPackages", canRequestPackageInstalls(context))
        }

        var conn: HttpURLConnection? = null
        try {
            AppLogger.log("UPDATER", "Controllo aggiornamenti su GitHub (attuale: v$currentVersion, silent=$silent)...")
            conn = openWithRedirects(
                GITHUB_LATEST_RELEASE_URL,
                mapOf(
                    "Accept" to "application/vnd.github+json",
                    "User-Agent" to "StardewFarmEditor-Android/$currentVersion"
                )
            )
            val code = conn.responseCode
            if (code == 403 || code == 429) {
                result.put("error", "Limite richieste GitHub raggiunto. Riprova tra qualche minuto.")
                AppLogger.log("UPDATER", "HTTP $code (rate limit)")
                return result
            }
            if (code !in 200..299) {
                result.put("error", "GitHub ha risposto con errore HTTP $code.")
                AppLogger.log("UPDATER", "HTTP $code durante controllo release")
                return result
            }

            val bodyText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(bodyText)
            val tagName = json.optString("tag_name", "").trim()
            val releaseName = json.optString("name", tagName).trim()
            val releaseNotes = json.optString("body", "").trim()
            val htmlUrl = json.optString("html_url", "https://github.com/r-liciotti/stardew-farm-editor/releases")
            val publishedAt = json.optString("published_at", "")

            var apkUrl = ""
            var apkName = ""
            var apkSize = 0L
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkName = name
                        apkUrl = asset.optString("browser_download_url", "")
                        apkSize = asset.optLong("size", 0L)
                        if (name.startsWith("StardewFarmEditor", ignoreCase = true)) break
                    }
                }
            }

            val latestClean = tagName.removePrefix("v").removePrefix("V")
            val updateAvailable = tagName.isNotBlank() &&
                apkUrl.isNotBlank() &&
                compareVersions(latestClean, currentVersion) > 0

            // Verifica se questo APK è già stato scaricato in cache
            val cachedApk = if (apkName.isNotBlank()) File(getUpdatesDir(context), sanitizeFileName(apkName)) else null
            val alreadyDownloaded = cachedApk != null && cachedApk.exists() && cachedApk.isFile &&
                (apkSize <= 0L || cachedApk.length() == apkSize) &&
                isValidApkFile(cachedApk)
            if (alreadyDownloaded && cachedApk != null) {
                lastDownloadedApkPath = cachedApk.absolutePath
            }

            result.put("ok", true)
            result.put("latestVersion", latestClean.ifBlank { currentVersion })
            result.put("tagName", tagName)
            result.put("releaseName", releaseName)
            result.put("releaseNotes", releaseNotes.take(1500))
            result.put("htmlUrl", htmlUrl)
            result.put("publishedAt", publishedAt)
            result.put("apkUrl", apkUrl)
            result.put("apkName", apkName)
            result.put("apkSize", apkSize)
            result.put("updateAvailable", updateAvailable)
            result.put("alreadyDownloaded", alreadyDownloaded)
            if (alreadyDownloaded && cachedApk != null) {
                result.put("apkPath", cachedApk.absolutePath)
            }

            AppLogger.log(
                "UPDATER",
                "Release trovata: $tagName (attuale: v$currentVersion, updateAvailable=$updateAvailable, apk=$apkName, size=$apkSize)"
            )
            return result
        } catch (t: Throwable) {
            AppLogger.logError("UPDATER", "Errore controllo aggiornamenti", t)
            result.put("error", "Impossibile contattare GitHub: ${t.message ?: t.javaClass.simpleName}")
            return result
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    fun downloadApk(
        context: Context,
        apkUrl: String,
        apkName: String,
        expectedSize: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long, percent: Int) -> Unit
    ): JSONObject {
        val result = JSONObject().apply {
            put("ok", false)
        }
        if (downloadInProgress) {
            result.put("error", "Download già in corso.")
            return result
        }
        if (!apkUrl.startsWith("https://github.com/r-liciotti/stardew-farm-editor/")) {
            result.put("error", "URL di download non valido.")
            return result
        }

        downloadInProgress = true
        var conn: HttpURLConnection? = null
        try {
            val safeName = sanitizeFileName(apkName.ifBlank { "StardewFarmEditor-update.apk" })
            val updatesDir = getUpdatesDir(context)
            val finalFile = File(updatesDir, safeName)

            // Se già scaricato integro, usa direttamente quello in cache!
            if (finalFile.exists() && finalFile.isFile &&
                (expectedSize <= 0L || finalFile.length() == expectedSize) &&
                isValidApkFile(finalFile)
            ) {
                lastDownloadedApkPath = finalFile.absolutePath
                onProgress(finalFile.length(), finalFile.length(), 100)
                result.put("ok", true)
                result.put("apkPath", finalFile.absolutePath)
                result.put("apkName", safeName)
                result.put("size", finalFile.length())
                result.put("canInstallPackages", canRequestPackageInstalls(context))
                AppLogger.log("UPDATER", "APK già presente in cache: ${finalFile.name} (${finalFile.length()} byte)")
                return result
            }

            // Pulisci vecchi file di aggiornamento
            updatesDir.listFiles()?.forEach { old ->
                if (old.isFile && old.name != safeName) {
                    try { old.delete() } catch (_: Exception) {}
                }
            }

            val partFile = File(updatesDir, "$safeName.part")
            if (partFile.exists()) partFile.delete()

            AppLogger.log("UPDATER", "Avvio download APK: $apkUrl")
            conn = openWithRedirects(
                apkUrl,
                mapOf(
                    "Accept" to "application/octet-stream",
                    "User-Agent" to "StardewFarmEditor-Android/${getCurrentVersionName(context)}"
                )
            )
            val code = conn.responseCode
            if (code !in 200..299) {
                result.put("error", "Download fallito (HTTP $code).")
                AppLogger.log("UPDATER", "Download fallito HTTP $code")
                return result
            }

            val contentLen = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                conn.contentLengthLong
            } else {
                conn.contentLength.toLong()
            }
            val totalBytes = if (contentLen > 0L) contentLen else expectedSize

            var downloaded = 0L
            var lastEmitTime = 0L
            var lastPercent = -1

            BufferedInputStream(conn.inputStream, 32 * 1024).use { input ->
                FileOutputStream(partFile).use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        output.write(buf, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        val pct = if (totalBytes > 0L) {
                            ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                        } else {
                            -1
                        }
                        if (now - lastEmitTime >= 150L || (pct >= 0 && pct != lastPercent && pct % 2 == 0)) {
                            lastEmitTime = now
                            lastPercent = pct
                            onProgress(downloaded, totalBytes, pct)
                        }
                    }
                    output.flush()
                }
            }

            if (downloaded < 100_000L || !isValidApkFile(partFile)) {
                partFile.delete()
                result.put("error", "File APK scaricato incompleto o non valido. Riprova.")
                AppLogger.log("UPDATER", "APK non valido dopo download (size=$downloaded)")
                return result
            }
            if (totalBytes > 0L && downloaded != totalBytes) {
                partFile.delete()
                result.put("error", "Download interrotto ($downloaded / $totalBytes byte). Riprova.")
                AppLogger.log("UPDATER", "Dimensione non corrispondente: $downloaded vs $totalBytes")
                return result
            }

            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }

            lastDownloadedApkPath = finalFile.absolutePath
            onProgress(downloaded, totalBytes.coerceAtLeast(downloaded), 100)
            AppLogger.log("UPDATER", "Download completato: ${finalFile.name} ($downloaded byte)")

            result.put("ok", true)
            result.put("apkPath", finalFile.absolutePath)
            result.put("apkName", safeName)
            result.put("size", downloaded)
            result.put("canInstallPackages", canRequestPackageInstalls(context))
            return result
        } catch (t: Throwable) {
            AppLogger.logError("UPDATER", "Errore durante il download APK", t)
            result.put("error", "Errore download: ${t.message ?: t.javaClass.simpleName}")
            return result
        } finally {
            downloadInProgress = false
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    fun getLastDownloadedApk(): File? {
        val p = lastDownloadedApkPath ?: return null
        val f = File(p)
        return if (f.exists() && f.isFile && isValidApkFile(f)) f else null
    }

    fun createUnknownSourcesIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            )
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }
    }

    fun launchApkInstaller(activity: Activity, apkFile: File): JSONObject {
        val result = JSONObject().apply { put("ok", false) }
        try {
            if (!apkFile.exists() || !apkFile.isFile || !isValidApkFile(apkFile)) {
                result.put("error", "File APK non trovato o danneggiato. Riscaricalo.")
                return result
            }
            val authority = "${activity.packageName}.fileprovider"
            val apkUri = FileProvider.getUriForFile(activity, authority, apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            AppLogger.log("UPDATER", "Avvio installer di sistema per ${apkFile.name}")
            activity.startActivity(installIntent)
            result.put("ok", true)
            return result
        } catch (t: Throwable) {
            AppLogger.logError("UPDATER", "Errore avvio installer APK", t)
            result.put("error", "Impossibile avviare l'installer Android: ${t.message ?: t.javaClass.simpleName}")
            return result
        }
    }

    private fun openWithRedirects(
        startUrl: String,
        headers: Map<String, String>
    ): HttpURLConnection {
        var currentUrl = startUrl
        for (hop in 0..MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) {
                    throw IllegalStateException("Redirect HTTP $code senza header Location")
                }
                currentUrl = URL(URL(currentUrl), loc).toString()
                continue
            }
            return conn
        }
        throw IllegalStateException("Troppi redirect HTTP")
    }

    private fun isValidApkFile(file: File): Boolean {
        return try {
            if (!file.exists() || file.length() < 4L) return false
            val header = ByteArray(4)
            file.inputStream().use { it.read(header) }
            header[0] == 'P'.code.toByte() &&
                header[1] == 'K'.code.toByte() &&
                header[2] == 3.toByte() &&
                header[3] == 4.toByte()
        } catch (_: Exception) {
            false
        }
    }

    private fun sanitizeFileName(name: String): String {
        val clean = name.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        return if (clean.endsWith(".apk", ignoreCase = true)) clean else "$clean.apk"
    }
}
