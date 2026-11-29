package com.rejoin.controller

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Process
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object CookieInstaller {
    data class InstallResult(val cookieStatus: String, val message: String)
    data class SqliteCookieProbe(
        val supported: Boolean = true,
        val hasDb: Boolean = false,
        val cookieValue: String = "",
        val cookieStatus: String = "unverified",
        val username: String = "",
    )

    data class SqliteColumnSpec(
        val name: String,
        val type: String,
        val notNull: Boolean,
        val hasDefault: Boolean,
    )

    internal fun missingRequiredDefaults(
        existingKeys: Set<String>,
        specs: List<SqliteColumnSpec>,
    ): Map<String, Any> {
        val out = linkedMapOf<String, Any>()
        for (spec in specs) {
            if (spec.name in existingKeys || !spec.notNull || spec.hasDefault) continue
            val t = spec.type.uppercase()
            out[spec.name] = when {
                "INT" in t -> 0
                "BLOB" in t -> ByteArray(0)
                "REAL" in t || "FLOAT" in t || "DOUB" in t -> 0.0
                else -> ""
            }
        }
        return out
    }

    internal fun ensureDefaultValuesForColumns(values: ContentValues, specs: List<SqliteColumnSpec>) {
        val defaults = missingRequiredDefaults(values.keySet(), specs)
        for ((name, v) in defaults) {
            when (v) {
                is Int -> values.put(name, v)
                is ByteArray -> values.put(name, v)
                is Double -> values.put(name, v)
                else -> values.put(name, v.toString())
            }
        }
    }

    internal fun ensureFallbackChromiumSchema(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS meta(key LONGVARCHAR NOT NULL UNIQUE PRIMARY KEY, value LONGVARCHAR)")
        db.execSQL("INSERT OR IGNORE INTO meta(key, value) VALUES('version', '10')")
        db.execSQL("INSERT OR IGNORE INTO meta(key, value) VALUES('last_compatible_version', '10')")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS cookies(
                creation_utc INTEGER NOT NULL,
                host_key TEXT NOT NULL,
                top_frame_site_key TEXT NOT NULL,
                name TEXT NOT NULL,
                value TEXT NOT NULL,
                encrypted_value BLOB NOT NULL,
                path TEXT NOT NULL,
                expires_utc INTEGER NOT NULL,
                is_secure INTEGER NOT NULL,
                is_httponly INTEGER NOT NULL,
                last_access_utc INTEGER NOT NULL,
                has_expires INTEGER NOT NULL,
                is_persistent INTEGER NOT NULL,
                priority INTEGER NOT NULL,
                samesite INTEGER NOT NULL,
                source_scheme INTEGER NOT NULL,
                source_port INTEGER NOT NULL,
                is_same_party INTEGER NOT NULL,
                last_update_utc INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS domain ON cookies(host_key, top_frame_site_key, name, path)")
    }

    private fun candidatePaths(pkg: String): List<String> = listOf(
        "/data/data/$pkg/app_webview/Default/Cookies",
        "/data/data/$pkg/app_webview/Cookies",
        "/data/user/0/$pkg/app_webview/Default/Cookies",
    )

    fun findCookieDbPath(pkg: String, requireNonEmpty: Boolean = false): String? {
        if (!ConfigLimits.isAllowedPackage(pkg)) return null
        val flag = if (requireNonEmpty) "-s" else "-f"
        val cmd = candidatePaths(pkg).joinToString("\n") { path ->
            val q = RootShell.quote(path)
            "[ $flag $q ] && { echo $q; exit 0; }"
        }
        val out = RootShell.runRaw(cmd, check = false, timeoutSec = 5).output.trim()
        return out.lines().firstOrNull { it.trim().startsWith("/") }?.trim()
    }

    fun quickCookieDbPresence(pkgs: Collection<String>): Map<String, Boolean> {
        val allowed = pkgs.filter { ConfigLimits.isAllowedPackage(it) }
        if (allowed.isEmpty()) return emptyMap()
        val script = allowed.joinToString("\n") { pkg ->
            val cond = candidatePaths(pkg).joinToString(" || ") { "[ -s ${RootShell.quote(it)} ]" }
            "if $cond; then echo ${RootShell.quote("$pkg:1")}; else echo ${RootShell.quote("$pkg:0")}; fi"
        }
        val out = RootShell.runRaw(script, check = false, timeoutSec = 5).output
        val result = linkedMapOf<String, Boolean>()
        for (line in out.lineSequence()) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val pkg = line.substring(0, idx).trim()
            val present = line.substring(idx + 1).trim() == "1"
            result[pkg] = present
        }
        return result
    }

    fun validateCookieWithRoblox(rawCookie: String): Pair<String, String> {
        val cookie = rawCookie.trim().removePrefix(".ROBLOSECURITY=").trim()
        if (cookie.isEmpty()) return "invalid" to ""
        return try {
            val conn = (URL("https://users.roblox.com/v1/users/authenticated").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 7000
                readTimeout = 7000
                setRequestProperty("Cookie", ".ROBLOSECURITY=$cookie")
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
                setRequestProperty("Accept", "application/json, text/plain, */*")
            }
            try {
                when (conn.responseCode) {
                    200 -> {
                        val obj = JSONObject(conn.inputStream.bufferedReader().readText())
                        val name = obj.optString("name", "").trim()
                        if (name.isNotEmpty()) "valid" to name else "valid" to ""
                    }
                    401 -> "invalid" to ""
                    else -> "unverified" to ""
                }
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            "unverified" to ""
        }
    }

    private fun resolvePkgUidGid(context: Context, pkg: String, remotePath: String): String {
        for (probeTarget in listOf(remotePath, "/data/data/$pkg", "/data/user/0/$pkg")) {
            val out = RootShell.run(listOf("/system/bin/stat", "-c", "%u:%g", probeTarget), check = false, timeoutSec = 4).output.trim()
            if (Regex("""^\d+:\d+$""").matches(out)) return out
        }
        return try {
            val uid = context.packageManager.getApplicationInfo(pkg, 0).uid
            "$uid:$uid"
        } catch (_: Exception) {
            ""
        }
    }

    private fun ensureCookieDbPath(pkg: String, uidGid: String): String {
        findCookieDbPath(pkg, requireNonEmpty = true)?.let { return it }
        val qPkg = RootShell.quote(pkg)
        RootShell.runRaw(
            "/system/bin/am start --user 0 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $qPkg >/dev/null 2>&1 || /system/bin/monkey -p $qPkg -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true",
            check = false,
            timeoutSec = 8,
        )
        val deadline = System.currentTimeMillis() + 12_000L
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(500)
            val created = findCookieDbPath(pkg, requireNonEmpty = true)
            if (created != null) {
                Thread.sleep(900)
                RootShell.run(listOf("/system/bin/am", "force-stop", "--user", "0", pkg), check = false, timeoutSec = 5)
                Thread.sleep(400)
                return created
            }
        }
        RootShell.run(listOf("/system/bin/am", "force-stop", "--user", "0", pkg), check = false, timeoutSec = 5)
        Thread.sleep(300)
        findCookieDbPath(pkg, requireNonEmpty = false)?.let { return it }

        // Last resort on freshly-installed clones: create WebView Default directory so SQLite schema can be initialized directly.
        val defaultPath = "/data/data/$pkg/app_webview/Default/Cookies"
        val parentDir = "/data/data/$pkg/app_webview/Default"
        val qParent = RootShell.quote(parentDir)
        val qAppWeb = RootShell.quote("/data/data/$pkg/app_webview")
        val ownCmd = if (uidGid.isNotEmpty()) {
            "chown ${RootShell.quote(uidGid)} $qAppWeb $qParent 2>/dev/null || true"
        } else {
            "true"
        }
        RootShell.runRaw("mkdir -p $qParent && chmod 771 $qAppWeb $qParent && $ownCmd", check = false, timeoutSec = 5)
        return defaultPath
    }

    fun readCookieFromSqlite(context: Context, pkg: String, verifyRemote: Boolean = false): SqliteCookieProbe {
        if (!ConfigLimits.isAllowedPackage(pkg)) return SqliteCookieProbe(supported = false)
        val remotePath = findCookieDbPath(pkg) ?: return SqliteCookieProbe(supported = true, hasDb = false)
        val myUid = Process.myUid()
        val workDir = File(context.cacheDir, "ck_probe_${pkg.replace('.', '_')}")
        workDir.mkdirs()
        val localDb = File(workDir, "Cookies")
        try {
            RootShell.runRaw(
                "cp ${RootShell.quote(remotePath)} ${RootShell.quote(localDb.absolutePath)} && " +
                    "(cp ${RootShell.quote("$remotePath-wal")} ${RootShell.quote("${localDb.absolutePath}-wal")} 2>/dev/null || true) && " +
                    "(cp ${RootShell.quote("$remotePath-shm")} ${RootShell.quote("${localDb.absolutePath}-shm")} 2>/dev/null || true) && " +
                    "chown $myUid:$myUid ${RootShell.quote(workDir.absolutePath)}/* && chmod 600 ${RootShell.quote(workDir.absolutePath)}/*",
                check = false,
                timeoutSec = 6,
            )
            if (!localDb.exists() || localDb.length() <= 0L) {
                return SqliteCookieProbe(supported = true, hasDb = false)
            }
            var extracted = ""
            SQLiteDatabase.openDatabase(localDb.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                var hasCookiesTable = false
                db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='cookies'", null).use { c ->
                    hasCookiesTable = c.moveToFirst()
                }
                if (hasCookiesTable) {
                    db.rawQuery(
                        "SELECT value, encrypted_value FROM cookies WHERE (host_key = '.roblox.com' OR host_key LIKE '%.roblox.com') AND name = '.ROBLOSECURITY' ORDER BY last_update_utc DESC LIMIT 1",
                        null,
                    ).use { c ->
                        if (c.moveToFirst()) {
                            val plain = c.getString(0)?.trim().orEmpty()
                            val enc = if (plain.isEmpty() && !c.isNull(1)) {
                                String(c.getBlob(1), Charsets.UTF_8).trim()
                            } else ""
                            val chosen = plain.ifEmpty { if (enc.startsWith("_|WARNING:")) enc else "" }
                            extracted = chosen.removePrefix(".ROBLOSECURITY=").trim()
                        }
                    }
                }
            }
            if (extracted.isEmpty()) {
                return SqliteCookieProbe(supported = true, hasDb = true, cookieValue = "", cookieStatus = "none")
            }
            val (status, detectedUser) = if (verifyRemote) validateCookieWithRoblox(extracted) else ("unverified" to "")
            return SqliteCookieProbe(
                supported = true,
                hasDb = true,
                cookieValue = extracted,
                cookieStatus = status,
                username = detectedUser,
            )
        } catch (_: Exception) {
            return SqliteCookieProbe(supported = true, hasDb = true, cookieValue = "", cookieStatus = "unverified")
        } finally {
            workDir.deleteRecursively()
        }
    }

    fun installCookie(context: Context, account: AccountRecord): InstallResult {
        var cookie = account.cookie.trim()
        if (cookie.startsWith(".ROBLOSECURITY=")) cookie = cookie.removePrefix(".ROBLOSECURITY=").trim()
        if (cookie.contains('\r') || cookie.contains('\n')) {
            throw AgentException("Cookie chứa ký tự xuống dòng không hợp lệ.")
        }

        val (cookieStatus, detectedUser) = validateCookieWithRoblox(cookie)
        if (cookieStatus == "invalid") {
            throw AgentException("Roblox xác nhận cookie đã hết hạn hoặc không hợp lệ (HTTP 401).")
        }
        val actualUser = detectedUser.ifEmpty { account.username }

        val pkg = account.packageName
        if (!ConfigLimits.isAllowedPackage(pkg)) throw AgentException("Package không hợp lệ.")
        RootShell.run(listOf("/system/bin/am", "force-stop", "--user", "0", pkg), check = false)

        val uidHint = resolvePkgUidGid(context, pkg, "/data/data/$pkg")
        val remotePath = ensureCookieDbPath(pkg, uidHint)
        val uidGid = resolvePkgUidGid(context, pkg, remotePath)
        val myUid = Process.myUid()
        val workDir = File(context.cacheDir, "ck_${pkg.replace('.', '_')}")
        if (workDir.exists()) workDir.deleteRecursively()
        workDir.mkdirs()
        val localDb = File(workDir, "Cookies")
        val localBackup = File(workDir, "Cookies.noka-backup")

        try {
            val remoteExists = RootShell.runRaw("[ -s ${RootShell.quote(remotePath)} ]", check = false, timeoutSec = 4).exitCode == 0
            if (remoteExists) {
                RootShell.runRaw(
                    "(/system/bin/cp -f ${RootShell.quote(remotePath)} ${RootShell.quote(localDb.absolutePath)} || cp -f ${RootShell.quote(remotePath)} ${RootShell.quote(localDb.absolutePath)}) && " +
                        "(cp -f ${RootShell.quote("$remotePath-wal")} ${RootShell.quote("${localDb.absolutePath}-wal")} 2>/dev/null || true) && " +
                        "(cp -f ${RootShell.quote("$remotePath-shm")} ${RootShell.quote("${localDb.absolutePath}-shm")} 2>/dev/null || true) && " +
                        "chown -R $myUid:$myUid ${RootShell.quote(workDir.absolutePath)} && chmod -R 600 ${RootShell.quote(workDir.absolutePath)} && chmod 700 ${RootShell.quote(workDir.absolutePath)}",
                )
                localDb.copyTo(localBackup, overwrite = true)
            }

            val db = SQLiteDatabase.openOrCreateDatabase(localDb.absolutePath, null)
            db.use {
                val colSpecs = mutableListOf<SqliteColumnSpec>()
                fun readColumnSpecs() {
                    colSpecs.clear()
                    it.rawQuery("PRAGMA table_info(cookies)", null).use { cursor ->
                        while (cursor.moveToNext()) {
                            colSpecs.add(
                                SqliteColumnSpec(
                                    name = cursor.getString(1).orEmpty(),
                                    type = cursor.getString(2).orEmpty(),
                                    notNull = cursor.getInt(3) != 0,
                                    hasDefault = !cursor.isNull(4),
                                ),
                            )
                        }
                    }
                }
                readColumnSpecs()
                if (colSpecs.isEmpty()) {
                    ensureFallbackChromiumSchema(it)
                    readColumnSpecs()
                }
                if (colSpecs.isEmpty()) throw AgentException("Không khởi tạo được bảng cookies trong SQLite.")

                val cols = colSpecs.map { s -> s.name }.toSet()
                val nowUs = System.currentTimeMillis() * 1000L + 11644473600000000L
                val values = ContentValues().apply {
                    fun putIf(col: String, action: () -> Unit) {
                        if (col in cols) action()
                    }
                    putIf("creation_utc") { put("creation_utc", nowUs) }
                    putIf("host_key") { put("host_key", ".roblox.com") }
                    putIf("top_frame_site_key") { put("top_frame_site_key", "") }
                    putIf("name") { put("name", ".ROBLOSECURITY") }
                    putIf("value") { put("value", cookie) }
                    putIf("encrypted_value") { put("encrypted_value", ByteArray(0)) }
                    putIf("path") { put("path", "/") }
                    putIf("expires_utc") { put("expires_utc", nowUs + 31536000000000L) }
                    putIf("is_secure") { put("is_secure", 1) }
                    putIf("is_httponly") { put("is_httponly", 1) }
                    putIf("last_access_utc") { put("last_access_utc", nowUs) }
                    putIf("has_expires") { put("has_expires", 1) }
                    putIf("is_persistent") { put("is_persistent", 1) }
                    putIf("priority") { put("priority", 1) }
                    putIf("samesite") { put("samesite", -1) }
                    putIf("source_scheme") { put("source_scheme", 2) }
                    putIf("source_port") { put("source_port", 443) }
                    putIf("is_same_party") { put("is_same_party", 0) }
                    putIf("last_update_utc") { put("last_update_utc", nowUs) }
                    putIf("has_cross_site_ancestor") { put("has_cross_site_ancestor", 0) }
                    putIf("source_type") { put("source_type", 0) }
                }
                ensureDefaultValuesForColumns(values, colSpecs)

                it.beginTransaction()
                try {
                    it.delete("cookies", "host_key LIKE ?", arrayOf("%.roblox.com%"))
                    it.insertOrThrow("cookies", null, values)
                    it.setTransactionSuccessful()
                } finally {
                    it.endTransaction()
                }
                it.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { c -> c.moveToFirst() }
                it.rawQuery("PRAGMA journal_mode=DELETE", null).use { c -> c.moveToFirst() }
                it.rawQuery("SELECT value FROM cookies WHERE host_key = '.roblox.com' AND name = '.ROBLOSECURITY'", null).use { c ->
                    if (!c.moveToFirst() || c.getString(0) != cookie) {
                        throw AgentException("Đọc lại cookie trong SQLite không khớp.")
                    }
                }
            }

            val remoteBackup = "$remotePath.noka-backup"
            val chownPart = if (uidGid.isNotEmpty()) {
                "chown ${RootShell.quote(uidGid)} ${RootShell.quote(remotePath)} && "
            } else {
                ""
            }
            val backupPart = if (localBackup.exists()) {
                "(cp -f ${RootShell.quote(localBackup.absolutePath)} ${RootShell.quote(remoteBackup)} 2>/dev/null && chmod 600 ${RootShell.quote(remoteBackup)} 2>/dev/null || true) && "
            } else {
                ""
            }
            RootShell.runRaw(
                backupPart +
                    "(/system/bin/cp -f ${RootShell.quote(localDb.absolutePath)} ${RootShell.quote(remotePath)} || cp -f ${RootShell.quote(localDb.absolutePath)} ${RootShell.quote(remotePath)}) && " +
                    "rm -f ${RootShell.quote("$remotePath-wal")} ${RootShell.quote("$remotePath-shm")} ${RootShell.quote("$remotePath-journal")} && " +
                    "(rm -f /data/data/$pkg/shared_prefs/RBX_LOGIN* 2>/dev/null || true) && " +
                    chownPart +
                    "chmod 660 ${RootShell.quote(remotePath)} && " +
                    "(/system/bin/restorecon ${RootShell.quote(remotePath)} 2>/dev/null || true)",
            )
            return InstallResult(cookieStatus, "Đã nạp cookie vào SQLite ($actualUser).")
        } finally {
            workDir.deleteRecursively()
        }
    }
}
