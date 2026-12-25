package com.rliciotti.stardewfarmeditor

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AdbSaveRepository {

    private const val PREFS_NAME = "stardew_adb_prefs"
    private const val KEY_PAIRED = "adb_paired"
    private const val BACKUP_TARGETS_PREFS = "stardew_backup_targets"

    private const val STARDEW_PKG = "com.chucklefish.stardewvalley"
    private val SAVE_ROOT_CANDIDATES = listOf(
        "/storage/emulated/0/Android/data/$STARDEW_PKG/files/Saves",
        "/storage/emulated/0/Android/data/$STARDEW_PKG/files/saves",
        "/storage/emulated/0/Android/data/com.zane.stardewvalley/files/Saves",
        "/storage/emulated/0/Android/data/abc.smapi.gameloader/files/Saves",
        "/storage/emulated/0/StardewValley"
    )

    @Volatile
    var lastError: String = ""

    @Volatile
    var activeSaveRoot: String? = null

    @Volatile
    var statusListener: ((JSONObject) -> Unit)? = null

    private var pendingWriteStream: FileOutputStream? = null
    private var pendingWriteFile: File? = null

    fun isPaired(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PAIRED, false)
    }

    fun setPaired(context: Context, paired: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PAIRED, paired)
            .apply()
    }

    fun hasSecureSettingsPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isWifiConnected(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun isWirelessDebuggingEnabled(context: Context): Boolean {
        return try {
            Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1
        } catch (_: Exception) {
            false
        }
    }

    private fun tryAutoEnableWirelessDebugging(context: Context): Boolean {
        if (!hasSecureSettingsPermission(context)) return false
        if (!isWifiConnected(context)) return false
        return try {
            if (!isWirelessDebuggingEnabled(context)) {
                Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
                Thread.sleep(900)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun getStagingDir(context: Context): File {
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "staging")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getBackupDir(context: Context): File {
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "backups")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun findDirectReadableRoot(): File? {
        // Su Android 11+ (API 30+), FUSE può restituire array vuoti per Android/data o cartelle vuote legacy:
        // considera "accesso diretto" valido SOLO se contiene davvero almeno un salvataggio leggibile!
        for (path in SAVE_ROOT_CANDIDATES) {
            val f = File(path)
            if (!f.exists() || !f.isDirectory || !f.canRead()) continue
            val children = f.listFiles() ?: continue
            val hasRealSave = children.any { sub ->
                sub.isDirectory && isSafeFolderName(sub.name) &&
                    File(sub, sub.name).let { it.exists() && it.isFile && it.canRead() && it.length() > 64L }
            }
            if (hasRealSave) return f
        }
        return null
    }

    fun isAdbConnected(context: Context): Boolean {
        return try {
            AdbConnectionManager.getInstance(context).isConnected
        } catch (_: Exception) {
            false
        }
    }

    fun buildStatusJson(context: Context): JSONObject {
        val directRoot = findDirectReadableRoot()
        val adbConnected = isAdbConnected(context)
        val accessMode = when {
            adbConnected -> "adb"
            directRoot != null -> "direct"
            else -> "none"
        }
        val gameRunning = if (adbConnected) isStardewRunning(context) else false
        return JSONObject().apply {
            put("isNativeApp", true)
            put("androidSdk", Build.VERSION.SDK_INT)
            put("connected", adbConnected || directRoot != null)
            put("adbConnected", adbConnected)
            put("accessMode", accessMode)
            put("paired", isPaired(context))
            put("hasSecureSettings", hasSecureSettingsPermission(context))
            put("wifiConnected", isWifiConnected(context))
            put("wirelessDebuggingOn", isWirelessDebuggingEnabled(context))
            put("gameRunning", gameRunning)
            put("saveRoot", activeSaveRoot ?: directRoot?.absolutePath ?: SAVE_ROOT_CANDIDATES.first())
            put("lastError", lastError)
            put("hasLastCrash", AppLogger.hasCrashFlag())
            put("localIp", getLocalWifiIpv4() ?: "127.0.0.1")
        }
    }

    private fun getLocalWifiIpv4(): String? {
        return try {
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in java.util.Collections.list(ifaces)) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in java.util.Collections.list(iface.inetAddresses)) {
                    if (addr is java.net.Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress
                        if (!ip.isNullOrBlank()) return ip
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun notifyStatus(context: Context) {
        statusListener?.invoke(buildStatusJson(context))
    }

    fun pairAndConnect(context: Context, host: String, port: Int, code: String): JSONObject {
        lastError = ""
        val cleanCode = code.trim().replace(" ", "")
        AppLogger.log("ADB", "pairAndConnect avviato: host=$host port=$port codeLen=${cleanCode.length}")
        return try {
            val mgr = AdbConnectionManager.getInstance(context)
            var pairedOk = false
            var lastPairEx: Throwable? = null

            val hostsToTry = linkedSetOf(host, "127.0.0.1")
            getLocalWifiIpv4()?.let { hostsToTry.add(it) }

            for (h in hostsToTry) {
                try {
                    AppLogger.log("ADB", "Tentativo pair($h, $port, ***)...")
                    if (mgr.pair(h, port, cleanCode)) {
                        pairedOk = true
                        AppLogger.log("ADB", "pair() riuscito su $h:$port!")
                        break
                    }
                } catch (t: Throwable) {
                    lastPairEx = t
                    AppLogger.logError("ADB", "pair($h, $port) fallito", t)
                }
            }

            if (!pairedOk) {
                val detail = lastPairEx?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "rifiutato"
                lastError = "Abbinamento non riuscito ($detail). Controlla porta e codice a 6 cifre."
                notifyStatus(context)
                return JSONObject().put("ok", false).put("error", lastError).put("status", buildStatusJson(context))
            }

            setPaired(context, true)
            Thread.sleep(600)
            val conn = connectAdb(context)
            notifyStatus(context)
            conn
        } catch (t: Throwable) {
            AppLogger.logError("ADB", "Errore grave pairAndConnect", t)
            lastError = "Errore abbinamento: ${t.javaClass.simpleName}: ${t.message}"
            notifyStatus(context)
            JSONObject().put("ok", false).put("error", lastError).put("status", buildStatusJson(context))
        }
    }

    fun connectManual(context: Context, port: Int): JSONObject {
        lastError = ""
        AppLogger.log("ADB", "connectManual avviato su porta $port")
        return try {
            val mgr = AdbConnectionManager.getInstance(context)
            if (mgr.isConnected) {
                try { mgr.disconnect() } catch (_: Exception) {}
            }
            val hostsToTry = linkedSetOf("127.0.0.1")
            getLocalWifiIpv4()?.let { hostsToTry.add(it) }

            var connected = false
            var lastEx: Throwable? = null
            for (h in hostsToTry) {
                try {
                    AppLogger.log("ADB", "Tentativo connect($h, $port)...")
                    if (mgr.connect(h, port) && mgr.isConnected) {
                        connected = true
                        AppLogger.log("ADB", "connect($h, $port) RIUSCITO!")
                        break
                    }
                } catch (t: Throwable) {
                    lastEx = t
                    AppLogger.logError("ADB", "connect($h, $port) fallito", t)
                }
            }

            if (!connected || !mgr.isConnected) {
                val detail = lastEx?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "timeout o non autorizzato"
                lastError = "Connessione manuale porta $port fallita ($detail). Verifica che la porta sia quella di «Indirizzo IP e porta» in Debug wireless e che il telefono sia abbinato."
                notifyStatus(context)
                return JSONObject().put("ok", false).put("error", lastError).put("status", buildStatusJson(context))
            }

            setPaired(context, true)
            if (!hasSecureSettingsPermission(context)) {
                try {
                    runShell(context, "pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS")
                    AppLogger.log("ADB", "WRITE_SECURE_SETTINGS concesso: ${hasSecureSettingsPermission(context)}")
                } catch (e: Exception) {
                    AppLogger.logError("ADB", "pm grant WRITE_SECURE_SETTINGS fallito", e)
                }
            }
            activeSaveRoot = detectAdbSaveRoot(context)
            AppLogger.log("ADB", "Cartella salvataggi rilevata: $activeSaveRoot")
            notifyStatus(context)
            JSONObject().put("ok", true).put("mode", "adb").put("status", buildStatusJson(context))
        } catch (t: Throwable) {
            AppLogger.logError("ADB", "Errore grave connectManual", t)
            lastError = "Errore connessione manuale: ${t.javaClass.simpleName}: ${t.message}"
            notifyStatus(context)
            JSONObject().put("ok", false).put("error", lastError).put("status", buildStatusJson(context))
        }
    }

    fun connectAdb(context: Context): JSONObject {
        lastError = ""
        AppLogger.log("ADB", "connectAdb avviato (SDK=${Build.VERSION.SDK_INT}, wifi=${isWifiConnected(context)}, paired=${isPaired(context)}, adbWifiFlag=${isWirelessDebuggingEnabled(context)}, secureSettings=${hasSecureSettingsPermission(context)})")
        // Su Android <= 10 (API < 30) usa accesso diretto se ci sono già salvataggi veri leggibili
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            val direct = findDirectReadableRoot()
            if (direct != null) {
                activeSaveRoot = direct.absolutePath
                AppLogger.log("ADB", "Accesso diretto attivo: $activeSaveRoot")
                notifyStatus(context)
                return JSONObject().put("ok", true).put("mode", "direct").put("status", buildStatusJson(context))
            }
        }

        return try {
            val mgr = AdbConnectionManager.getInstance(context)
            if (!mgr.isConnected) {
                if (!isWifiConnected(context)) {
                    lastError = "Attiva il Wi-Fi (anche un hotspot senza internet) per usare il Debug wireless."
                    AppLogger.log("ADB", "Bloccato: Wi-Fi non connesso")
                    notifyStatus(context)
                    return JSONObject().put("ok", false).put("error", lastError).put("status", buildStatusJson(context))
                }
                // Se abbiamo già WRITE_SECURE_SETTINGS, accende da solo il Debug wireless!
                val autoToggled = tryAutoEnableWirelessDebugging(context)
                AppLogger.log("ADB", "tryAutoEnableWirelessDebugging=$autoToggled")

                var connected = false
                var errTls: Throwable? = null
                var errAuto: Throwable? = null
                try {
                    AppLogger.log("ADB", "Tentativo connectTls(6000ms)...")
                    connected = mgr.connectTls(context, 6000)
                    AppLogger.log("ADB", "connectTls risultato=$connected isConnected=${mgr.isConnected}")
                } catch (t: Throwable) {
                    errTls = t
                    AppLogger.logError("ADB", "connectTls fallito", t)
                }
                if (!connected || !mgr.isConnected) {
                    try {
                        AppLogger.log("ADB", "Tentativo autoConnect(4500ms)...")
                        connected = mgr.autoConnect(context, 4500)
                        AppLogger.log("ADB", "autoConnect risultato=$connected isConnected=${mgr.isConnected}")
                    } catch (t: Throwable) {
                        errAuto = t
                        AppLogger.logError("ADB", "autoConnect fallito", t)
                    }
                }
                if (!connected || !mgr.isConnected) {
                    lastError = buildFriendlyConnectError(context, errTls ?: errAuto)
                    notifyStatus(context)
                    return JSONObject().put("ok", false).put("error", lastError).put("status", buildStatusJson(context))
                }
            }

            setPaired(context, true)
            // Auto-grant WRITE_SECURE_SETTINGS così ai prossimi avvii (anche dopo riavvio!) si riaccende da solo
            if (!hasSecureSettingsPermission(context)) {
                try {
                    runShell(context, "pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS")
                    AppLogger.log("ADB", "WRITE_SECURE_SETTINGS concesso: ${hasSecureSettingsPermission(context)}")
                } catch (e: Exception) {
                    AppLogger.logError("ADB", "pm grant fallito", e)
                }
            }
            activeSaveRoot = detectAdbSaveRoot(context)
            AppLogger.log("ADB", "Connesso! Cartella salvataggi: $activeSaveRoot")
            notifyStatus(context)
            JSONObject().put("ok", true).put("mode", "adb").put("status", buildStatusJson(context))
        } catch (t: Throwable) {
            AppLogger.logError("ADB", "Errore grave connectAdb", t)
            lastError = buildFriendlyConnectError(context, t)
            notifyStatus(context)
            JSONObject().put("ok", false).put("error", lastError).put("status", buildStatusJson(context))
        }
    }

    private fun buildFriendlyConnectError(context: Context, e: Throwable?): String {
        val raw = e?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "nessuna risposta"
        return when {
            !isWifiConnected(context) ->
                "Collega il telefono a una rete Wi-Fi e riprova."
            raw.contains("PairingRequired", ignoreCase = true) || raw.contains("AuthenticationFailed", ignoreCase = true) ->
                "Telefono non ancora abbinato con questa app ($raw). Fai prima l'abbinamento con il codice a 6 cifre."
            raw.contains("Timed out", ignoreCase = true) ->
                "Scoperta automatica mDNS scaduta ($raw). Se Debug wireless è già acceso, inserisci la porta di «Indirizzo IP e porta» nella sezione Connessione manuale qui sotto!"
            else ->
                "Connessione Debug wireless fallita ($raw). Prova «Connessione manuale con porta» qui sotto oppure copia i log."
        }
    }

    private fun sq(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun isSafeFolderName(name: String): Boolean {
        if (name.isBlank() || name.length > 160) return false
        if (name.contains('/') || name.contains('\\') || name.contains("..") || name.contains('\u0000') || name.contains('\n') || name.contains('\r')) {
            return false
        }
        return true
    }

    private fun getAllowedBaseDirs(rootPath: String): List<String> {
        val cleanRoot = rootPath.trimEnd('/')
        val parent = cleanRoot.substringBeforeLast('/', "")
        val list = mutableListOf(cleanRoot)
        if (parent.startsWith("/storage/emulated/0/") && parent.length > "/storage/emulated/0/".length) {
            list.add(parent)
        }
        return list
    }

    private fun isAllowedSavePath(path: String?, rootPath: String): Boolean {
        if (path.isNullOrBlank() || path.length > 512) return false
        if (path.contains("..") || path.contains('\u0000') || path.contains('\n') || path.contains('\r') || path.contains('\'')) {
            return false
        }
        if (!path.startsWith("/storage/emulated/0/")) return false
        val allowedBases = getAllowedBaseDirs(rootPath)
        return allowedBases.any { base -> path.startsWith("$base/") }
    }

    private fun saveBackupTarget(context: Context, backupName: String, fullPath: String, isEmergency: Boolean) {
        val meta = JSONObject().put("fullPath", fullPath).put("isEmergency", isEmergency).toString()
        context.getSharedPreferences(BACKUP_TARGETS_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(backupName, meta)
            .apply()
    }

    private fun getBackupTarget(context: Context, backupName: String): Pair<String?, Boolean> {
        val raw = context.getSharedPreferences(BACKUP_TARGETS_PREFS, Context.MODE_PRIVATE)
            .getString(backupName, null) ?: return Pair(null, false)
        return try {
            val obj = JSONObject(raw)
            Pair(obj.optString("fullPath", "").ifBlank { null }, obj.optBoolean("isEmergency", false))
        } catch (_: Exception) {
            Pair(null, false)
        }
    }

    fun runShell(context: Context, command: String): String {
        val mgr = AdbConnectionManager.getInstance(context)
        if (!mgr.isConnected) throw IllegalStateException("ADB non connesso")
        mgr.openStream("shell:$command").use { stream ->
            stream.openInputStream().use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val read = try {
                        input.read(buf)
                    } catch (e: java.io.IOException) {
                        // In libadb-android 3.1.1, AdbStream.read() lancia IOException("Stream closed.") al normale EOF
                        if (stream.isClosed || e.message?.contains("Stream closed", ignoreCase = true) == true) {
                            break
                        }
                        throw e
                    }
                    if (read <= 0) break
                    out.write(buf, 0, read)
                }
                return out.toString(StandardCharsets.UTF_8.name())
            }
        }
    }

    private fun detectAdbSaveRoot(context: Context): String {
        // 1. Cerca tra i percorsi noti quello che contiene davvero almeno una sottocartella con SaveGameInfo o file salvataggio
        var firstExistingDir: String? = null
        for (cand in SAVE_ROOT_CANDIDATES) {
            val out = runShell(
                context,
                "if [ -d ${sq(cand)} ]; then " +
                    "if ls ${sq(cand)}/*/SaveGameInfo >/dev/null 2>&1; then echo HAS_SAVES; else echo EXISTS; fi; " +
                "fi"
            ).trim()
            if (out == "HAS_SAVES") return cand
            if (out == "EXISTS" && firstExistingDir == null) firstExistingDir = cand
        }
        // 2. Scansione smart di tutti i package in Android/data (trova anche SMAPI, Play Pass, varianti maiuscole/minuscole)
        val foundInfo = runShell(
            context,
            "find /storage/emulated/0/Android/data -maxdepth 4 -name SaveGameInfo 2>/dev/null | head -n 1"
        ).trim()
        if (foundInfo.endsWith("/SaveGameInfo")) {
            // /.../Saves/<FarmFolder>/SaveGameInfo -> /.../Saves
            val farmDir = foundInfo.substringBeforeLast('/')
            val savesRoot = farmDir.substringBeforeLast('/')
            if (savesRoot.startsWith("/storage/")) return savesRoot
        }
        return firstExistingDir ?: SAVE_ROOT_CANDIDATES.first()
    }

    private fun isStardewRunning(context: Context): Boolean {
        return try {
            val out = runShell(context, "pidof $STARDEW_PKG").trim()
            out.isNotEmpty() && out.any { it.isDigit() }
        } catch (_: Exception) {
            false
        }
    }

    fun listSaves(context: Context): JSONObject {
        val savesList = mutableListOf<JSONObject>()
        val directRoot = findDirectReadableRoot()
        val adbConnected = isAdbConnected(context)

        if (!adbConnected && directRoot == null) {
            return JSONObject()
                .put("ok", false)
                .put("error", "Accesso ai salvataggi non ancora connesso.")
                .put("saves", JSONArray())
                .put("backups", listBackups(context))
                .put("status", buildStatusJson(context))
        }

        return try {
            val infoDir = File(getStagingDir(context), "info").apply { mkdirs() }
            if (adbConnected) {
                val rootPath = detectAdbSaveRoot(context).also { activeSaveRoot = it }
                val cleanRoot = rootPath.trimEnd('/')
                val parentFilesDir = cleanRoot.substringBeforeLast('/', "")

                // Log rapido dei file presenti (utile per diagnostica emergency save)
                val diagLs = runShell(
                    context,
                    "ls -1 ${sq(parentFilesDir)} 2>/dev/null | tr '\\n' ','; echo ' || '; ls -1 ${sq(cleanRoot)} 2>/dev/null | tr '\\n' ','"
                ).trim()
                AppLogger.log("SAVES", "Contenuto files/ & Saves/: $diagLs")

                // Scansione universale di TUTTI i file XML </SaveGame> in files/, Saves/ e sottocartelle di Saves/
                // Trova sia i salvataggi standard del mattino (<Farm>/<Farm>) sia i salvataggi in corso (EMERGENCY_SAVE, *_SVEMER, ecc.)
                val scanCmd = """
                    R=${sq(cleanRoot)}
                    P=${sq(parentFilesDir)}
                    for f in "${'$'}P"/* "${'$'}P"/*/* "${'$'}R"/* "${'$'}R"/*/*; do
                      [ -f "${'$'}f" ] || continue
                      b="${'$'}{f##*/}"
                      case "${'$'}b" in
                        *_old|*.bak|*.tmp|*.stardew_tmp|*.restore_tmp|SaveGameInfo|SaveGameInfo_*|startup_preferences|RESTORE_INFO|EMERGENCY_SAVE_INFO|*.json|*.log) continue ;;
                      esac
                      sz=${'$'}(stat -c '%s' "${'$'}f" 2>/dev/null || wc -c < "${'$'}f" 2>/dev/null)
                      mt=${'$'}(stat -c '%Y' "${'$'}f" 2>/dev/null || echo 0)
                      if [ "${'$'}{sz:-0}" -gt 1024 ] && tail -c 80 "${'$'}f" 2>/dev/null | grep -q '</SaveGame>'; then
                        echo "${'$'}sz|${'$'}mt|${'$'}f"
                      fi
                    done
                """.trimIndent()
                val foundRaw = runShell(context, scanCmd)
                val seenPaths = linkedSetOf<String>()

                for (line in foundRaw.lines()) {
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue
                    val parts = trimmed.split('|', limit = 3)
                    if (parts.size < 3) continue
                    val sizeBytes = parts[0].trim().toLongOrNull() ?: 0L
                    val mtimeSec = parts[1].trim().toLongOrNull() ?: 0L
                    val fullPath = parts[2].trim()
                    if (fullPath.isEmpty() || !seenPaths.add(fullPath)) continue
                    if (!isAllowedSavePath(fullPath, cleanRoot)) continue

                    val fileName = fullPath.substringAfterLast('/')
                    val parentDir = fullPath.substringBeforeLast('/')
                    val parentName = parentDir.substringAfterLast('/')
                    val isDirectFarmSubdir = (parentDir.substringBeforeLast('/') == cleanRoot) && (parentName == fileName)
                    val isEmergency = !isDirectFarmSubdir ||
                        fileName.contains("EMERG", ignoreCase = true) ||
                        parentName.contains("EMERG", ignoreCase = true)

                    val folderKey = when {
                        isDirectFarmSubdir -> parentName
                        isEmergency && parentDir != cleanRoot && parentDir != parentFilesDir -> "${parentName}_${fileName}"
                        else -> fileName
                    }.replace(Regex("[^A-Za-z0-9_.-]"), "_").replace("__", "_")

                    var meta: Map<String, String> = emptyMap()
                    if (!isEmergency) {
                        val localInfo = File(infoDir, "${folderKey}_SaveGameInfo")
                        val infoPath = "$parentDir/SaveGameInfo"
                        runShell(context, "if [ -f ${sq(infoPath)} ]; then cp -f ${sq(infoPath)} ${sq(localInfo.absolutePath)}; fi")
                        meta = parseSaveGameInfo(localInfo)
                    }
                    if (meta.isEmpty() || isEmergency) {
                        // Estrae testa (256 KB: <player>, <farmName>, <money>) + coda (64 KB: <dayOfMonth>, <currentSeason>, <year>, <timeOfDay>)
                        val localSnippet = File(infoDir, "${folderKey}_snippet.xml")
                        runShell(
                            context,
                            "{ head -c 262144 ${sq(fullPath)}; echo ''; tail -c 65536 ${sq(fullPath)}; } > ${sq(localSnippet.absolutePath)} 2>/dev/null"
                        )
                        val xmlMeta = parseSaveGameSnippet(localSnippet)
                        if (xmlMeta.isNotEmpty()) {
                            meta = meta + xmlMeta
                        }
                    }

                    val relDisplay = if (fullPath.startsWith("$cleanRoot/")) {
                        fullPath.removePrefix("$cleanRoot/")
                    } else {
                        fullPath.substringAfterLast('/')
                    }
                    savesList.add(
                        buildSaveEntryJson(
                            folder = folderKey,
                            fileName = fileName,
                            fullPath = fullPath,
                            relPath = relDisplay,
                            isEmergency = isEmergency,
                            sizeBytes = sizeBytes,
                            lastModifiedMs = mtimeSec * 1000L,
                            meta = meta
                        )
                    )
                }
                AppLogger.log("SAVES", "Trovati ${savesList.size} salvataggi (${savesList.count { it.optBoolean("isEmergency") }} in corso)")
            } else if (directRoot != null) {
                activeSaveRoot = directRoot.absolutePath
                val cleanRoot = directRoot.absolutePath.trimEnd('/')
                val candidates = mutableListOf<File>()
                directRoot.parentFile?.listFiles()?.filter { it.isFile }?.let { candidates.addAll(it) }
                directRoot.listFiles()?.forEach { child ->
                    if (child.isFile) candidates.add(child)
                    else if (child.isDirectory && isSafeFolderName(child.name)) {
                        child.listFiles()?.filter { it.isFile }?.let { candidates.addAll(it) }
                    }
                }
                val skipNames = setOf("SaveGameInfo", "startup_preferences", "RESTORE_INFO", "EMERGENCY_SAVE_INFO")
                for (f in candidates) {
                    val name = f.name
                    if (name in skipNames || name.endsWith("_old") || name.endsWith(".bak") || name.endsWith(".tmp") || name.startsWith("SaveGameInfo_")) continue
                    if (f.length() <= 1024L || !endsWithSaveGameTag(f)) continue
                    val parentDir = f.parentFile?.absolutePath ?: continue
                    val parentName = f.parentFile?.name ?: ""
                    val isDirectFarmSubdir = (f.parentFile?.parentFile?.absolutePath == cleanRoot) && (parentName == name)
                    val isEmergency = !isDirectFarmSubdir || name.contains("EMERG", ignoreCase = true) || parentName.contains("EMERG", ignoreCase = true)
                    val folderKey = if (isDirectFarmSubdir) parentName else name.replace(Regex("[^A-Za-z0-9_.-]"), "_")
                    val meta = if (!isEmergency) {
                        parseSaveGameInfo(File(f.parentFile, "SaveGameInfo")).ifEmpty { parseSaveGameFileHeadTail(f) }
                    } else {
                        parseSaveGameFileHeadTail(f)
                    }
                    val relDisplay = if (f.absolutePath.startsWith("$cleanRoot/")) f.absolutePath.removePrefix("$cleanRoot/") else name
                    savesList.add(
                        buildSaveEntryJson(
                            folder = folderKey,
                            fileName = name,
                            fullPath = f.absolutePath,
                            relPath = relDisplay,
                            isEmergency = isEmergency,
                            sizeBytes = f.length(),
                            lastModifiedMs = f.lastModified(),
                            meta = meta
                        )
                    )
                }
            }

            // Metti i salvataggi "in corso" (emergenza) in cima, poi ordina per data più recente
            savesList.sortWith(
                compareByDescending<JSONObject> { it.optBoolean("isEmergency", false) }
                    .thenByDescending { it.optLong("lastModifiedMs", 0L) }
            )
            val savesArr = JSONArray()
            savesList.forEach { savesArr.put(it) }

            JSONObject()
                .put("ok", true)
                .put("saves", savesArr)
                .put("backups", listBackups(context))
                .put("status", buildStatusJson(context))
        } catch (e: Exception) {
            lastError = "Errore lettura cartella salvataggi: ${e.message ?: e.javaClass.simpleName}"
            JSONObject()
                .put("ok", false)
                .put("error", lastError)
                .put("saves", JSONArray())
                .put("backups", listBackups(context))
                .put("status", buildStatusJson(context))
        }
    }

    private fun buildSaveEntryJson(
        folder: String,
        fileName: String,
        fullPath: String,
        relPath: String,
        isEmergency: Boolean,
        sizeBytes: Long,
        lastModifiedMs: Long,
        meta: Map<String, String>
    ): JSONObject {
        return JSONObject().apply {
            put("folderName", folder)
            put("fileName", fileName)
            put("fullPath", fullPath)
            put("relPath", relPath)
            put("isEmergency", isEmergency)
            put("sizeBytes", sizeBytes)
            put("lastModifiedMs", lastModifiedMs)
            put("farmName", meta["farmName"] ?: folder.substringBeforeLast('_'))
            put("playerName", meta["name"] ?: "")
            put("season", meta["currentSeason"] ?: "")
            put("day", meta["dayOfMonth"]?.toIntOrNull() ?: 0)
            put("year", meta["year"]?.toIntOrNull() ?: 0)
            put("money", meta["money"]?.toLongOrNull() ?: -1L)
            put("timeOfDay", meta["timeOfDay"]?.toIntOrNull() ?: 0)
        }
    }

    private fun parseSaveGameInfo(file: File): Map<String, String> {
        if (!file.exists() || file.length() == 0L || file.length() > 512_000L) return emptyMap()
        return try {
            val txt = file.readText(StandardCharsets.UTF_8)
            val tags = listOf("name", "farmName", "currentSeason", "dayOfMonth", "year", "money", "timeOfDay")
            val map = mutableMapOf<String, String>()
            for (tag in tags) {
                val m = Regex("<$tag>([^<]{1,80})</$tag>").find(txt)
                if (m != null) map[tag] = m.groupValues[1].trim()
            }
            map
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun parseSaveGameSnippet(file: File): Map<String, String> {
        if (!file.exists() || file.length() == 0L || file.length() > 1_048_576L) return emptyMap()
        return try {
            val txt = file.readText(StandardCharsets.UTF_8)
            extractMetadataFromSaveText(txt)
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun parseSaveGameFileHeadTail(file: File): Map<String, String> {
        if (!file.exists() || file.length() == 0L) return emptyMap()
        return try {
            val len = file.length()
            val headLen = minOf(len, 262_144L).toInt()
            val tailLen = minOf(len, 65_536L).toInt()
            val sb = StringBuilder(headLen + tailLen + 16)
            java.io.RandomAccessFile(file, "r").use { raf ->
                val headBuf = ByteArray(headLen)
                raf.readFully(headBuf)
                sb.append(String(headBuf, StandardCharsets.UTF_8))
                sb.append('\n')
                if (len > headLen) {
                    val tailBuf = ByteArray(tailLen)
                    raf.seek(len - tailLen)
                    raf.readFully(tailBuf)
                    sb.append(String(tailBuf, StandardCharsets.UTF_8))
                }
            }
            extractMetadataFromSaveText(sb.toString())
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun extractMetadataFromSaveText(txt: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        // <player><name> è sempre il nome del giocatore (evita di prendere <name> di un oggetto)
        Regex("<player[^>]*>\\s*<name>([^<]{1,80})</name>").find(txt)?.let {
            map["name"] = it.groupValues[1].trim()
        }
        Regex("<farmName>([^<]{1,80})</farmName>").find(txt)?.let {
            map["farmName"] = it.groupValues[1].trim()
        }
        Regex("<money>(\\d{1,12})</money>").find(txt)?.let {
            map["money"] = it.groupValues[1].trim()
        }
        // Per data e ora prendi l'ultima occorrenza (sta in fondo a <SaveGame>, dopo </locations>)
        for (tag in listOf("currentSeason", "dayOfMonth", "year", "timeOfDay")) {
            val matches = Regex("<$tag>([^<]{1,40})</$tag>").findAll(txt).toList()
            if (matches.isNotEmpty()) {
                map[tag] = matches.last().groupValues[1].trim()
            }
        }
        return map
    }

    fun stageSaveForWebView(context: Context, folderName: String, fullPath: String? = null): JSONObject {
        if (!isSafeFolderName(folderName)) {
            return JSONObject().put("ok", false).put("error", "Nome salvataggio non valido.")
        }
        return try {
            val stagingFile = File(getStagingDir(context), "active_save.xml")
            if (stagingFile.exists()) stagingFile.delete()

            val directRoot = findDirectReadableRoot()
            val adbConnected = isAdbConnected(context)
            var resolvedPath = ""
            if (adbConnected) {
                val rootPath = activeSaveRoot ?: detectAdbSaveRoot(context).also { activeSaveRoot = it }
                val src = if (!fullPath.isNullOrBlank()) {
                    if (!isAllowedSavePath(fullPath, rootPath)) {
                        return JSONObject().put("ok", false).put("error", "Percorso salvataggio non consentito.")
                    }
                    fullPath
                } else {
                    "$rootPath/$folderName/$folderName"
                }
                resolvedPath = src
                val out = runShell(context, "cp -f ${sq(src)} ${sq(stagingFile.absolutePath)} 2>&1 && echo COPY_OK").trim()
                if (!out.endsWith("COPY_OK") || !stagingFile.exists()) {
                    return JSONObject().put("ok", false).put("error", "Impossibile copiare il salvataggio: $out")
                }
            } else if (directRoot != null) {
                val rootPath = directRoot.absolutePath
                val src = if (!fullPath.isNullOrBlank()) {
                    if (!isAllowedSavePath(fullPath, rootPath)) {
                        return JSONObject().put("ok", false).put("error", "Percorso salvataggio non consentito.")
                    }
                    File(fullPath)
                } else {
                    File(File(directRoot, folderName), folderName)
                }
                resolvedPath = src.absolutePath
                if (!src.exists()) {
                    return JSONObject().put("ok", false).put("error", "File salvataggio non trovato.")
                }
                src.copyTo(stagingFile, overwrite = true)
            } else {
                return JSONObject().put("ok", false).put("error", "Accesso ADB non connesso.")
            }

            if (stagingFile.length() < 64L || !endsWithSaveGameTag(stagingFile)) {
                return JSONObject().put("ok", false).put("error", "Il file copiato risulta incompleto (</SaveGame> mancante).")
            }

            val fileName = resolvedPath.substringAfterLast('/')
            val rootRef = (activeSaveRoot ?: directRoot?.absolutePath ?: "").trimEnd('/')
            val parentDir = resolvedPath.substringBeforeLast('/')
            val parentName = parentDir.substringAfterLast('/')
            val isDirectFarm = rootRef.isNotEmpty() && parentDir.substringBeforeLast('/') == rootRef && parentName == fileName
            val isEmergency = !isDirectFarm || fileName.contains("EMERG", ignoreCase = true)

            JSONObject().apply {
                put("ok", true)
                put("folderName", folderName)
                put("fileName", fileName)
                put("fullPath", resolvedPath)
                put("isEmergency", isEmergency)
                put("sizeBytes", stagingFile.length())
                put("url", "https://appassets.androidplatform.net/staging/active_save.xml?t=${System.currentTimeMillis()}")
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "Errore caricamento: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    @Synchronized
    fun beginSaveWrite(context: Context): Boolean {
        return try {
            pendingWriteStream?.close()
            val f = File(getStagingDir(context), "pending_save.xml")
            if (f.exists()) f.delete()
            pendingWriteFile = f
            pendingWriteStream = FileOutputStream(f, false)
            true
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun appendSaveChunk(chunk: String): Boolean {
        return try {
            val os = pendingWriteStream ?: return false
            os.write(chunk.toByteArray(StandardCharsets.UTF_8))
            true
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun commitSaveWrite(context: Context, folderName: String, fullPath: String? = null): JSONObject {
        try {
            pendingWriteStream?.flush()
            pendingWriteStream?.close()
        } catch (_: Exception) {
        } finally {
            pendingWriteStream = null
        }

        val pending = pendingWriteFile ?: File(getStagingDir(context), "pending_save.xml")
        if (!isSafeFolderName(folderName)) {
            return JSONObject().put("ok", false).put("error", "Nome cartella non valido.")
        }
        if (!pending.exists() || pending.length() < 64L || !endsWithSaveGameTag(pending)) {
            return JSONObject().put("ok", false).put("error", "Verifica XML fallita prima della scrittura (</SaveGame> mancante). Nessun file toccato.")
        }

        return try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val backupFile = File(getBackupDir(context), "${folderName}__${stamp}.bak")
            val directRoot = findDirectReadableRoot()
            val adbConnected = isAdbConnected(context)
            var resolvedDest = ""
            var isEmergency = false

            if (adbConnected) {
                val rootPath = activeSaveRoot ?: detectAdbSaveRoot(context).also { activeSaveRoot = it }
                val destFile = if (!fullPath.isNullOrBlank()) {
                    if (!isAllowedSavePath(fullPath, rootPath)) {
                        return JSONObject().put("ok", false).put("error", "Percorso destinazione non consentito.")
                    }
                    fullPath
                } else {
                    "$rootPath/$folderName/$folderName"
                }
                resolvedDest = destFile
                val cleanRoot = rootPath.trimEnd('/')
                val parentDir = destFile.substringBeforeLast('/')
                val fileName = destFile.substringAfterLast('/')
                isEmergency = !(parentDir.substringBeforeLast('/') == cleanRoot && parentDir.substringAfterLast('/') == fileName) ||
                    fileName.contains("EMERG", ignoreCase = true)
                val tmpFile = "$destFile.stardew_tmp"

                // 1. Backup automatico dell'originale prima di sovrascrivere
                runShell(context, "if [ -f ${sq(destFile)} ]; then cp -f ${sq(destFile)} ${sq(backupFile.absolutePath)}; fi")

                // 2. Copia su file temporaneo + verifica integrità + rename atomico
                val cmd = "cp -f ${sq(pending.absolutePath)} ${sq(tmpFile)} && " +
                    "tail -c 40 ${sq(tmpFile)} | grep -q '</SaveGame>' && " +
                    "mv -f ${sq(tmpFile)} ${sq(destFile)} && echo WRITE_OK"
                val out = runShell(context, cmd).trim()
                if (!out.endsWith("WRITE_OK")) {
                    runShell(context, "rm -f ${sq(tmpFile)}")
                    return JSONObject().put("ok", false).put("error", "Scrittura fallita (file originale intatto): $out")
                }
            } else if (directRoot != null) {
                val rootPath = directRoot.absolutePath
                val destFile = if (!fullPath.isNullOrBlank()) {
                    if (!isAllowedSavePath(fullPath, rootPath)) {
                        return JSONObject().put("ok", false).put("error", "Percorso destinazione non consentito.")
                    }
                    File(fullPath)
                } else {
                    File(File(directRoot, folderName), folderName)
                }
                resolvedDest = destFile.absolutePath
                isEmergency = destFile.parentFile?.name != destFile.name || destFile.name.contains("EMERG", ignoreCase = true)
                val tmpFile = File("${destFile.absolutePath}.stardew_tmp")
                if (destFile.exists()) destFile.copyTo(backupFile, overwrite = true)
                pending.copyTo(tmpFile, overwrite = true)
                if (!endsWithSaveGameTag(tmpFile)) {
                    tmpFile.delete()
                    return JSONObject().put("ok", false).put("error", "Verifica file temporaneo fallita.")
                }
                if (!tmpFile.renameTo(destFile)) {
                    tmpFile.copyTo(destFile, overwrite = true)
                    tmpFile.delete()
                }
            } else {
                return JSONObject().put("ok", false).put("error", "Accesso ADB non connesso. Ricollega e riprova.")
            }

            if (backupFile.exists() && resolvedDest.isNotEmpty()) {
                saveBackupTarget(context, backupFile.name, resolvedDest, isEmergency)
            }
            pruneOldBackups(context, 12)
            pending.delete()

            JSONObject().apply {
                put("ok", true)
                put("folderName", folderName)
                put("fullPath", resolvedDest)
                put("isEmergency", isEmergency)
                put("backupName", if (backupFile.exists()) backupFile.name else "")
                put("backups", listBackups(context))
                put("gameRunning", isAdbConnected(context) && isStardewRunning(context))
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "Errore durante la sovrascrittura: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun listBackups(context: Context): JSONArray {
        val arr = JSONArray()
        val files = getBackupDir(context).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".bak") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
        for (f in files) {
            val folder = f.name.substringBefore("__")
            val (targetPath, isEmerg) = getBackupTarget(context, f.name)
            arr.put(JSONObject().apply {
                put("backupName", f.name)
                put("folderName", folder)
                put("fullPath", targetPath ?: "")
                put("isEmergency", isEmerg)
                put("sizeBytes", f.length())
                put("lastModifiedMs", f.lastModified())
            })
        }
        return arr
    }

    fun restoreBackup(context: Context, backupName: String, folderName: String, fullPath: String? = null): JSONObject {
        if (!isSafeFolderName(backupName) || !isSafeFolderName(folderName)) {
            return JSONObject().put("ok", false).put("error", "Parametri backup non validi.")
        }
        val bakFile = File(getBackupDir(context), backupName)
        if (!bakFile.exists() || !endsWithSaveGameTag(bakFile)) {
            return JSONObject().put("ok", false).put("error", "File di backup non trovato o danneggiato.")
        }
        val (savedTarget, _) = getBackupTarget(context, backupName)
        val requestedPath = fullPath?.ifBlank { null } ?: savedTarget
        return try {
            val directRoot = findDirectReadableRoot()
            val adbConnected = isAdbConnected(context)
            if (adbConnected) {
                val rootPath = activeSaveRoot ?: detectAdbSaveRoot(context).also { activeSaveRoot = it }
                val destFile = if (!requestedPath.isNullOrBlank() && isAllowedSavePath(requestedPath, rootPath)) {
                    requestedPath
                } else {
                    "$rootPath/$folderName/$folderName"
                }
                val tmpFile = "$destFile.restore_tmp"
                val out = runShell(
                    context,
                    "cp -f ${sq(bakFile.absolutePath)} ${sq(tmpFile)} && mv -f ${sq(tmpFile)} ${sq(destFile)} && echo RESTORE_OK"
                ).trim()
                if (!out.endsWith("RESTORE_OK")) {
                    return JSONObject().put("ok", false).put("error", "Ripristino fallito: $out")
                }
            } else if (directRoot != null) {
                val rootPath = directRoot.absolutePath
                val destFile = if (!requestedPath.isNullOrBlank() && isAllowedSavePath(requestedPath, rootPath)) {
                    File(requestedPath)
                } else {
                    File(File(directRoot, folderName), folderName)
                }
                bakFile.copyTo(destFile, overwrite = true)
            } else {
                return JSONObject().put("ok", false).put("error", "Connetti prima l'accesso ADB.")
            }
            JSONObject().put("ok", true).put("folderName", folderName).put("backupName", backupName)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "Errore ripristino: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun pruneOldBackups(context: Context, keep: Int) {
        val files = getBackupDir(context).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".bak") }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        if (files.size > keep) {
            files.drop(keep).forEach { it.delete() }
        }
    }

    private fun endsWithSaveGameTag(file: File): Boolean {
        return try {
            val len = file.length()
            if (len < 12L) return false
            val tailSize = minOf(len, 64L).toInt()
            val buf = ByteArray(tailSize)
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(len - tailSize)
                raf.readFully(buf)
            }
            String(buf, StandardCharsets.UTF_8).trimEnd().endsWith("</SaveGame>")
        } catch (_: Exception) {
            false
        }
    }
}
