package com.rejoin.controller

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicLong

data class HealthTracker(
    var missing: Int = 0,
    var nextAllowedMs: Long = 0,
    val attempts: ArrayDeque<Long> = ArrayDeque(),
    var healthySinceMs: Long? = null,
    var lastCheckMs: Long? = null,
    var lastLaunchMs: Long? = null,
    var windowClosedSinceMs: Long? = null,
    var disconnectSinceMs: Long? = null,
    var teleportAtMs: Long? = null,
    val lastPeers: MutableSet<UdpPeer> = mutableSetOf(),
    var socketLostSinceMs: Long? = null,
    var highRamHits: Int = 0,
    var authPaused: Boolean = false,
    var leaveAttempts: Int = 0,
)

data class QueuedLaunch(
    val packageName: String,
    val forceStop: Boolean,
    val leaveTap: Pair<Int, Int>? = null,
    val earliestMs: Long = 0L,
    val skipIfInGame: Boolean = false,
)

data class DeferredLaunch(
    val pkg: String,
    val placeId: String,
    val jobId: String,
    val forceStop: Boolean,
    val reason: String,
    val epoch: Long,
    val fromQueue: Boolean,
    val leaveTap: Pair<Int, Int>? = null,
    val rawKey: String = "",
    val skipIfInGame: Boolean = false,
)

data class PendingQuarantine(
    val pkg: String,
)

data class TelemetryInputs(
    val tasks: Map<String, Int>,
    val rssMap: Map<String, Int>,
    val runningMap: Map<String, Boolean>,
    val inGameOnlineMap: Map<String, Boolean>,
    val memInfo: SystemMemInfo?,
    val deviceInfo: Pair<String, String>,
    val freeform: Boolean,
    val accessibilityEnabled: Boolean,
    val diag: JSONObject?,
    val cookieDbPresence: Map<String, Boolean> = emptyMap(),
    val accTexts: Map<String, List<String>>? = null,
)

class WatchdogEngine(
    private val storageDir: File,
    private val android: AndroidDevice,
    private val crypto: CryptoStore,
    private val cookieWriter: (AccountRecord) -> CookieInstaller.InstallResult = {
        throw AgentException("Chưa gắn bộ nạp cookie.")
    },
    private val appVersionInfo: () -> Pair<Long, String> = { 1L to "2.0.0" },
    private val selfUpdater: (() -> Pair<String, (() -> Unit)?>)? = null,
    private val loginFiller: ((AccountRecord) -> FillLoginResult)? = null,
    private val shouldYieldForCommand: () -> Boolean = { false },
    private val shareResolver: (String, List<String>) -> ResolvedShareTarget? = { code, cookies ->
        ShareLinkResolver.resolve(code, cookies)
    },
    private val spareChecker: (String) -> CookieInstaller.AccountCheckResult = { cookie ->
        CookieInstaller.checkAccountWithRoblox(cookie)
    },
) {
    companion object {
        private val FAST_ACK_ACTIONS = setOf(
            "set_watch",
            "set_rejoin_config",
            "profile",
            "minimize_all",
            "status",
        )
        private val LAUNCH_LOCK_ACTIONS = setOf(
            "open_all",
            "rejoin_all",
            "close_all",
            "open",
            "close",
            "rejoin",
            "fullscreen",
            "minimize",
            "retile",
            "grid",
            "restore_windowing",
            "login",
            "login_all",
            "fill_login",
            "fill_login_all",
            "replace_from_spares",
        )

        fun needsLaunchLock(action: String): Boolean = action in LAUNCH_LOCK_ACTIONS
    }

    private val launchEpoch = AtomicLong(0L)
    private val stateFile = File(storageDir, "state.json")
    private val accountsFile = File(storageDir, "accounts.json")
    private val journalFile = File(storageDir, "journal.json")

    val profiles = linkedMapOf<String, CloneProfile>()
    val excludedPackages = linkedSetOf<String>()
    val accounts = linkedMapOf<String, AccountRecord>()
    val slotAccounts = linkedMapOf<Int, AccountRecord>()
    val lockedAccounts = linkedMapOf<String, LockedAccountRecord>()
    val spareAccounts = linkedMapOf<String, SpareAccountRecord>()
    val journal = linkedMapOf<String, JSONObject>()
    val health = linkedMapOf<String, HealthTracker>()
    val launchQueue = ArrayDeque<QueuedLaunch>()

    var watch: Boolean = false
    var autoReplaceLocked: Boolean = true
    var rejoinConfig: RejoinConfig = RejoinConfig()
    var grid: GridSettings? = null
    var windowBackup: Map<String, String>? = null
    var optFpsCap: Int = 0
    var optLowGraphics: Boolean = false
    var optUpdatedAt: Long? = null
    @Volatile
    var streamConnected: Boolean = false

    private var lastAnyLaunchMs: Long? = null
    private var lastAnyLaunchPkg: String? = null
    private var lastUiReadMs: Long? = null
    private var postAckHook: (() -> Unit)? = null

    private data class ResolvedTarget(val rawKey: String, val placeId: String, val jobId: String)
    private data class CachedShareResolution(val resolved: ResolvedShareTarget, val fetchedAtMs: Long)
    private val shareCache = linkedMapOf<String, CachedShareResolution>()

    init {
        loadState()
        loadAccounts()
        loadJournal()
    }

    private fun loadState() {
        if (!stateFile.exists()) return
        try {
            val obj = JSONObject(stateFile.readText())
            watch = obj.optBoolean("watch", false)
            autoReplaceLocked = obj.optBoolean("autoReplaceLocked", true)
            rejoinConfig = RejoinConfig.fromJsonLenient(obj.optJSONObject("rejoinConfig"), watch)
            grid = GridSettings.fromJson(obj.optJSONObject("grid"))
            obj.optJSONObject("optimization")?.let { opt ->
                optFpsCap = opt.optInt("fpsCap", 0).coerceIn(0, 120)
                optLowGraphics = opt.optBoolean("lowGraphics", false)
                if (opt.has("updatedAt")) optUpdatedAt = opt.optLong("updatedAt", 0L).takeIf { it > 0L }
            }
            obj.optString("excluded", "").split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach {
                excludedPackages.add(it)
            }
            obj.optJSONObject("windowBackup")?.let { wb ->
                windowBackup = wb.keys().asSequence().associateWith { wb.getString(it) }
            }
            obj.optJSONObject("profiles")?.let { profObj ->
                for (pkg in profObj.keys()) {
                    profiles[pkg] = CloneProfile.fromJson(profObj.getJSONObject(pkg))
                }
            }
        } catch (_: Exception) {
        }
    }

    fun saveState() {
        storageDir.mkdirs()
        val obj = JSONObject().apply {
            put("watch", watch)
            put("autoReplaceLocked", autoReplaceLocked)
            put("rejoinConfig", rejoinConfig.toJson())
            grid?.let { put("grid", it.toJson()) }
            if (optFpsCap > 0 || optLowGraphics || optUpdatedAt != null) {
                put("optimization", JSONObject().apply {
                    put("fpsCap", optFpsCap)
                    put("lowGraphics", optLowGraphics)
                    optUpdatedAt?.let { put("updatedAt", it) }
                })
            }
            if (excludedPackages.isNotEmpty()) {
                put("excluded", excludedPackages.joinToString(","))
            }
            windowBackup?.let { wb ->
                put("windowBackup", JSONObject().apply { wb.forEach { (k, v) -> put(k, v) } })
            }
            put("profiles", JSONObject().apply {
                profiles.forEach { (pkg, p) -> put(pkg, p.toStateJson()) }
            })
        }
        atomicWrite(stateFile, obj.toString())
    }

    private fun loadAccounts() {
        if (!accountsFile.exists()) return
        try {
            val obj = JSONObject(accountsFile.readText())
            obj.optJSONObject("_locked")?.let { lockedObj ->
                for (id in lockedObj.keys()) {
                    val r = lockedObj.optJSONObject(id) ?: continue
                    val rec = LockedAccountRecord.fromJson(r)
                    lockedAccounts[rec.id] = rec
                }
            }
            for (pkg in obj.keys()) {
                if (pkg == "_slots" || pkg == "_locked" || pkg == "_spares") continue
                val r = obj.getJSONObject(pkg)
                val acc = AccountRecord(
                    packageName = r.getString("package"),
                    username = r.getString("username"),
                    password = r.optString("password", ""),
                    cookie = r.optString("cookie", ""),
                )
                if (findLockedMatch(acc.username, acc.cookie) == null) {
                    accounts[pkg] = acc
                }
            }
            obj.optJSONArray("_spares")?.let { sparesArr ->
                for (i in 0 until sparesArr.length()) {
                    val r = sparesArr.optJSONObject(i) ?: continue
                    val rec = SpareAccountRecord.fromJson(r)
                    if (findLockedMatch(rec.username, rec.cookie) == null) {
                        spareAccounts[rec.id] = rec
                    }
                }
            }
            obj.optJSONObject("_slots")?.let { slotsObj ->
                for (slotKey in slotsObj.keys()) {
                    val slotNum = slotKey.toIntOrNull() ?: continue
                    val r = slotsObj.optJSONObject(slotKey) ?: continue
                    val acc = AccountRecord(
                        packageName = r.optString("package", ""),
                        username = r.optString("username", ""),
                        password = r.optString("password", ""),
                        cookie = r.optString("cookie", ""),
                    )
                    if (findLockedMatch(acc.username, acc.cookie) == null) {
                        slotAccounts[slotNum] = acc
                    }
                }
            }
            for ((pkg, p) in profiles) {
                val acc = accounts[pkg] ?: continue
                if (!slotAccounts.containsKey(p.slot) && (acc.cookie.isNotEmpty() || acc.password.isNotEmpty())) {
                    slotAccounts[p.slot] = acc
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun saveAccounts() {
        storageDir.mkdirs()
        val obj = JSONObject()
        accounts.forEach { (pkg, a) ->
            obj.put(pkg, JSONObject().apply {
                put("package", a.packageName)
                put("username", a.username)
                put("password", a.password)
                put("cookie", a.cookie)
            })
        }
        if (slotAccounts.isNotEmpty()) {
            val slotsObj = JSONObject()
            slotAccounts.forEach { (slot, a) ->
                slotsObj.put(slot.toString(), JSONObject().apply {
                    put("package", a.packageName)
                    put("username", a.username)
                    put("password", a.password)
                    put("cookie", a.cookie)
                })
            }
            obj.put("_slots", slotsObj)
        }
        if (lockedAccounts.isNotEmpty()) {
            val lockedObj = JSONObject()
            lockedAccounts.forEach { (id, rec) ->
                lockedObj.put(id, rec.toJson(includeHash = true))
            }
            obj.put("_locked", lockedObj)
        }
        if (spareAccounts.isNotEmpty()) {
            val sparesArr = JSONArray()
            spareAccounts.values.forEach { rec ->
                sparesArr.put(rec.toJson(includeSecrets = true))
            }
            obj.put("_spares", sparesArr)
        }
        atomicWrite(accountsFile, obj.toString())
    }

    private fun normalizeCookie(raw: String): String =
        raw.trim().removePrefix(".ROBLOSECURITY=").trim()

    private fun cookieHashFor(raw: String): String {
        val clean = normalizeCookie(raw)
        return if (clean.isEmpty()) "" else ConfigLimits.sha256Prefix16(clean)
    }

    private fun findLockedMatch(username: String, rawCookie: String): LockedAccountRecord? {
        if (lockedAccounts.isEmpty()) return null
        val cleanUser = username.trim()
        val cHash = cookieHashFor(rawCookie)
        if (cleanUser.isEmpty() && cHash.isEmpty()) return null
        return lockedAccounts.values.firstOrNull { rec ->
            (cleanUser.isNotEmpty() && rec.username.equals(cleanUser, ignoreCase = true)) ||
                (cHash.isNotEmpty() && rec.cookieHash == cHash)
        }
    }

    private fun recordMatchesLock(rec: AccountRecord, targetUser: String, targetHash: String): Boolean {
        val u = rec.username.trim()
        val h = cookieHashFor(rec.cookie)
        return (targetUser.isNotEmpty() && u.equals(targetUser, ignoreCase = true)) ||
            (targetHash.isNotEmpty() && h == targetHash)
    }

    private fun removeMatchingSparesLocked(username: String, rawCookie: String) {
        if (spareAccounts.isEmpty()) return
        val cleanUser = username.trim()
        val cleanCookie = normalizeCookie(rawCookie)
        val cHash = cookieHashFor(cleanCookie)
        val toRemove = spareAccounts.entries
            .filter { (_, sp) ->
                (cleanUser.isNotEmpty() && sp.username.equals(cleanUser, ignoreCase = true)) ||
                    (cHash.isNotEmpty() && cookieHashFor(sp.cookie) == cHash)
            }
            .map { it.key }
        for (k in toRemove) spareAccounts.remove(k)
    }

    private fun addLockedRecordLocked(
        username: String,
        rawCookie: String,
        lastPackage: String,
        lastLabel: String,
        reason: String,
    ): LockedAccountRecord {
        val finalUser = username.trim()
        val cHash = cookieHashFor(rawCookie)
        val existing = findLockedMatch(finalUser, rawCookie)
        val finalId = existing?.id ?: LockedAccountRecord.computeId(finalUser, cHash, lastPackage)
        val mergedUser = finalUser.ifEmpty { existing?.username.orEmpty() }
        val mergedHash = cHash.ifEmpty { existing?.cookieHash.orEmpty() }
        val cleanReason = reason.trim().ifEmpty { existing?.reason.orEmpty().ifEmpty { "Tài khoản bị khóa / đình chỉ trên Roblox." } }
        val lockedRec = LockedAccountRecord(
            id = finalId,
            username = mergedUser,
            cookieHash = mergedHash,
            lastPackage = lastPackage,
            lastLabel = lastLabel,
            reason = cleanReason,
            detectedAt = System.currentTimeMillis(),
        )
        lockedAccounts[finalId] = lockedRec
        removeMatchingSparesLocked(mergedUser, rawCookie)
        return lockedRec
    }

    private fun quarantineLockedStateOnlyLocked(
        p: CloneProfile,
        acc: AccountRecord?,
        detectedUsername: String,
        reason: String,
    ): LockedAccountRecord {
        val finalUser = detectedUsername.trim()
            .ifEmpty { acc?.username.orEmpty().trim() }
            .ifEmpty { p.username.trim() }
        val rawCookie = acc?.cookie.orEmpty()
            .ifEmpty { accounts[p.packageName]?.cookie.orEmpty() }
            .ifEmpty { slotAccounts[p.slot]?.cookie.orEmpty() }
        val lockedRec = addLockedRecordLocked(
            username = finalUser,
            rawCookie = rawCookie,
            lastPackage = p.packageName,
            lastLabel = p.label,
            reason = reason,
        )
        val mergedUser = lockedRec.username
        val mergedHash = lockedRec.cookieHash

        accounts.remove(p.packageName)
        val staleAccountKeys = accounts.entries
            .filter { (_, a) -> recordMatchesLock(a, mergedUser, mergedHash) }
            .map { it.key }
        for (k in staleAccountKeys) accounts.remove(k)

        val staleSlotKeys = slotAccounts.entries
            .filter { (slot, a) ->
                (slot == p.slot && a.packageName == p.packageName) || recordMatchesLock(a, mergedUser, mergedHash)
            }
            .map { it.key }
        for (k in staleSlotKeys) slotAccounts.remove(k)

        launchQueue.removeAll { it.packageName == p.packageName }
        health.remove(p.packageName)

        p.enabled = false
        p.autoReopen = false
        p.username = ""
        p.cookieStatus = null
        p.sqliteStatus = "none"
        p.loginStatus = "logged_out"
        p.healthState = "stopped"
        p.retryCount = 0
        val who = mergedUser.ifEmpty { p.label }
        val msg = "Tài khoản $who bị khóa (${lockedRec.reason}) — đã tự đăng xuất & chuyển sang danh sách Tài khoản bị khóa."
        p.loginMessage = msg
        p.healthMessage = msg
        p.error = msg
        saveAccounts()
        saveState()
        return lockedRec
    }

    private fun nextSpareCandidateLocked(): SpareAccountRecord? {
        if (spareAccounts.isEmpty()) return null
        val activeUsers = accounts.values.mapNotNull { it.username.trim().lowercase().takeIf { u -> u.isNotEmpty() } }.toSet()
        val activeHashes = accounts.values.mapNotNull { cookieHashFor(it.cookie).takeIf { h -> h.isNotEmpty() } }.toSet()
        val eligible = spareAccounts.values.filter { sp ->
            if (findLockedMatch(sp.username, sp.cookie) != null) return@filter false
            val uLower = sp.username.trim().lowercase()
            val ckHash = cookieHashFor(sp.cookie)
            if (uLower.isNotEmpty() && uLower in activeUsers) return@filter false
            if (ckHash.isNotEmpty() && ckHash in activeHashes) return@filter false
            if (sp.status == "invalid") return@filter false
            sp.cookie.isNotEmpty() || (sp.username.isNotEmpty() && sp.password.isNotEmpty())
        }
        return eligible.firstOrNull { it.cookie.isNotEmpty() && it.status == "valid" }
            ?: eligible.firstOrNull { it.cookie.isNotEmpty() && it.status != "invalid" }
            ?: eligible.firstOrNull { it.cookie.isEmpty() && it.password.isNotEmpty() }
    }

    private inline fun <T> withOptionalLock(lock: Any?, block: () -> T): T =
        if (lock != null) synchronized(lock, block) else block()

    private fun checkAllSpares(nowMs: Long = System.currentTimeMillis()): String {
        val snapshot = spareAccounts.values.toList()
        if (snapshot.isEmpty()) {
            return "Kho dự phòng hiện đang trống (0 tài khoản)."
        }
        var validCount = 0
        var invalidCount = 0
        var lockedCount = 0
        var passOnlyCount = 0
        var unverifiedCount = 0
        for (sp in snapshot) {
            if (findLockedMatch(sp.username, sp.cookie) != null) {
                spareAccounts.remove(sp.id)
                lockedCount++
                continue
            }
            if (sp.cookie.isNotEmpty()) {
                val res = spareChecker(sp.cookie)
                when (res.status) {
                    "locked" -> {
                        spareAccounts.remove(sp.id)
                        addLockedRecordLocked(
                            username = res.username.ifEmpty { sp.username },
                            rawCookie = sp.cookie,
                            lastPackage = "spare_db",
                            lastLabel = "Kho Dự Phòng",
                            reason = res.reason.ifEmpty { "Tài khoản bị khóa / đình chỉ trên Roblox." },
                        )
                        lockedCount++
                    }
                    "invalid" -> {
                        spareAccounts[sp.id] = sp.copy(
                            status = "invalid",
                            statusMessage = res.reason.ifEmpty { "Cookie hết hạn (HTTP 401)" },
                            checkedAt = nowMs,
                        )
                        invalidCount++
                    }
                    "valid" -> {
                        val resolvedUser = res.username.ifEmpty { sp.username }
                        spareAccounts[sp.id] = sp.copy(
                            username = resolvedUser,
                            status = "valid",
                            statusMessage = "Còn sống & sẵn sàng",
                            checkedAt = nowMs,
                        )
                        validCount++
                    }
                    else -> {
                        spareAccounts[sp.id] = sp.copy(
                            status = "unverified",
                            statusMessage = "Không xác minh được qua mạng Roblox",
                            checkedAt = nowMs,
                        )
                        unverifiedCount++
                    }
                }
            } else if (sp.username.isNotEmpty() && sp.password.isNotEmpty()) {
                spareAccounts[sp.id] = sp.copy(
                    status = "unverified",
                    statusMessage = "Chỉ có TK/MK (chưa có cookie)",
                    checkedAt = nowMs,
                )
                passOnlyCount++
            }
        }
        saveAccounts()
        saveState()
        val usableCount = spareAccounts.values.count { it.status != "invalid" }
        val parts = mutableListOf<String>()
        if (validCount > 0) parts.add("$validCount cookie sống")
        if (passOnlyCount > 0) parts.add("$passOnlyCount chỉ có TK/MK")
        if (unverifiedCount > 0) parts.add("$unverifiedCount chưa xác minh")
        if (invalidCount > 0) parts.add("$invalidCount hết hạn")
        if (lockedCount > 0) parts.add("đã loại $lockedCount bị khóa")
        val detail = if (parts.isEmpty()) "0" else parts.joinToString(", ")
        return "Kho dự phòng còn $usableCount/${spareAccounts.size} acc dùng được ($detail)."
    }

    private fun profileNeedsSpareLocked(p: CloneProfile): Boolean {
        if (effectiveAccountFor(p) == null) return true
        if (p.cookieStatus == "invalid" || p.loginStatus == "locked") {
            val aliveInGame = try {
                android.running(p.packageName) && (android.udpPeers(p.packageName)?.isNotEmpty() == true)
            } catch (_: Exception) {
                false
            }
            return !aliveInGame
        }
        return false
    }

    private fun assignSpareAccountToProfile(
        pkg: String,
        nowMs: Long,
        stateLock: Any? = null,
        useQueue: Boolean = false,
        notePrefix: String = "",
    ): String? {
        while (true) {
            val sp = withOptionalLock(stateLock) {
                val cand = nextSpareCandidateLocked() ?: return@withOptionalLock null
                spareAccounts.remove(cand.id)
                cand
            } ?: return null

            if (sp.cookie.isNotEmpty()) {
                val chk = try {
                    spareChecker(sp.cookie)
                } catch (_: Exception) {
                    CookieInstaller.AccountCheckResult("unverified", sp.username)
                }
                if (chk.status == "locked") {
                    withOptionalLock(stateLock) {
                        addLockedRecordLocked(
                            username = chk.username.ifEmpty { sp.username },
                            rawCookie = sp.cookie,
                            lastPackage = "spare_db",
                            lastLabel = "Kho Dự Phòng",
                            reason = chk.reason.ifEmpty { "Tài khoản bị khóa / đình chỉ trên Roblox." },
                        )
                        saveAccounts()
                    }
                    continue
                }
                if (chk.status == "invalid") {
                    withOptionalLock(stateLock) {
                        spareAccounts[sp.id] = sp.copy(
                            status = "invalid",
                            statusMessage = chk.reason.ifEmpty { "Cookie hết hạn (HTTP 401)" },
                            checkedAt = nowMs,
                        )
                        saveAccounts()
                    }
                    continue
                }
                val finalAcc = AccountRecord(
                    packageName = pkg,
                    username = chk.username.ifEmpty { sp.username },
                    password = sp.password,
                    cookie = sp.cookie,
                )
                val writeRes = try {
                    cookieWriter(finalAcc)
                } catch (e: CookieInstaller.LockedAccountException) {
                    withOptionalLock(stateLock) {
                        addLockedRecordLocked(
                            username = e.username.ifEmpty { finalAcc.username },
                            rawCookie = finalAcc.cookie,
                            lastPackage = "spare_db",
                            lastLabel = "Kho Dự Phòng",
                            reason = e.reason,
                        )
                        saveAccounts()
                    }
                    continue
                } catch (e: Exception) {
                    // Put unused spare back on transient SQLite write error so it isn't lost.
                    withOptionalLock(stateLock) {
                        spareAccounts[sp.id] = sp
                        saveAccounts()
                    }
                    throw e
                }
                val who = finalAcc.username.ifEmpty { "(cookie)" }
                val target: ResolvedTarget? = withOptionalLock(stateLock) {
                    val p = profiles[pkg] ?: return@withOptionalLock null
                    rememberAccountLocked(p, finalAcc)
                    p.enabled = true
                    p.autoReopen = true
                    p.cookieStatus = writeRes.cookieStatus
                    p.sqliteStatus = "written"
                    p.loginStatus = if (writeRes.cookieStatus == "valid") "logged_in" else "unverified_ingame"
                    p.loginMessage = "${notePrefix}Đã lấy acc dự phòng $who từ Database & nạp SQLite."
                    p.error = null
                    health.remove(pkg)
                    saveAccounts()
                    if (useQueue) {
                        enqueueLaunch(pkg, forceStop = true)
                        saveState()
                        null
                    } else {
                        val cfg = effectiveConfig()
                        val resolved = resolveEffectiveTarget(p, cfg, nowMs)
                        p.healthState = "booting"
                        p.healthMessage = "Đang khởi chạy acc mới ($who)."
                        p.lastTargetKey = resolved.rawKey
                        saveState()
                        resolved
                    }
                }
                if (target != null) {
                    launchPackage(pkg, target.placeId, target.jobId, forceStop = true)
                    val doneNow = System.currentTimeMillis()
                    withOptionalLock(stateLock) {
                        health[pkg] = HealthTracker(lastCheckMs = doneNow, lastLaunchMs = doneNow)
                        lastAnyLaunchMs = doneNow
                        lastAnyLaunchPkg = pkg
                        profiles[pkg]?.lastRejoinAt = doneNow
                        if (target.placeId.isNotEmpty() || target.jobId.isNotEmpty()) {
                            enqueueLaunch(pkg, forceStop = false, earliestMs = doneNow + 14_000L, skipIfInGame = true)
                        }
                        saveState()
                    }
                }
                return "${profiles[pkg]?.label ?: pkg}: ${notePrefix}đã thay bằng acc $who"
            }

            if (sp.username.isNotEmpty() && sp.password.isNotEmpty()) {
                val finalAcc = AccountRecord(
                    packageName = pkg,
                    username = sp.username,
                    password = sp.password,
                    cookie = "",
                )
                try {
                    android.clearPackageCookies(pkg)
                } catch (_: Exception) {
                }
                val cfgTarget = withOptionalLock(stateLock) {
                    val p = profiles[pkg] ?: return@withOptionalLock null
                    rememberAccountLocked(p, finalAcc)
                    p.enabled = true
                    p.autoReopen = true
                    p.cookieStatus = null
                    p.sqliteStatus = "none"
                    p.loginStatus = "logged_out"
                    p.error = null
                    health.remove(pkg)
                    saveAccounts()
                    if (useQueue) {
                        p.loginMessage = "${notePrefix}Đã gán TK/MK dự phòng ${finalAcc.username}; chờ điền ĐN."
                        enqueueLaunch(pkg, forceStop = true)
                        saveState()
                        null
                    } else {
                        val cfg = effectiveConfig()
                        val resolved = resolveEffectiveTarget(p, cfg, nowMs)
                        p.healthState = "booting"
                        p.healthMessage = "Đang mở clone để điền TK/MK dự phòng (${finalAcc.username})."
                        p.lastTargetKey = resolved.rawKey
                        saveState()
                        resolved
                    }
                }
                if (cfgTarget != null) {
                    // Launch clean login/home screen first (no game deep link while logged out).
                    launchPackage(pkg, "", "", forceStop = true)
                    val launchedAt = System.currentTimeMillis()
                    withOptionalLock(stateLock) {
                        health[pkg] = HealthTracker(lastCheckMs = launchedAt, lastLaunchMs = launchedAt)
                        lastAnyLaunchMs = launchedAt
                        lastAnyLaunchPkg = pkg
                        profiles[pkg]?.lastRejoinAt = launchedAt
                        saveState()
                    }
                    Thread.sleep(3500)
                    val res = loginFiller?.invoke(finalAcc) ?: LoginAutomator.fillCredentials(android, finalAcc)
                    if (res.status == "locked") {
                        withOptionalLock(stateLock) {
                            profiles[pkg]?.let { quarantineLockedStateOnlyLocked(it, finalAcc, finalAcc.username, res.message) }
                        }
                        executeQuarantineDeviceLogout(pkg)
                        continue
                    }
                    withOptionalLock(stateLock) {
                        profiles[pkg]?.let { p ->
                            when (res.status) {
                                "auth_required" -> {
                                    p.loginStatus = "manual_verification_required"
                                    p.healthState = "auth_required"
                                    p.healthMessage = res.message
                                    p.loginMessage = "${notePrefix}${res.message}"
                                }
                                "logged_in" -> {
                                    p.loginStatus = "logged_in"
                                    p.loginMessage = "${notePrefix}${res.message}"
                                    if (cfgTarget.placeId.isNotEmpty() || cfgTarget.jobId.isNotEmpty()) {
                                        enqueueLaunch(pkg, forceStop = false, earliestMs = System.currentTimeMillis() + 10_000L, skipIfInGame = true)
                                    }
                                }
                                "submitted" -> {
                                    p.loginStatus = "unverified_ingame"
                                    p.loginMessage = "${notePrefix}${res.message}"
                                    if (cfgTarget.placeId.isNotEmpty() || cfgTarget.jobId.isNotEmpty()) {
                                        enqueueLaunch(pkg, forceStop = false, earliestMs = System.currentTimeMillis() + 12_000L, skipIfInGame = true)
                                    }
                                }
                                else -> {
                                    p.loginMessage = "${notePrefix}Đã gán TK ${finalAcc.username}: ${res.message}"
                                }
                            }
                            saveState()
                        }
                    }
                }
                return "${profiles[pkg]?.label ?: pkg}: ${notePrefix}đã thay bằng TK ${finalAcc.username}"
            }
        }
    }

    private fun executeQuarantineDeviceLogout(pkg: String) {
        try {
            android.close(pkg)
        } catch (_: Exception) {
        }
        try {
            android.clearPackageCookies(pkg)
        } catch (_: Exception) {
        }
    }

    private fun quarantineLockedProfile(
        p: CloneProfile,
        acc: AccountRecord?,
        detectedUsername: String,
        reason: String,
    ): LockedAccountRecord {
        val rec = quarantineLockedStateOnlyLocked(p, acc, detectedUsername, reason)
        executeQuarantineDeviceLogout(p.packageName)
        return rec
    }

    private fun rememberAccountLocked(p: CloneProfile, rec: AccountRecord) {
        if (findLockedMatch(rec.username, rec.cookie) != null) return
        accounts[p.packageName] = rec
        if (rec.cookie.isNotEmpty() || rec.password.isNotEmpty() || rec.username.isNotEmpty()) {
            slotAccounts[p.slot] = rec
        }
        if (rec.username.isNotEmpty()) {
            p.username = rec.username
        }
    }

    private fun effectiveAccountFor(p: CloneProfile): AccountRecord? {
        val direct = accounts[p.packageName]
        if (direct != null) {
            if (findLockedMatch(direct.username, direct.cookie) != null) {
                accounts.remove(p.packageName)
                return null
            }
            if (direct.cookie.isNotEmpty()) return direct
        }
        val slotAcc = slotAccounts[p.slot]
        if (slotAcc != null && (slotAcc.cookie.isNotEmpty() || slotAcc.password.isNotEmpty())) {
            if (findLockedMatch(slotAcc.username, slotAcc.cookie) != null) {
                slotAccounts.remove(p.slot)
                return null
            }
            return AccountRecord(
                packageName = p.packageName,
                username = direct?.username?.ifEmpty { slotAcc.username } ?: slotAcc.username,
                password = direct?.password?.ifEmpty { slotAcc.password } ?: slotAcc.password,
                cookie = direct?.cookie?.ifEmpty { slotAcc.cookie } ?: slotAcc.cookie,
            )
        }
        return direct
    }

    private fun syncProfileFromCookieDb(
        p: CloneProfile,
        verifyRemote: Boolean,
        extractIntoVault: Boolean,
    ): String? {
        val probe = try {
            android.probeCookieDb(p.packageName, verifyRemote = verifyRemote)
        } catch (_: Exception) {
            return null
        }
        if (!probe.supported) return null
        if (!probe.hasDb || probe.cookieValue.isEmpty()) {
            p.sqliteStatus = "none"
            p.loginStatus = "logged_out"
            if (p.error == null) {
                p.loginMessage = "Chưa đăng nhập trong kho SQLite của bản clone này."
            }
            return "logged_out"
        }
        val existingLock = findLockedMatch(probe.username.ifEmpty { p.username }, probe.cookieValue)
        if (existingLock != null) {
            val prev = accounts[p.packageName]
            quarantineLockedProfile(
                p = p,
                acc = AccountRecord(
                    packageName = p.packageName,
                    username = probe.username.ifEmpty { prev?.username.orEmpty() }.ifEmpty { p.username },
                    password = prev?.password.orEmpty(),
                    cookie = probe.cookieValue,
                ),
                detectedUsername = probe.username,
                reason = existingLock.reason,
            )
            return "locked"
        }
        if (probe.cookieStatus == "locked") {
            val prev = accounts[p.packageName]
            quarantineLockedProfile(
                p = p,
                acc = AccountRecord(
                    packageName = p.packageName,
                    username = probe.username.ifEmpty { prev?.username.orEmpty() }.ifEmpty { p.username },
                    password = prev?.password.orEmpty(),
                    cookie = probe.cookieValue,
                ),
                detectedUsername = probe.username,
                reason = probe.lockReason.ifEmpty { "Tài khoản bị khóa / đình chỉ trên Roblox." },
            )
            return "locked"
        }
        if (probe.cookieStatus == "invalid") {
            p.sqliteStatus = "written"
            p.cookieStatus = "invalid"
            p.loginStatus = "logged_out"
            p.loginMessage = "Cookie trong SQLite đã hết hạn (401) — cần đăng nhập lại."
            return "invalid"
        }
        p.sqliteStatus = "written"
        if (probe.cookieStatus == "valid") {
            p.cookieStatus = "valid"
            if (probe.username.isNotEmpty()) p.username = probe.username
        } else if (p.cookieStatus == null || p.cookieStatus == "invalid") {
            p.cookieStatus = "unverified"
        }
        p.loginStatus = "logged_in"
        if (extractIntoVault || accounts[p.packageName]?.cookie.isNullOrEmpty()) {
            val prev = accounts[p.packageName]
            val merged = AccountRecord(
                packageName = p.packageName,
                username = probe.username.ifEmpty { prev?.username.orEmpty() }.ifEmpty { p.username },
                password = prev?.password.orEmpty(),
                cookie = probe.cookieValue,
            )
            rememberAccountLocked(p, merged)
        }
        p.loginMessage = if (probe.cookieStatus == "valid") {
            "Đã đăng nhập (${p.username.ifEmpty { p.label }}) · Đã sao lưu cookie từ SQLite."
        } else {
            "Đã có cookie trong SQLite của Noka (đã sao lưu)."
        }
        return if (probe.cookieStatus == "valid") "valid" else "logged_in"
    }

    private fun loadJournal() {
        if (!journalFile.exists()) return
        try {
            val obj = JSONObject(journalFile.readText())
            for (id in obj.keys()) {
                journal[id] = obj.getJSONObject(id)
            }
        } catch (_: Exception) {
        }
    }

    fun saveJournal() {
        if (journal.size > 1000) {
            val keep = journal.entries.sortedBy { it.value.optLong("createdAt", 0) }.takeLast(800).map { it.key }.toSet()
            journal.keys.retainAll(keep)
        }
        storageDir.mkdirs()
        val obj = JSONObject()
        journal.forEach { (k, v) -> obj.put(k, v) }
        atomicWrite(journalFile, obj.toString())
    }

    private fun atomicWrite(file: File, content: String) {
        val tmp = File(file.parentFile, "${file.name}.tmp.${System.nanoTime()}")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun effectiveConfig(): RejoinConfig = rejoinConfig.copy(enabled = watch)

    private fun rawTarget(p: CloneProfile, cfg: RejoinConfig): ResolvedTarget {
        val hasCustomTarget = p.placeId.isNotEmpty() || p.jobId.isNotEmpty()
        val placeId = (if (hasCustomTarget) p.placeId else cfg.placeId).trim()
        val jobId = (if (hasCustomTarget) p.jobId else cfg.jobId).trim()
        return ResolvedTarget(rawKey = "$placeId|$jobId", placeId = placeId, jobId = jobId)
    }

    private fun orderedCookiesForShare(pkg: String): List<String> {
        val list = linkedSetOf<String>()
        accounts[pkg]?.cookie?.trim()?.takeIf { it.isNotEmpty() }?.let { list.add(it) }
        for (acc in accounts.values) {
            acc.cookie.trim().takeIf { it.isNotEmpty() }?.let { list.add(it) }
        }
        return list.toList()
    }

    private fun resolveShareTarget(
        rawPlaceId: String,
        rawJobId: String,
        cookies: List<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): ResolvedTarget {
        val rawKey = "$rawPlaceId|$rawJobId"
        if (!rawJobId.startsWith("share-")) {
            return ResolvedTarget(rawKey, rawPlaceId, rawJobId)
        }
        val code = rawJobId.removePrefix("share-").trim()
        if (code.isEmpty()) return ResolvedTarget(rawKey, rawPlaceId, rawJobId)

        val cached = synchronized(shareCache) {
            val entry = shareCache[code]
            if (entry != null && nowMs - entry.fetchedAtMs < 300_000L) entry.resolved else null
        }
        val resolved = cached ?: if (cookies.isNotEmpty()) {
            shareResolver(code, cookies)?.also { res ->
                synchronized(shareCache) {
                    shareCache[code] = CachedShareResolution(res, nowMs)
                }
            }
        } else null

        return if (resolved != null) {
            ResolvedTarget(
                rawKey = rawKey,
                placeId = resolved.placeId.ifEmpty { rawPlaceId },
                jobId = resolved.jobId.ifEmpty { rawJobId },
            )
        } else {
            ResolvedTarget(rawKey, rawPlaceId, rawJobId)
        }
    }

    private fun resolveEffectiveTarget(p: CloneProfile, cfg: RejoinConfig, nowMs: Long = System.currentTimeMillis()): ResolvedTarget {
        val raw = rawTarget(p, cfg)
        return resolveShareTarget(raw.placeId, raw.jobId, orderedCookiesForShare(p.packageName), nowMs)
    }

    private fun isPrivateServerTarget(raw: ResolvedTarget): Boolean {
        val j = raw.jobId
        return j.startsWith("share-") || j.startsWith("link-") || Regex("""^\d{10,64}$""").matches(j)
    }

    private fun shouldSwitchOnlineCloneForTarget(p: CloneProfile, raw: ResolvedTarget): Boolean {
        if (raw.rawKey == "|") return false
        if (p.lastTargetKey.isNotEmpty()) return p.lastTargetKey != raw.rawKey
        return isPrivateServerTarget(raw)
    }

    private fun ensureAutoGridOnWatchdogEnable(): String? {
        val active = profiles.values.filter { it.enabled }.sortedBy { it.slot }
        if (active.isEmpty()) return null
        val targetPkgs = active.map { it.packageName }
        if (!android.nativeFloatingSupported(targetPkgs) && !android.freeformSupported()) {
            return null
        }
        val (w, h) = try {
            android.displaySize()
        } catch (_: Exception) {
            return null
        }
        val (sr, sc) = AndroidInspector.suggestGridShape(active.size, w, h)
        val (barTop, barBottom) = try {
            android.systemBarInsets()
        } catch (_: Exception) {
            24 to 44
        }
        val cur = grid
        val gs = if (cur != null && cur.rows * cur.cols >= active.size) {
            cur
        } else {
            GridSettings(rows = sr, cols = sc, gap = 4, top = barTop, bottom = barBottom)
        }
        val capacity = gs.rows * gs.cols
        val uniqueSlots = active.map { it.slot }.distinct().size
        if (active.any { it.slot < 1 || it.slot > capacity } || uniqueSlots != active.size) {
            active.forEachIndexed { idx, p -> p.slot = idx + 1 }
        }
        grid = gs
        return try {
            val (keptOnline, _) = layout(gs, launch = false)
            if (keptOnline > 0) {
                "tự động xếp lưới ${gs.rows}×${gs.cols} ($keptOnline tab đang chạy)"
            } else {
                "đặt sẵn lưới ${gs.rows}×${gs.cols}"
            }
        } catch (_: Exception) {
            "đặt sẵn lưới ${gs.rows}×${gs.cols}"
        }
    }

    fun sanitizeBrokenTasks(): Int {
        val fixed = android.sanitizeNegativeBounds(profiles.keys)
        var cleared = false
        for (p in profiles.values) {
            if (p.error?.contains("vị trí lưới") == true || p.error?.contains("Chưa tìm thấy cửa sổ") == true) {
                p.error = null
                p.healthMessage = "Đã đặt lại trạng thái cửa sổ."
                cleared = true
            }
        }
        if (fixed > 0 || cleared) {
            saveState()
        }
        return fixed
    }

    fun refreshWindowDiag(): JSONObject? = try {
        android.refreshDiagnostics(profiles.keys)
    } catch (_: Exception) {
        null
    }

    fun scan(): String {
        val installed = android.packages()
        if (installed.isNotEmpty()) {
            val installedSet = installed.toSet()
            val removedPkgs = profiles.keys.filter { it !in installedSet }
            for (deadPkg in removedPkgs) {
                val old = profiles.remove(deadPkg)
                if (old != null) {
                    accounts[deadPkg]?.let { acc ->
                        if (!slotAccounts.containsKey(old.slot) && (acc.cookie.isNotEmpty() || acc.password.isNotEmpty())) {
                            slotAccounts[old.slot] = acc
                        }
                    }
                }
                health.remove(deadPkg)
                launchQueue.removeAll { it.packageName == deadPkg }
            }
        }
        val knownSlots = mapOf("free.nokaA" to 3, "free.nokaB" to 4, "free.nokaC" to 1, "free.nokaD" to 2)
        val occupied = profiles.values.map { it.slot }.toMutableSet()
        for (pkg in installed) {
            if (pkg in profiles || pkg in excludedPackages) continue
            val desired = knownSlots[pkg]
            val slot = if (desired != null && desired !in occupied) desired else (1..99).first { it !in occupied }
            if (slot > 36) continue
            occupied.add(slot)
            val label = android.appLabel(pkg) ?: when {
                pkg.startsWith("free.noka") -> {
                    val suffix = pkg.removePrefix("free.noka")
                    if (suffix.length == 1 && suffix[0] in 'A'..'Z') "Noka ${suffix[0] - 'A' + 1}" else pkg
                }
                pkg == "com.roblox.client" -> "Roblox Quốc tế"
                pkg.startsWith("com.roblox.client.") -> "Roblox ${pkg.removePrefix("com.roblox.client.")}"
                else -> pkg
            }
            val rawSlotAcc = slotAccounts[slot]?.let { sa ->
                if (findLockedMatch(sa.username, sa.cookie) != null) {
                    slotAccounts.remove(slot)
                    null
                } else {
                    sa
                }
            }
            val acc = accounts[pkg] ?: rawSlotAcc?.let {
                AccountRecord(pkg, it.username, it.password, it.cookie).also { inherited -> accounts[pkg] = inherited }
            }
            val user = acc?.username ?: ""
            profiles[pkg] = CloneProfile(packageName = pkg, label = label, username = user, slot = slot)
        }
        for (p in profiles.values) {
            if (accounts[p.packageName] == null && slotAccounts[p.slot] != null) {
                val sa = slotAccounts.getValue(p.slot)
                if (findLockedMatch(sa.username, sa.cookie) != null) {
                    slotAccounts.remove(p.slot)
                } else {
                    accounts[p.packageName] = AccountRecord(p.packageName, sa.username, sa.password, sa.cookie)
                    if (p.username.isEmpty()) p.username = sa.username
                }
            }
            syncProfileFromCookieDb(p, verifyRemote = false, extractIntoVault = true)
        }
        saveAccounts()
        saveState()
        if (installed.isEmpty()) {
            val diag = android.scanDiagnostics()
            return if (diag.isNotEmpty()) {
                "Phát hiện 0 bản clone ($diag)."
            } else {
                "Phát hiện 0 bản clone. Cấu hình cũ được giữ nguyên."
            }
        }
        return "Phát hiện ${installed.size} bản clone. Cấu hình cũ được giữ nguyên."
    }

    private fun compactGridAndSlots() {
        val ordered = profiles.values.sortedBy { it.slot }
        ordered.forEachIndexed { idx, p -> p.slot = idx + 1 }
        val cur = grid ?: return
        if (profiles.isEmpty()) {
            grid = null
            return
        }
        val activeCount = maxOf(profiles.values.count { it.enabled }, profiles.size, 1)
        val (w, h) = android.displaySize()
        val (sr, sc) = AndroidInspector.suggestGridShape(activeCount, w, h)
        if (sr != cur.rows || sc != cur.cols) {
            val nextGrid = cur.copy(rows = sr, cols = sc)
            grid = nextGrid
            try {
                layout(nextGrid, launch = false)
            } catch (_: Exception) {
            }
        }
    }

    private fun requireProfile(pkg: String): CloneProfile {
        if (!ConfigLimits.isAllowedPackage(pkg) || pkg !in profiles) {
            throw AgentException("Bản clone chưa được quét và thêm vào quản lý.")
        }
        return profiles.getValue(pkg)
    }

    private fun visibleWindowBounds(pkg: String, tasksText: String?, windowsText: String?): RectBounds? {
        if (!windowsText.isNullOrEmpty() && AndroidInspector.checkWindowManager(windowsText, pkg) == false) {
            return null
        }
        AndroidInspector.parseWindowFrame(windowsText, pkg)?.frame?.let { return it }
        val tid = AndroidInspector.parseTasks(tasksText)[pkg]
        if (tid != null) {
            AndroidInspector.taskBounds(tasksText, tid).first?.let { return it }
        }
        val gs = grid ?: return null
        val p = profiles[pkg] ?: return null
        val (w, h) = try { android.displaySize() } catch (_: Exception) { return null }
        val cells = AndroidInspector.gridBounds(w, h, gs.rows, gs.cols, gs.gap, gs.top, gs.bottom)
        return if (p.slot in 1..cells.size) cells[p.slot - 1] else null
    }

    private fun detectVisualLeaveTap(
        pkg: String,
        tasksText: String?,
        windowsText: String?,
        screenFrame: ScreenFrame?,
    ): Pair<Int, Int>? {
        android.findAccessibilityLeaveTap(pkg)?.let { return it }
        if (screenFrame == null) return null
        if (!windowsText.isNullOrEmpty() && AndroidInspector.checkWindowManager(windowsText, pkg) == false) {
            return null
        }
        val bounds = visibleWindowBounds(pkg, tasksText, windowsText)
        return android.detectLeaveTap(pkg, bounds, screenFrame)
    }

    fun layout(settings: GridSettings, launch: Boolean = true): Pair<Int, Int> {
        val selected = profiles.values.filter { it.enabled }.sortedBy { it.slot }
        if (selected.isEmpty()) throw AgentException("Chưa có bản nào bật quản lý.")
        val targetPkgs = selected.map { it.packageName }
        val useNativeNoka = android.nativeFloatingSupported(targetPkgs)
        if (!useNativeNoka && !android.freeformSupported()) {
            throw AgentException("Máy chưa hỗ trợ/bật freeform. Dùng Bật cửa sổ tự do, rồi kiểm tra lại.")
        }
        if (launch) android.beginGridPass()
        val (w, h) = android.displaySize()
        val cells = AndroidInspector.gridBounds(w, h, settings.rows, settings.cols, settings.gap, settings.top, settings.bottom)
        if (selected.any { it.slot > cells.size }) throw AgentException("Có bản nằm ngoài số ô lưới; chỉnh vị trí hoặc tăng hàng/cột.")

        val runningMap = try {
            android.runningStates(targetPkgs)
        } catch (_: Exception) {
            selected.associate { it.packageName to android.running(it.packageName) }
        }
        val cfg = effectiveConfig()
        val failures = mutableListOf<String>()
        var keptOnline = 0
        var opened = 0
        for (p in selected) {
            val isRunning = runningMap[p.packageName] == true
            if (!launch && !isRunning) continue
            try {
                if (isRunning) {
                    // Resize existing live window into its grid cell WITHOUT killing the running game.
                    android.resize(p.packageName, cells[p.slot - 1], launch = false)
                    keptOnline++
                } else {
                    val nowMs = System.currentTimeMillis()
                    val target = resolveEffectiveTarget(p, cfg, nowMs)
                    p.lastTargetKey = target.rawKey
                    android.resize(p.packageName, cells[p.slot - 1], launch = true, placeId = target.placeId, jobId = target.jobId)
                    health[p.packageName] = HealthTracker(lastCheckMs = nowMs, lastLaunchMs = nowMs)
                    p.healthState = "booting"
                    p.healthMessage = "Đang khởi chạy vào lưới."
                    opened++
                }
                p.error = null
            } catch (e: AgentException) {
                p.error = e.message
                failures.add("${p.label}: ${e.message}")
            }
        }
        saveState()
        if (failures.isNotEmpty()) throw AgentException(failures.joinToString("; "))
        return keptOnline to opened
    }

    private fun launchPackage(
        pkg: String,
        placeId: String,
        jobId: String,
        forceStop: Boolean,
        leaveTap: Pair<Int, Int>? = null,
    ) {
        if (forceStop) {
            android.close(pkg)
        } else if (leaveTap != null) {
            android.tapScreen(leaveTap.first, leaveTap.second)
            try {
                Thread.sleep(1300)
            } catch (_: InterruptedException) {
            }
        }
        val currentGrid = grid
        if (currentGrid != null) {
            val nativeNoka = android.nativeFloatingSupported(listOf(pkg))
            if (!nativeNoka && !android.freeformSupported()) {
                android.open(pkg, freeform = false, placeId = placeId, jobId = jobId)
                return
            }
            val (w, h) = android.displaySize()
            val cells = AndroidInspector.gridBounds(w, h, currentGrid.rows, currentGrid.cols, currentGrid.gap, currentGrid.top, currentGrid.bottom)
            val profile = requireProfile(pkg)
            if (profile.slot in 1..cells.size) {
                android.resize(pkg, cells[profile.slot - 1], launch = true, placeId = placeId, jobId = jobId)
            } else {
                android.open(pkg, freeform = false, placeId = placeId, jobId = jobId)
            }
        } else {
            android.open(pkg, freeform = false, placeId = placeId, jobId = jobId)
        }
    }

    fun openProfile(
        pkg: String,
        forceStop: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        leaveTap: Pair<Int, Int>? = null,
    ) {
        val profile = requireProfile(pkg)
        val rawAcc = accounts[pkg]
        val candidateUser = rawAcc?.username.orEmpty().ifEmpty { profile.username }
        findLockedMatch(candidateUser, rawAcc?.cookie.orEmpty())?.let { locked ->
            quarantineLockedProfile(profile, rawAcc, candidateUser, locked.reason)
            throw AgentException("Tài khoản ${locked.username.ifEmpty { profile.label }} đang bị khóa (${locked.reason}) — đã đăng xuất và chặn đăng nhập lại.")
        }
        val acc = effectiveAccountFor(profile)
        val hasVaultCookie = acc != null && acc.cookie.isNotEmpty() && profile.cookieStatus != "invalid"
        val loggedOutManual = leaveTap == null && (
            (!hasVaultCookie && (
                profile.loginStatus == "logged_out" ||
                    profile.healthState == "auth_required" ||
                    profile.sqliteStatus == "none" ||
                    (profile.username.isBlank() &&
                        try {
                            val probe = android.probeCookieDb(pkg, verifyRemote = false)
                            if (probe.supported && !probe.hasDb) {
                                profile.sqliteStatus = "none"
                                profile.loginStatus = "logged_out"
                                true
                            } else {
                                false
                            }
                        } catch (_: Exception) {
                            false
                        })
                )) ||
                (acc != null && acc.cookie.isEmpty() && acc.password.isNotEmpty() && profile.loginStatus == "logged_out")
            )
        profile.enabled = true
        profile.error = null
        profile.healthState = "booting"
        profile.healthMessage = when {
            leaveTap != null -> "Đang bấm Leave và join lại game."
            loggedOutManual -> "Đang mở Roblox để bạn đăng nhập tài khoản mới."
            else -> "Đang khởi chạy vào game."
        }
        val cfg = effectiveConfig()
        val target = if (loggedOutManual) ResolvedTarget("", "", "") else resolveEffectiveTarget(profile, cfg, nowMs)
        profile.lastTargetKey = target.rawKey
        saveState()
        launchPackage(pkg, target.placeId, target.jobId, forceStop, leaveTap)
        val h = HealthTracker(lastCheckMs = nowMs, lastLaunchMs = nowMs)
        health[pkg] = h
        lastAnyLaunchMs = nowMs
        lastAnyLaunchPkg = pkg
        profile.lastRejoinAt = System.currentTimeMillis()
        saveState()
    }

    fun enqueueLaunch(
        pkg: String,
        forceStop: Boolean = false,
        leaveTap: Pair<Int, Int>? = null,
        earliestMs: Long = 0L,
        skipIfInGame: Boolean = false,
    ) {
        if (skipIfInGame) {
            launchQueue.removeAll { it.packageName == pkg && it.skipIfInGame }
        } else {
            launchQueue.removeAll { it.packageName == pkg }
        }
        launchQueue.addLast(QueuedLaunch(pkg, forceStop, leaveTap, earliestMs, skipIfInGame))
        if (!skipIfInGame) {
            profiles[pkg]?.apply {
                healthState = "booting"
                healthMessage = if (leaveTap != null) "Đang xếp hàng bấm Leave & join lại." else "Đang xếp hàng khởi chạy tuần tự."
            }
        }
    }

    fun drainLaunchQueue(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (launchQueue.isEmpty()) return false
        val cfg = effectiveConfig()
        repeat(launchQueue.size) {
            val item = launchQueue.first()
            val h = health.getOrPut(item.packageName) { HealthTracker() }
            if (canLaunch(item.packageName, h, nowMs, cfg)) {
                launchQueue.removeFirst()
                try {
                    openProfile(item.packageName, forceStop = item.forceStop, nowMs = nowMs, leaveTap = item.leaveTap)
                } catch (e: Exception) {
                    profiles[item.packageName]?.apply {
                        error = e.message
                        healthMessage = e.message
                    }
                }
                return true
            }
            launchQueue.addLast(launchQueue.removeFirst())
        }
        return false
    }

    fun execute(command: JSONObject, nowMs: Long = System.currentTimeMillis()): String {
        return when (val action = command.getString("action")) {
            "scan" -> scan()
            "set_accounts" -> {
                val records = crypto.decryptAccounts(command.getJSONObject("sealed"))
                for (r in records) requireProfile(r.packageName)
                val skippedLocked = mutableListOf<String>()
                var savedCount = 0
                for (r in records) {
                    val lockedMatch = findLockedMatch(r.username, r.cookie)
                    if (lockedMatch != null) {
                        val name = r.username.ifEmpty { lockedMatch.username }.ifEmpty { r.packageName }
                        skippedLocked.add(name)
                        continue
                    }
                    val profile = profiles.getValue(r.packageName)
                    val prev = accounts[r.packageName]
                    val merged = AccountRecord(
                        packageName = r.packageName,
                        username = r.username.ifEmpty { prev?.username.orEmpty() },
                        password = r.password.ifEmpty { prev?.password.orEmpty() },
                        cookie = r.cookie.ifEmpty { prev?.cookie.orEmpty() },
                    )
                    rememberAccountLocked(profile, merged)
                    removeMatchingSparesLocked(merged.username, merged.cookie)
                    if (profile.error?.contains("bị khóa") == true) {
                        profile.error = null
                        profile.healthMessage = null
                        profile.enabled = true
                        profile.autoReopen = true
                    }
                    if (merged.cookie.isNotEmpty()) {
                        profile.cookieStatus = "unverified"
                    }
                    health.remove(r.packageName)
                    profile.loginMessage = "Đã lưu tài khoản ${merged.username.ifEmpty { profile.label }} trên máy."
                    savedCount++
                }
                if (savedCount == 0 && skippedLocked.isNotEmpty()) {
                    throw AgentException(
                        "Tài khoản đang nằm trong danh sách bị khóa (${skippedLocked.joinToString(", ")}), không cho phép nhập/đăng nhập lại. Hãy gỡ khỏi danh sách khóa nếu muốn dùng lại.",
                    )
                }
                saveAccounts()
                saveState()
                if (skippedLocked.isNotEmpty()) {
                    "Đã lưu $savedCount tài khoản; đã bỏ qua ${skippedLocked.size} tài khoản đang bị khóa (${skippedLocked.joinToString(", ")})."
                } else {
                    "Đã lưu $savedCount tài khoản riêng trên máy."
                }
            }
            "profile" -> {
                val item = command.getJSONObject("profile")
                val pkg = item.getString("package")
                val target = requireProfile(pkg)
                val slot = item.getInt("slot")
                if (slot !in 1..36) throw AgentException("Vị trí slot không hợp lệ.")
                val placeId = item.optString("placeId", target.placeId).trim()
                val jobId = item.optString("jobId", target.jobId).trim()
                if (!ConfigLimits.PLACE_ID_REGEX.matches(placeId)) throw AgentException("Place ID không hợp lệ.")
                if (!ConfigLimits.JOB_ID_REGEX.matches(jobId)) throw AgentException("Job ID không hợp lệ.")
                val prevSlot = target.slot
                for (other in profiles.values) {
                    if (other.packageName != pkg && other.slot == slot) other.slot = prevSlot
                }
                target.label = item.getString("label").trim()
                target.username = item.getString("username").trim()
                target.slot = slot
                target.enabled = item.getBoolean("enabled")
                if (item.has("autoReopen")) target.autoReopen = item.getBoolean("autoReopen")
                target.placeId = placeId
                target.jobId = jobId
                saveState()
                "Đã lưu cấu hình bản clone."
            }
            "set_watch" -> {
                val enabled = command.getBoolean("enabled")
                watch = enabled
                rejoinConfig = rejoinConfig.copy(enabled = enabled)
                health.clear()
                launchQueue.clear()
                if (!enabled) launchEpoch.incrementAndGet()
                val gridNote = if (enabled) ensureAutoGridOnWatchdogEnable() else null
                saveState()
                if (enabled) {
                    if (gridNote != null) "Đã bật Auto-rejoin ($gridNote)." else "Đã bật Auto-rejoin."
                } else {
                    "Đã tắt Auto-rejoin."
                }
            }
            "set_rejoin_config" -> {
                val wasEnabled = watch
                val cfg = RejoinConfig.fromJsonStrict(command.getJSONObject("config"))
                rejoinConfig = cfg
                watch = cfg.enabled
                if (!cfg.enabled) launchEpoch.incrementAndGet()
                for (h in health.values) {
                    h.lastCheckMs = null
                    h.windowClosedSinceMs = null
                    h.disconnectSinceMs = null
                    h.socketLostSinceMs = null
                }
                val gridNote = if (cfg.enabled && (!wasEnabled || grid == null)) {
                    ensureAutoGridOnWatchdogEnable()
                } else {
                    null
                }
                saveState()
                val target = when {
                    cfg.placeId.isNotEmpty() && cfg.jobId.isNotEmpty() -> "Place ${cfg.placeId} (${cfg.jobId.take(12)})"
                    cfg.placeId.isNotEmpty() -> "Place ${cfg.placeId}"
                    cfg.jobId.startsWith("share-") -> "Server Share (${cfg.jobId.removePrefix("share-").take(8)})"
                    cfg.jobId.isNotEmpty() -> "Job ${cfg.jobId.take(12)}"
                    else -> "mặc định"
                }
                val gridPart = gridNote?.let { "; $it" } ?: ""
                "Đã lưu cấu hình Auto-rejoin (${if (cfg.enabled) "Bật" else "Tắt"}, $target$gridPart)."
            }
            "close" -> {
                val pkg = command.getString("package")
                val p = requireProfile(pkg)
                p.enabled = false
                p.autoReopen = false
                p.healthState = "stopped"
                p.healthMessage = "Đã đóng thủ công từ dashboard."
                launchQueue.removeAll { it.packageName == pkg }
                saveState()
                android.close(pkg)
                "Đã đóng và tạm dừng tự mở lại cho bản này."
            }
            "open" -> {
                val pkg = command.getString("package")
                val p = requireProfile(pkg)
                p.enabled = true
                p.autoReopen = true
                openProfile(pkg, forceStop = false, nowMs = nowMs)
                "Đã mở ${p.label}."
            }
            "rejoin" -> {
                val pkg = command.getString("package")
                val force = command.optBoolean("force", false)
                val p = requireProfile(pkg)
                p.enabled = true
                p.autoReopen = true
                if (force || !android.running(pkg)) {
                    openProfile(pkg, forceStop = force, nowMs = nowMs)
                    if (force) "Đã tắt & mở lại ${p.label}." else "Đã mở ${p.label}."
                } else {
                    val peers = try { android.udpPeers(pkg) } catch (_: Exception) { null }
                    val tasksText = try { android.tasks() } catch (_: Exception) { "" }
                    val windowsText = try { android.windows() } catch (_: Exception) { "" }
                    val accMap = android.accessibilityTexts()
                    val fastState = AndroidInspector.inspectActivityAuthOrAnr(tasksText, windowsText, pkg)
                    val uiState = accMap?.let {
                        AndroidInspector.inspectUiTexts(it[pkg].orEmpty(), it["android"].orEmpty())
                    } ?: "unknown"
                    var leaveTap = if ((peers?.isNotEmpty()) != true) {
                        android.findAccessibilityLeaveTap(pkg)
                    } else null
                    if ((peers?.isNotEmpty()) != true && leaveTap == null) {
                        val screen = try { android.captureScreenRgba() } catch (_: Exception) { null }
                        leaveTap = detectVisualLeaveTap(pkg, tasksText, windowsText, screen)
                    }
                    when {
                        leaveTap != null || fastState == "disconnected" || uiState == "disconnected" -> {
                            openProfile(pkg, forceStop = false, nowMs = nowMs, leaveTap = leaveTap)
                            if (leaveTap != null) {
                                "${p.label}: Đã bấm Leave trên bảng lỗi & join lại game (không tắt app)."
                            } else {
                                "${p.label}: Phát hiện mất kết nối; đã join lại game (không tắt app)."
                            }
                        }
                        peers != null && peers.isNotEmpty() -> {
                            val raw = rawTarget(p, effectiveConfig())
                            if (shouldSwitchOnlineCloneForTarget(p, raw)) {
                                openProfile(pkg, forceStop = true, nowMs = nowMs)
                                "${p.label}: Đổi sang server mới — đã tắt & mở lại vào server mới."
                            } else {
                                p.healthState = "running"
                                p.healthMessage = "Đang online trong game (${peers.size} kết nối server) — giữ nguyên."
                                p.error = null
                                saveState()
                                "${p.label} đang online trong game — giữ nguyên không tắt (dùng Force nếu muốn tắt hẳn)."
                            }
                        }
                        else -> {
                            val raw = rawTarget(p, effectiveConfig())
                            val prevLaunchMs = health[pkg]?.lastLaunchMs
                            val stuckLobbyRetry = p.lastTargetKey == raw.rawKey && prevLaunchMs != null && nowMs - prevLaunchMs >= 15_000L
                            openProfile(pkg, forceStop = stuckLobbyRetry, nowMs = nowMs)
                            if (stuckLobbyRetry) {
                                "${p.label}: Kẹt ở sảnh trên cùng server; đã tắt & mở lại để join lại."
                            } else {
                                "${p.label}: Đang ở sảnh; đã gửi link join vào game (không tắt app)."
                            }
                        }
                    }
                }
            }
            "remove_profile" -> {
                val pkg = command.getString("package")
                if (!ConfigLimits.isAllowedPackage(pkg)) throw AgentException("Package không hợp lệ.")
                val p = profiles[pkg]
                if (p == null) {
                    if (pkg in excludedPackages) {
                        return@execute "Tab này đã được xóa khỏi danh sách (${profiles.size} tab còn lại)."
                    }
                    throw AgentException("Bản clone chưa được quét và thêm vào quản lý.")
                }
                launchQueue.removeAll { it.packageName == pkg }
                health.remove(pkg)
                profiles.remove(pkg)
                excludedPackages.add(pkg)
                compactGridAndSlots()
                saveState()
                android.close(pkg)
                "Đã đóng và xóa ${p.label} khỏi danh sách (${profiles.size} tab còn lại)."
            }
            "restore_profiles" -> {
                val prevExcluded = excludedPackages.size
                excludedPackages.clear()
                val scanMsg = scan()
                compactGridAndSlots()
                saveState()
                "Đã khôi phục $prevExcluded tab đã xóa. $scanMsg"
            }
            "fullscreen" -> {
                val pkg = command.getString("package")
                val p = requireProfile(pkg)
                p.enabled = true
                val cfg = effectiveConfig()
                val wasRunning = android.running(pkg)
                val target = if (wasRunning) rawTarget(p, cfg) else resolveEffectiveTarget(p, cfg, nowMs)
                if (!wasRunning) p.lastTargetKey = target.rawKey
                android.showFullscreen(pkg, profiles.keys, placeId = target.placeId, jobId = target.jobId)
                val usedNative = android.nativeFloatingSupported(listOf(pkg))
                val viaSuffix = if (usedNative) " qua nút [□] của Noka" else ""
                if (wasRunning) {
                    "Đã phóng ${p.label} ra toàn màn hình$viaSuffix (giữ nguyên game đang chạy)."
                } else {
                    health[pkg] = HealthTracker(lastCheckMs = nowMs, lastLaunchMs = nowMs)
                    p.healthState = "booting"
                    p.healthMessage = "Đang khởi chạy toàn màn hình."
                    saveState()
                    "Đã mở ${p.label} ở chế độ toàn màn hình$viaSuffix."
                }
            }
            "minimize" -> {
                val pkg = command.getString("package")
                val p = requireProfile(pkg)
                if (!android.running(pkg)) {
                    "${p.label} hiện không chạy."
                } else {
                    android.minimizeProfile(pkg)
                    "Đã thu nhỏ ${p.label} bằng thanh tác vụ Noka (giữ nguyên game đang chạy)."
                }
            }
            "minimize_all" -> {
                android.minimizeAll(profiles.keys)
                "Đã thu nhỏ các tab đang chạy xuống màn hình chính (giữ nguyên game)."
            }
            "close_all" -> {
                launchQueue.clear()
                launchEpoch.incrementAndGet()
                val ordered = profiles.values.sortedBy { it.slot }
                for (p in ordered) {
                    p.autoReopen = false
                    p.healthState = "stopped"
                    p.healthMessage = "Đã đóng tất cả tab từ dashboard."
                    p.error = null
                    health.remove(p.packageName)
                }
                saveState()
                val stoppedNow = android.closeAll(ordered.map { it.packageName })
                "Đã đóng đồng loạt $stoppedNow/${ordered.size} tab Roblox và tạm dừng tự mở lại."
            }
            "retile" -> {
                val gs = grid ?: run {
                    val (w, h) = android.displaySize()
                    val active = profiles.values.filter { it.enabled }.sortedBy { it.slot }
                    val (sr, sc) = AndroidInspector.suggestGridShape(maxOf(active.size, 1), w, h)
                    val (barTop, barBottom) = android.systemBarInsets()
                    GridSettings(rows = sr, cols = sc, gap = 4, top = barTop, bottom = barBottom).also {
                        grid = it
                    }
                }
                layout(gs, launch = false)
                saveState()
                "Đã đưa các tab đang chạy về lưới ${gs.rows}×${gs.cols} (không tắt game)."
            }
            "trim_ram" -> {
                val pkgs = profiles.keys.ifEmpty { android.packages() }
                val manageGms = command.optBoolean("force", false)
                val enableGms = command.optBoolean("enabled", false)
                android.deepTrimAndToggleGms(pkgs, manageGms = manageGms, enableGms = enableGms)
            }
            "optimize_ram" -> {
                val fpsCap = command.optInt("fpsCap", 0).coerceIn(0, 120)
                val lowGraphics = command.optBoolean("lowGraphics", false)
                val pkgs = profiles.keys.ifEmpty { android.packages() }
                val msg = android.applyClientSettings(pkgs, fpsCap, lowGraphics)
                optFpsCap = fpsCap
                optLowGraphics = lowGraphics
                optUpdatedAt = System.currentTimeMillis()
                saveState()
                msg
            }
            "open_all", "rejoin_all" -> {
                val forceStop = action == "rejoin_all" && command.optBoolean("force", false)
                val smartRejoin = action == "rejoin_all" && !forceStop
                val selected = profiles.values.filter { it.enabled }.sortedBy { it.slot }
                if (selected.isEmpty()) throw AgentException("Chưa có bản nào đang bật quản lý.")
                for (p in selected) p.autoReopen = true
                val cfg = effectiveConfig()

                if (!smartRejoin) {
                    if (cfg.delayBetweenClonesSec > 0) {
                        for (p in selected) {
                            health.remove(p.packageName)
                            enqueueLaunch(p.packageName, forceStop)
                        }
                        saveState()
                        drainLaunchQueue(nowMs)
                        val verb = if (forceStop) "tắt & rejoin" else "mở"
                        "Đã xếp hàng $verb tuần tự ${selected.size} bản (giãn cách ${cfg.delayBetweenClonesSec}s)."
                    } else {
                        for (p in selected) openProfile(p.packageName, forceStop = forceStop, nowMs = nowMs)
                        val verb = if (forceStop) "tắt & rejoin" else "mở"
                        "Đã $verb ${selected.size} bản đang bật."
                    }
                } else {
                    val selectedPkgs = selected.map { it.packageName }
                    val runningMap = try {
                        android.runningStates(selectedPkgs)
                    } catch (_: Exception) {
                        selectedPkgs.associateWith { android.running(it) }
                    }
                    val alivePkgs = selectedPkgs.filter { runningMap[it] == true }
                    val peersMap = if (alivePkgs.isNotEmpty()) {
                        try { android.allUdpPeers(alivePkgs) } catch (_: Exception) { emptyMap() }
                    } else emptyMap()
                    val offlineAlive = alivePkgs.filter { (peersMap[it]?.isNotEmpty()) != true }
                    val tasksText = if (offlineAlive.isNotEmpty()) try { android.tasks() } catch (_: Exception) { "" } else ""
                    val windowsText = if (offlineAlive.isNotEmpty()) try { android.windows() } catch (_: Exception) { "" } else ""
                    val accMap = if (offlineAlive.isNotEmpty()) android.accessibilityTexts() else null
                    var cachedScreen: ScreenFrame? = null
                    var screenCaptured = false

                    var keptOnline = 0
                    var switchedServer = 0
                    var leftKicked = 0
                    var joinedWarm = 0
                    var openedNew = 0
                    for (p in selected) {
                        val pkg = p.packageName
                        if (runningMap[pkg] != true) {
                            health.remove(pkg)
                            enqueueLaunch(pkg, forceStop = false)
                            openedNew++
                            continue
                        }
                        val peers = peersMap[pkg]
                        val fastState = AndroidInspector.inspectActivityAuthOrAnr(tasksText, windowsText, pkg)
                        val uiState = accMap?.let {
                            AndroidInspector.inspectUiTexts(it[pkg].orEmpty(), it["android"].orEmpty())
                        } ?: "unknown"
                        var leaveTap = if ((peers?.isNotEmpty()) != true) {
                            android.findAccessibilityLeaveTap(pkg)
                        } else null
                        if ((peers?.isNotEmpty()) != true && leaveTap == null) {
                            if (!screenCaptured) {
                                cachedScreen = try { android.captureScreenRgba() } catch (_: Exception) { null }
                                screenCaptured = true
                            }
                            leaveTap = detectVisualLeaveTap(pkg, tasksText, windowsText, cachedScreen)
                        }
                        if (leaveTap != null || fastState == "disconnected" || uiState == "disconnected") {
                            health.remove(pkg)
                            enqueueLaunch(pkg, forceStop = false, leaveTap = leaveTap)
                            leftKicked++
                        } else if (peers != null && peers.isNotEmpty()) {
                            val raw = rawTarget(p, cfg)
                            if (shouldSwitchOnlineCloneForTarget(p, raw)) {
                                health.remove(pkg)
                                enqueueLaunch(pkg, forceStop = true)
                                switchedServer++
                            } else {
                                p.healthState = "running"
                                p.healthMessage = "Đang online trong game (${peers.size} kết nối server) — giữ nguyên."
                                p.error = null
                                keptOnline++
                            }
                        } else {
                            val raw = rawTarget(p, cfg)
                            val prevLaunchMs = health[pkg]?.lastLaunchMs
                            val stuckLobbyRetry = p.lastTargetKey == raw.rawKey && prevLaunchMs != null && nowMs - prevLaunchMs >= 15_000L
                            health.remove(pkg)
                            enqueueLaunch(pkg, forceStop = stuckLobbyRetry)
                            joinedWarm++
                        }
                    }
                    saveState()
                    val toRun = leftKicked + joinedWarm + openedNew + switchedServer
                    if (toRun > 0) {
                        if (cfg.delayBetweenClonesSec > 0) {
                            drainLaunchQueue(nowMs)
                        } else {
                            while (drainLaunchQueue(nowMs)) {}
                        }
                    }
                    if (toRun == 0) {
                        "Tất cả $keptOnline tab đang online trong game — giữ nguyên không tắt."
                    } else {
                        val parts = buildList {
                            if (keptOnline > 0) add("giữ nguyên $keptOnline tab online")
                            if (switchedServer > 0) add("đổi server $switchedServer tab")
                            if (leftKicked > 0) add("bấm Leave & join lại $leftKicked tab")
                            if (joinedWarm > 0) add("join lại không tắt app $joinedWarm tab")
                            if (openedNew > 0) add("mở mới $openedNew tab")
                        }.joinToString("; ")
                        if (cfg.delayBetweenClonesSec > 0 && toRun > 1) {
                            "Đã xếp hàng tuần tự ($parts; giãn cách ${cfg.delayBetweenClonesSec}s)."
                        } else {
                            "Hoàn tất: $parts."
                        }
                    }
                }
            }
            "grid" -> {
                val (w, h) = android.displaySize()
                val gs = if (command.optBoolean("smart", false)) {
                    val active = profiles.values.filter { it.enabled }.sortedBy { it.slot }
                    val targetCount = maxOf(active.size, 1)
                    val (sr, sc) = AndroidInspector.suggestGridShape(targetCount, w, h)
                    val (barTop, barBottom) = android.systemBarInsets()
                    val capacity = sr * sc
                    val uniqueSlots = active.map { it.slot }.distinct().size
                    if (active.any { it.slot < 1 || it.slot > capacity } || uniqueSlots != active.size) {
                        active.forEachIndexed { idx, p -> p.slot = idx + 1 }
                    }
                    GridSettings(rows = sr, cols = sc, gap = 4, top = barTop, bottom = barBottom)
                } else {
                    GridSettings(
                        rows = command.getInt("rows"),
                        cols = command.getInt("cols"),
                        gap = command.getInt("gap"),
                        top = command.getInt("top"),
                        bottom = command.getInt("bottom"),
                    )
                }
                val (keptOnline, opened) = layout(gs, launch = true)
                grid = gs
                saveState()
                val note = android.lastResizeNote()?.let { " $it" } ?: ""
                "Đã xếp lưới ${gs.rows}×${gs.cols} (${w}×${h}): giữ nguyên $keptOnline tab đang chạy (không tắt game), mở mới $opened tab.$note"
            }
            "enable_freeform" -> {
                if (android.nativeFloatingSupported(profiles.keys)) {
                    android.setFreeformFlags(false, windowBackup)
                    windowBackup = null
                    saveState()
                    "Các bản Noka đang dùng sẵn cửa sổ nổi tích hợp; đã tắt khung tự do Android để tránh chồng 2 thanh tác vụ."
                } else {
                    windowBackup = android.setFreeformFlags(true, windowBackup)
                    saveState()
                    "Đã bật cờ cửa sổ tự do. Một số máy cần khởi động lại Redfinger để áp dụng."
                }
            }
            "restore_windowing" -> {
                launchEpoch.incrementAndGet()
                android.setFreeformFlags(false, windowBackup)
                for (p in profiles.values) {
                    android.close(p.packageName)
                    p.error = null
                    p.healthState = "stopped"
                    p.healthMessage = "Đã đóng và khôi phục cửa sổ mặc định."
                }
                android.resetAppClonerWindows(profiles.keys)
                launchQueue.clear()
                windowBackup = null
                grid = null
                saveState()
                "Đã tắt khung Android đè lên Noka, đóng các clone đang mở và khôi phục cửa sổ mặc định."
            }
            "login" -> {
                val pkg = command.getString("package")
                val p = requireProfile(pkg)
                accounts[pkg]?.let { rawAcc ->
                    findLockedMatch(rawAcc.username, rawAcc.cookie)?.let { locked ->
                        quarantineLockedProfile(p, rawAcc, rawAcc.username, locked.reason)
                        throw AgentException("Tài khoản ${locked.username.ifEmpty { p.label }} đã bị khóa (${locked.reason}) — đã đăng xuất và chặn đăng nhập lại.")
                    }
                }
                val acc = effectiveAccountFor(p) ?: throw AgentException("${p.label} chưa gán tài khoản.")
                if (acc.cookie.isEmpty()) throw AgentException("${p.label} chưa lưu cookie trong kho hoặc SQLite.")
                rememberAccountLocked(p, acc)
                p.enabled = true
                p.autoReopen = true
                val msg = try {
                    applyCookieForProfile(p, acc)
                } catch (e: CookieInstaller.LockedAccountException) {
                    val rec = quarantineLockedProfile(p, acc, e.username, e.reason)
                    val who = rec.username.ifEmpty { p.label }
                    val replaced = if (autoReplaceLocked) {
                        try {
                            assignSpareAccountToProfile(pkg, nowMs, notePrefix = "Acc cũ $who bị khóa · ")
                        } catch (_: Exception) {
                            null
                        }
                    } else null
                    return if (replaced != null) {
                        "$replaced (đã cách ly $who)."
                    } else {
                        "${p.label}: Phát hiện tài khoản $who bị khóa (${rec.reason}) — đã đăng xuất & đưa vào danh sách Tài khoản bị khóa."
                    }
                } catch (e: Exception) {
                    saveState()
                    throw AgentException(e.message ?: "Lỗi nạp cookie")
                }
                saveAccounts()
                openProfile(pkg, forceStop = true, nowMs = nowMs)
                val target = rawTarget(p, effectiveConfig())
                if (target.placeId.isNotEmpty() || target.jobId.isNotEmpty()) {
                    enqueueLaunch(pkg, forceStop = false, earliestMs = System.currentTimeMillis() + 14_000L, skipIfInGame = true)
                }
                "${p.label}: $msg Đã tắt và mở lại tab."
            }
            "login_all" -> {
                val cfg = effectiveConfig()
                val messages = mutableListOf<String>()
                var nonLockFailed = false
                var succeededCount = 0
                var lockedCount = 0
                for (p in profiles.values.sortedBy { it.slot }) {
                    val rawAcc = accounts[p.packageName]
                    if (rawAcc != null) {
                        val locked = findLockedMatch(rawAcc.username, rawAcc.cookie)
                        if (locked != null) {
                            quarantineLockedProfile(p, rawAcc, rawAcc.username, locked.reason)
                            lockedCount++
                            val rep = if (autoReplaceLocked) {
                                try {
                                    assignSpareAccountToProfile(p.packageName, nowMs, useQueue = true, notePrefix = "Acc cũ bị khóa · ")
                                } catch (_: Exception) {
                                    null
                                }
                            } else null
                            if (rep != null) {
                                succeededCount++
                                messages.add(rep)
                            } else {
                                messages.add("${p.label}: bỏ qua & đăng xuất (${locked.username.ifEmpty { "acc" }} đã bị khóa)")
                            }
                            continue
                        }
                    }
                    val acc = effectiveAccountFor(p) ?: continue
                    if (!p.enabled || acc.cookie.isEmpty()) continue
                    rememberAccountLocked(p, acc)
                    try {
                        val msg = applyCookieForProfile(p, acc)
                        enqueueLaunch(p.packageName, forceStop = true)
                        succeededCount++
                        messages.add("${p.label}: $msg")
                    } catch (e: CookieInstaller.LockedAccountException) {
                        val rec = quarantineLockedProfile(p, acc, e.username, e.reason)
                        lockedCount++
                        val rep = if (autoReplaceLocked) {
                            try {
                                assignSpareAccountToProfile(p.packageName, nowMs, useQueue = true, notePrefix = "Acc cũ bị khóa · ")
                            } catch (_: Exception) {
                                null
                            }
                        } else null
                        if (rep != null) {
                            succeededCount++
                            messages.add(rep)
                        } else {
                            messages.add("${p.label}: phát hiện khóa & đã đăng xuất (${rec.username.ifEmpty { "acc" }})")
                        }
                    } catch (e: Exception) {
                        nonLockFailed = true
                        messages.add("${p.label}: ${e.message ?: "Lỗi nạp cookie"}")
                    }
                }
                saveAccounts()
                saveState()
                if (messages.isEmpty()) throw AgentException("Chưa có cookie đã sao lưu trên các bản đang bật. Bấm Lấy Cookie DB trước hoặc dùng Điền TK & MK.")
                if (cfg.delayBetweenClonesSec > 0) {
                    drainLaunchQueue(nowMs)
                } else {
                    while (drainLaunchQueue(nowMs)) {}
                }
                if (nonLockFailed || (succeededCount == 0 && lockedCount == 0)) throw AgentException(messages.joinToString("; "))
                messages.joinToString("; ")
            }
            "fill_login" -> {
                val pkg = command.getString("package")
                runFillLogin(pkg, nowMs)
            }
            "fill_login_all" -> {
                val preLockedMessages = mutableListOf<String>()
                val targets = mutableListOf<CloneProfile>()
                for (p in profiles.values.sortedBy { it.slot }) {
                    val rawAcc = accounts[p.packageName]
                    if (rawAcc != null) {
                        val locked = findLockedMatch(rawAcc.username, rawAcc.cookie)
                        if (locked != null) {
                            quarantineLockedProfile(p, rawAcc, rawAcc.username, locked.reason)
                            val rep = if (autoReplaceLocked) {
                                try {
                                    assignSpareAccountToProfile(p.packageName, nowMs, useQueue = false, notePrefix = "Acc cũ bị khóa · ")
                                } catch (_: Exception) {
                                    null
                                }
                            } else null
                            preLockedMessages.add(rep ?: "${p.label}: bỏ qua & đăng xuất (${locked.username.ifEmpty { "acc" }} đã bị khóa)")
                            continue
                        }
                    }
                    val acc = effectiveAccountFor(p)
                    if (p.enabled && acc != null && acc.username.isNotEmpty() && acc.password.isNotEmpty()) {
                        targets.add(p)
                    }
                }
                if (targets.isEmpty() && preLockedMessages.isEmpty()) {
                    throw AgentException("Chưa có bản đang bật nào được lưu đủ tài khoản và mật khẩu.")
                }
                val messages = preLockedMessages.toMutableList()
                var failed = false
                for (p in targets) {
                    try {
                        val msg = runFillLogin(p.packageName, nowMs)
                        messages.add("${p.label}: $msg")
                    } catch (e: Exception) {
                        failed = true
                        messages.add("${p.label}: ${e.message ?: "Chưa điền được"}")
                    }
                }
                saveState()
                if (failed) throw AgentException(messages.joinToString("; "))
                messages.joinToString("; ")
            }
            "status" -> {
                val deepCheck = command.optBoolean("force", false)
                val accOk = try {
                    android.ensureAccessibilityEnabled()
                } catch (_: Exception) {
                    android.isAccessibilityEnabled()
                }
                try {
                    android.refreshDiagnostics(profiles.keys)
                } catch (_: Exception) {
                }
                val accTexts = try {
                    android.accessibilityTexts()
                } catch (_: Exception) {
                    null
                }
                val tasksText = try {
                    android.tasks()
                } catch (_: Exception) {
                    null
                }
                var loggedInCount = 0
                var loggedOutCount = 0
                var lockedCount = 0
                val replacedMsgs = mutableListOf<String>()
                for (p in profiles.values.sortedBy { it.slot }) {
                    val pkgTexts = accTexts?.get(p.packageName).orEmpty()
                    val sysTexts = accTexts?.get("android").orEmpty()
                    val uiState = AndroidInspector.inspectUiTexts(pkgTexts, sysTexts)
                    val actState = AndroidInspector.inspectActivityAuthOrAnr(tasksText, null, p.packageName)
                    if (uiState == "locked" || actState == "locked") {
                        val uiReason = AndroidInspector.detectLockedReason(pkgTexts) ?: "Phát hiện màn hình tài khoản bị khóa / đình chỉ."
                        quarantineLockedProfile(p, effectiveAccountFor(p), p.username, uiReason)
                        lockedCount++
                        if (autoReplaceLocked && spareAccounts.isNotEmpty()) {
                            try {
                                assignSpareAccountToProfile(p.packageName, nowMs, notePrefix = "Acc cũ bị khóa · ")?.let {
                                    replacedMsgs.add(it)
                                    loggedInCount++
                                }
                            } catch (_: Exception) {
                            }
                        }
                        continue
                    }
                    when (syncProfileFromCookieDb(p, verifyRemote = deepCheck, extractIntoVault = true)) {
                        "valid", "logged_in" -> loggedInCount++
                        "logged_out", "invalid" -> loggedOutCount++
                        "locked" -> {
                            lockedCount++
                            if (autoReplaceLocked && spareAccounts.isNotEmpty()) {
                                try {
                                    assignSpareAccountToProfile(p.packageName, nowMs, notePrefix = "Acc cũ bị khóa · ")?.let {
                                        replacedMsgs.add(it)
                                        loggedInCount++
                                    }
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                }
                if (loggedInCount + loggedOutCount + lockedCount > 0) {
                    saveAccounts()
                    saveState()
                }
                val lockedSuffix = if (lockedCount > 0) " · Phát hiện & đăng xuất $lockedCount acc bị khóa!" else ""
                val repSuffix = if (replacedMsgs.isNotEmpty()) " · Đã thay tự động ${replacedMsgs.size} acc dự phòng (${replacedMsgs.joinToString(", ")})." else ""
                val spareHint = if (spareAccounts.isNotEmpty()) " · Kho dự phòng còn ${spareAccounts.values.count { it.status != "invalid" }} acc." else ""
                if (deepCheck) {
                    val readyBackup = profiles.values.count { (effectiveAccountFor(it)?.cookie?.isNotEmpty()) == true }
                    "Đã kiểm tra SQLite ${profiles.size} bản: $loggedInCount đã đăng nhập (đã sao lưu cookie), $loggedOutCount chưa đăng nhập · Kho clone có $readyBackup/${profiles.size} cookie$lockedSuffix$repSuffix$spareHint"
                } else if (accOk) {
                    "Đã bật Accessibility (Root) và cập nhật trạng thái$lockedSuffix$repSuffix$spareHint"
                } else {
                    "Đã cập nhật trạng thái (Accessibility đang chờ hệ thống kết nối)$lockedSuffix$repSuffix$spareHint"
                }
            }
            "manage_locked" -> {
                val clearAll = command.optBoolean("force", false)
                val targetId = command.optString("targetId", "").trim()
                if (clearAll) {
                    val count = lockedAccounts.size
                    lockedAccounts.clear()
                    saveAccounts()
                    saveState()
                    "Đã xóa $count tài khoản khỏi danh sách bị khóa."
                } else {
                    if (targetId.isEmpty()) throw AgentException("Thiếu targetId để gỡ tài khoản bị khóa.")
                    val removed = lockedAccounts.remove(targetId)
                        ?: throw AgentException("Không tìm thấy tài khoản trong danh sách bị khóa.")
                    saveAccounts()
                    saveState()
                    val who = removed.username.ifEmpty { removed.lastLabel }.ifEmpty { removed.id }
                    "Đã gỡ $who khỏi danh sách bị khóa (cho phép nhập / login lại)."
                }
            }
            "add_spares" -> {
                val records = crypto.decryptSpareAccounts(command.getJSONObject("sealed"))
                val replaceAll = command.optBoolean("force", false)
                val explicitFillChoice = if (command.has("enabled")) command.getBoolean("enabled") else null
                val fillEmpty = explicitFillChoice == true
                val allowAutoLocked = explicitFillChoice != false && autoReplaceLocked
                if (replaceAll) spareAccounts.clear()
                var addedCount = 0
                var skippedLocked = 0
                for (rec in records) {
                    if (findLockedMatch(rec.username, rec.cookie) != null) {
                        skippedLocked++
                        continue
                    }
                    val existing = spareAccounts[rec.id]
                    spareAccounts[rec.id] = if (existing != null) {
                        existing.copy(
                            username = rec.username.ifEmpty { existing.username },
                            password = rec.password.ifEmpty { existing.password },
                            cookie = rec.cookie.ifEmpty { existing.cookie },
                        )
                    } else {
                        rec
                    }
                    addedCount++
                }
                val autoReplaced = mutableListOf<String>()
                if ((fillEmpty || allowAutoLocked) && spareAccounts.isNotEmpty()) {
                    val waitingTargets = profiles.values
                        .filter { p ->
                            profileNeedsSpareLocked(p) &&
                                (fillEmpty || (allowAutoLocked && (p.error?.contains("bị khóa") == true || p.cookieStatus == "invalid")))
                        }
                        .sortedBy { it.slot }
                    if (waitingTargets.isNotEmpty()) {
                        val cfg = effectiveConfig()
                        val useQueue = waitingTargets.size > 1 || cfg.delayBetweenClonesSec > 0
                        for (p in waitingTargets) {
                            try {
                                val rep = assignSpareAccountToProfile(
                                    p.packageName,
                                    nowMs,
                                    useQueue = useQueue,
                                    notePrefix = "Tự thay từ Kho · ",
                                ) ?: break
                                autoReplaced.add(rep)
                            } catch (_: Exception) {
                            }
                        }
                        if (useQueue && autoReplaced.isNotEmpty()) {
                            if (cfg.delayBetweenClonesSec > 0) {
                                drainLaunchQueue(nowMs)
                            } else {
                                while (drainLaunchQueue(nowMs)) {}
                            }
                        }
                    }
                }
                saveAccounts()
                saveState()
                val emptyClones = profiles.values.count { profileNeedsSpareLocked(it) }
                val skipNote = if (skippedLocked > 0) " (bỏ qua $skippedLocked acc đang bị khóa)" else ""
                val autoNote = if (autoReplaced.isNotEmpty()) {
                    " · Tự thay & đang mở ${autoReplaced.size} tab (${autoReplaced.joinToString("; ")})"
                } else if (emptyClones > 0) {
                    " · Có $emptyClones tab trống đang chờ thay."
                } else ""
                "Đã thêm $addedCount acc vào Kho Dự Phòng$skipNote · Tổng cộng còn ${spareAccounts.size} acc$autoNote"
            }
            "check_spares" -> checkAllSpares(nowMs)
            "replace_from_spares" -> {
                val targetPkg = command.optString("package", "").trim()
                if (targetPkg.isNotEmpty()) {
                    val p = requireProfile(targetPkg)
                    val resMsg = assignSpareAccountToProfile(p.packageName, nowMs)
                        ?: throw AgentException(
                            "Kho dự phòng hiện không còn acc hợp lệ nào (còn ${spareAccounts.size} mục không khả dụng).",
                        )
                    "$resMsg và mở tab."
                } else {
                    val emptyTargets = profiles.values
                        .filter { profileNeedsSpareLocked(it) }
                        .sortedBy { it.slot }
                    if (emptyTargets.isEmpty()) {
                        val exHint = if (excludedPackages.isNotEmpty()) {
                            " (đang ẩn ${excludedPackages.size} tab đã xóa — bấm Khôi phục tab đã xóa nếu muốn dùng thêm tab)"
                        } else ""
                        throw AgentException("Không có tab clone nào đang trống, hết hạn cookie hoặc bị cách ly để thay$exHint.")
                    }
                    val cfg = effectiveConfig()
                    val useQueue = emptyTargets.size > 1 && cfg.delayBetweenClonesSec > 0
                    val done = mutableListOf<String>()
                    for (p in emptyTargets) {
                        val rep = assignSpareAccountToProfile(p.packageName, nowMs, useQueue = useQueue) ?: break
                        done.add(rep)
                    }
                    if (useQueue) {
                        drainLaunchQueue(nowMs)
                    }
                    if (done.isEmpty()) {
                        throw AgentException("Kho dự phòng đã hết tài khoản hợp lệ để thay cho ${emptyTargets.size} tab trống.")
                    }
                    "Đã thay acc dự phòng cho ${done.size}/${emptyTargets.size} tab (${done.joinToString("; ")}) · Còn ${spareAccounts.size} acc trong kho."
                }
            }
            "manage_spares" -> {
                if (command.has("enabled")) {
                    autoReplaceLocked = command.getBoolean("enabled")
                    saveState()
                    if (autoReplaceLocked) {
                        "Đã BẬT tự động lấy acc dự phòng thay ngay khi phát hiện khóa."
                    } else {
                        "Đã TẮT tự động thay acc dự phòng (chỉ cách ly & chờ thay thủ công)."
                    }
                } else if (command.optBoolean("force", false)) {
                    val count = spareAccounts.size
                    spareAccounts.clear()
                    saveAccounts()
                    saveState()
                    "Đã xóa toàn bộ $count tài khoản trong Kho Dự Phòng."
                } else {
                    val targetId = command.optString("targetId", "").trim()
                    if (targetId == "__invalid__") {
                        val invKeys = spareAccounts.entries.filter { it.value.status == "invalid" }.map { it.key }
                        for (k in invKeys) spareAccounts.remove(k)
                        saveAccounts()
                        saveState()
                        "Đã xóa ${invKeys.size} acc hết hạn khỏi Kho Dự Phòng (còn ${spareAccounts.size} acc)."
                    } else if (targetId.isNotEmpty()) {
                        val removed = spareAccounts.remove(targetId)
                            ?: throw AgentException("Không tìm thấy tài khoản trong Kho Dự Phòng.")
                        saveAccounts()
                        saveState()
                        "Đã xóa ${removed.username.ifEmpty { removed.id }} khỏi Kho Dự Phòng (còn ${spareAccounts.size} acc)."
                    } else {
                        throw AgentException("Thiếu tham số quản lý Kho Dự Phòng.")
                    }
                }
            }
            "self_update" -> {
                val updater = selfUpdater ?: throw AgentException("Thiết bị chưa hỗ trợ tự cập nhật từ xa.")
                val (msg, hook) = updater.invoke()
                postAckHook = hook
                msg
            }
            else -> throw AgentException("Lệnh không được hỗ trợ.")
        }
    }

    private fun applyCookieForProfile(p: CloneProfile, acc: AccountRecord): String {
        return try {
            val res = cookieWriter(acc)
            p.cookieStatus = res.cookieStatus
            p.sqliteStatus = "written"
            p.loginStatus = if (res.cookieStatus == "valid") "logged_in" else "unverified_ingame"
            p.loginMessage = res.message
            p.error = null
            res.message
        } catch (e: CookieInstaller.LockedAccountException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "Lỗi nạp cookie"
            if ("401" in msg) {
                p.cookieStatus = "invalid"
                p.loginStatus = "logged_out"
                p.healthState = "auth_required"
                p.healthMessage = msg
            } else {
                p.sqliteStatus = "failed"
            }
            p.loginMessage = "Lỗi SQLite: $msg"
            p.error = msg
            throw e
        }
    }

    private fun runFillLogin(pkg: String, nowMs: Long): String {
        val p = requireProfile(pkg)
        accounts[pkg]?.let { rawAcc ->
            findLockedMatch(rawAcc.username, rawAcc.cookie)?.let { locked ->
                quarantineLockedProfile(p, rawAcc, rawAcc.username, locked.reason)
                throw AgentException("Tài khoản ${locked.username.ifEmpty { p.label }} đã bị khóa (${locked.reason}) — đã đăng xuất và chặn đăng nhập lại.")
            }
        }
        val acc = effectiveAccountFor(p) ?: throw AgentException("${p.label} chưa gán tài khoản.")
        if (acc.username.isEmpty() || acc.password.isEmpty()) {
            throw AgentException("${p.label} chưa có đủ tài khoản & mật khẩu.")
        }
        rememberAccountLocked(p, acc)
        if (!android.running(pkg)) {
            openProfile(pkg, forceStop = false, nowMs = nowMs)
            Thread.sleep(3500)
        }
        val res = loginFiller?.invoke(acc) ?: LoginAutomator.fillCredentials(android, acc)
        when (res.status) {
            "locked" -> {
                val rec = quarantineLockedProfile(p, acc, acc.username, res.message)
                val who = rec.username.ifEmpty { p.label }
                val replaced = if (autoReplaceLocked) {
                    try {
                        assignSpareAccountToProfile(pkg, nowMs, notePrefix = "Acc cũ $who bị khóa · ")
                    } catch (_: Exception) {
                        null
                    }
                } else null
                return if (replaced != null) {
                    "$replaced (đã cách ly $who)."
                } else {
                    "Phát hiện tài khoản $who bị khóa (${rec.reason}) — đã đăng xuất & chuyển vào danh sách Tài khoản bị khóa."
                }
            }
            "auth_required" -> {
                p.loginStatus = "manual_verification_required"
                p.healthState = "auth_required"
                p.healthMessage = res.message
                p.loginMessage = res.message
                p.error = null
            }
            "logged_in" -> {
                p.loginStatus = "logged_in"
                p.loginMessage = res.message
                p.error = null
            }
            "submitted" -> {
                p.loginStatus = "unverified_ingame"
                p.loginMessage = res.message
                p.error = null
            }
            else -> {
                p.loginMessage = res.message
                p.error = res.message
                throw AgentException(res.message)
            }
        }
        saveState()
        return res.message
    }

    private fun canLaunch(pkg: String, h: HealthTracker, nowMs: Long, cfg: RejoinConfig): Boolean {
        if (nowMs < h.nextAllowedMs) return false
        h.lastLaunchMs?.let {
            if (nowMs - it < cfg.delayAfterLaunchSec * 1000L) return false
        }
        if (cfg.delayBetweenClonesSec > 0 && lastAnyLaunchMs != null && lastAnyLaunchPkg != pkg) {
            if (nowMs - lastAnyLaunchMs!! < cfg.delayBetweenClonesSec * 1000L) return false
        }
        return true
    }

    private fun recoverPackage(
        pkg: String,
        p: CloneProfile,
        h: HealthTracker,
        nowMs: Long,
        cfg: RejoinConfig,
        reason: String,
        forceStop: Boolean,
        leaveTap: Pair<Int, Int>? = null,
    ): Boolean {
        if (!canLaunch(pkg, h, nowMs, cfg)) return false
        val windowMs = maxOf(600_000L, cfg.maxRejoinIntervalSec * 2000L)
        while (h.attempts.isNotEmpty() && nowMs - h.attempts.first() > windowMs) {
            h.attempts.removeFirst()
        }
        if (cfg.retryAttempts > 0 && h.attempts.size >= cfg.retryAttempts) {
            p.healthState = "paused_retries"
            p.healthMessage = "Đã đạt giới hạn ${cfg.retryAttempts} lần thử lại; tạm nghỉ để tránh lặp mở vô hạn."
            p.error = p.healthMessage
            h.nextAllowedMs = h.attempts.first() + maxOf(600_000L, cfg.maxRejoinIntervalSec * 1000L)
            return false
        }
        h.healthySinceMs = null
        h.attempts.addLast(nowMs)
        val step = minOf(h.attempts.size - 1, 10)
        val backoffMs = cfg.backoffSec * 1000L * (1L shl step)
        val waitMs = minOf(cfg.maxRejoinIntervalSec * 1000L, backoffMs)
        h.nextAllowedMs = nowMs + maxOf(waitMs, cfg.delayAfterLaunchSec * 1000L)
        h.windowClosedSinceMs = null
        h.disconnectSinceMs = null
        h.socketLostSinceMs = null
        h.missing = 0
        val target = resolveEffectiveTarget(p, cfg, nowMs)
        return try {
            launchPackage(pkg, target.placeId, target.jobId, forceStop, leaveTap)
            p.lastTargetKey = target.rawKey
            h.lastLaunchMs = nowMs
            lastAnyLaunchMs = nowMs
            lastAnyLaunchPkg = pkg
            p.retryCount = h.attempts.size
            p.lastRejoinAt = System.currentTimeMillis()
            p.healthState = "booting"
            p.healthMessage = reason
            p.error = null
            true
        } catch (e: Exception) {
            p.error = e.message
            p.healthMessage = e.message
            false
        }
    }

    private data class CycleSnapshot(
        val tasksText: String?,
        val windowsText: String?,
        val surfacesText: String?,
        val uiXml: String?,
        val accessibilityMap: Map<String, List<String>>?,
        val rssMap: Map<String, Int>,
        val screenFrame: ScreenFrame? = null,
    )

    private fun captureSnapshot(
        nowMs: Long,
        cfg: RejoinConfig,
        targetPkgs: Collection<String> = profiles.keys,
        peersMap: Map<String, Set<UdpPeer>> = emptyMap(),
    ): CycleSnapshot {
        val tasksText = try { android.tasks() } catch (_: Exception) { "" }
        if (shouldYieldForCommand()) return CycleSnapshot(tasksText, "", "", null, null, emptyMap())
        val windowsText = try { android.windows() } catch (_: Exception) { "" }
        if (shouldYieldForCommand()) return CycleSnapshot(tasksText, windowsText, "", null, null, emptyMap())
        val surfacesText = try { android.surfaces() } catch (_: Exception) { "" }
        val accMap = android.accessibilityTexts()
        val rssMap = if (cfg.maxRamMb > 0 && targetPkgs.isNotEmpty() && !shouldYieldForCommand()) {
            try { android.processRssMb(targetPkgs) } catch (_: Exception) { emptyMap() }
        } else {
            emptyMap()
        }
        val needScreenCheck = cfg.detectDisconnectUi && !shouldYieldForCommand() && targetPkgs.any { pkg ->
            val h = health[pkg]
            val inBoot = h?.lastLaunchMs != null && nowMs - h.lastLaunchMs!! < cfg.bootGraceSec * 1000L
            if (inBoot) return@any false
            val peers = if (peersMap.containsKey(pkg)) peersMap[pkg] else try { android.udpPeers(pkg) } catch (_: Exception) { null }
            val inGame = peers != null && peers.isNotEmpty()
            !inGame && android.findAccessibilityLeaveTap(pkg) == null
        }
        val screenFrame = if (needScreenCheck) {
            try { android.captureScreenRgba() } catch (_: Exception) { null }
        } else {
            null
        }
        // Never run blocking `uiautomator dump` inside the periodic watchdog loop;
        // UI Disconnect/CAPTCHA text reads use AccessibilityService + targeted ScreenFrame modal inspection for offline windows.
        return CycleSnapshot(tasksText, windowsText, surfacesText, null, accMap, rssMap, screenFrame)
    }

    private fun scheduleRecoveryStateLocked(
        pkg: String,
        p: CloneProfile,
        h: HealthTracker,
        nowMs: Long,
        cfg: RejoinConfig,
        reason: String,
        forceStop: Boolean,
        epoch: Long,
        fromQueue: Boolean,
        leaveTap: Pair<Int, Int>? = null,
    ): DeferredLaunch? {
        if (!canLaunch(pkg, h, nowMs, cfg)) return null
        val windowMs = maxOf(600_000L, cfg.maxRejoinIntervalSec * 2000L)
        while (h.attempts.isNotEmpty() && nowMs - h.attempts.first() > windowMs) {
            h.attempts.removeFirst()
        }
        if (cfg.retryAttempts > 0 && h.attempts.size >= cfg.retryAttempts) {
            p.healthState = "paused_retries"
            p.healthMessage = "Đã đạt giới hạn ${cfg.retryAttempts} lần thử lại; tạm nghỉ để tránh lặp mở vô hạn."
            p.error = p.healthMessage
            h.nextAllowedMs = h.attempts.first() + maxOf(600_000L, cfg.maxRejoinIntervalSec * 1000L)
            return null
        }
        h.healthySinceMs = null
        h.attempts.addLast(nowMs)
        val step = minOf(h.attempts.size - 1, 10)
        val backoffMs = cfg.backoffSec * 1000L * (1L shl step)
        val waitMs = minOf(cfg.maxRejoinIntervalSec * 1000L, backoffMs)
        h.nextAllowedMs = nowMs + maxOf(waitMs, cfg.delayAfterLaunchSec * 1000L)
        h.windowClosedSinceMs = null
        h.disconnectSinceMs = null
        h.socketLostSinceMs = null
        h.missing = 0
        val raw = rawTarget(p, cfg)
        h.lastLaunchMs = nowMs
        lastAnyLaunchMs = nowMs
        lastAnyLaunchPkg = pkg
        p.retryCount = h.attempts.size
        p.lastRejoinAt = System.currentTimeMillis()
        p.healthState = "booting"
        p.healthMessage = reason
        p.error = null
        return DeferredLaunch(pkg, raw.placeId, raw.jobId, forceStop, reason, epoch, fromQueue, leaveTap, rawKey = raw.rawKey)
    }

    private fun pickReadyQueuedLaunchLocked(nowMs: Long, cfg: RejoinConfig, epoch: Long): DeferredLaunch? {
        if (launchQueue.isEmpty()) return null
        repeat(launchQueue.size) {
            val item = launchQueue.first()
            val h = health.getOrPut(item.packageName) { HealthTracker() }
            if (nowMs >= item.earliestMs && canLaunch(item.packageName, h, nowMs, cfg)) {
                launchQueue.removeFirst()
                val p = profiles[item.packageName]
                if (p != null) {
                    val launchMsg = when {
                        item.skipIfInGame -> p.healthMessage ?: "Đang kiểm tra vào server game."
                        item.leaveTap != null -> "Đang bấm Leave và join lại game."
                        effectiveAccountFor(p) == null -> "Đang mở Roblox để đăng nhập tài khoản mới."
                        else -> "Đang khởi chạy vào game."
                    }
                    p.enabled = true
                    p.error = null
                    if (!item.skipIfInGame) {
                        p.healthState = "booting"
                        p.healthMessage = launchMsg
                    }
                    val raw = if (!item.skipIfInGame && effectiveAccountFor(p) == null) {
                        ResolvedTarget("", "", "")
                    } else {
                        rawTarget(p, cfg)
                    }
                    if (!item.skipIfInGame) {
                        h.lastLaunchMs = nowMs
                        lastAnyLaunchMs = nowMs
                        lastAnyLaunchPkg = item.packageName
                        p.lastRejoinAt = System.currentTimeMillis()
                    }
                    saveState()
                    return DeferredLaunch(
                        item.packageName,
                        raw.placeId,
                        raw.jobId,
                        item.forceStop,
                        launchMsg,
                        epoch,
                        fromQueue = true,
                        leaveTap = item.leaveTap,
                        rawKey = raw.rawKey,
                        skipIfInGame = item.skipIfInGame,
                    )
                }
                return null
            }
            launchQueue.addLast(launchQueue.removeFirst())
        }
        return null
    }

    private fun executeDeferredLaunch(launch: DeferredLaunch, stateLock: Any, launchLock: Any) {
        synchronized(launchLock) {
            val cookies: List<String>
            synchronized(stateLock) {
                if (launch.epoch != launchEpoch.get()) return
                val p = profiles[launch.pkg] ?: return
                if (!p.enabled || !p.autoReopen) return
                if (!launch.fromQueue && !watch) return
                cookies = orderedCookiesForShare(launch.pkg)
            }
            if (launch.skipIfInGame) {
                if (!android.running(launch.pkg)) return
                val peers = try { android.udpPeers(launch.pkg) } catch (_: Exception) { null }
                if (!peers.isNullOrEmpty()) {
                    synchronized(stateLock) {
                        profiles[launch.pkg]?.let { p ->
                            p.healthState = "running"
                            p.healthMessage = "Đang online trong game (${peers.size} kết nối server)."
                            p.loginStatus = "logged_in"
                            p.error = null
                            saveState()
                        }
                    }
                    return
                }
                val accTexts = try { android.accessibilityTexts() } catch (_: Exception) { null }
                if (accTexts != null) {
                    val ui = AndroidInspector.inspectUiTexts(accTexts[launch.pkg].orEmpty(), accTexts["android"].orEmpty())
                    if (ui == "locked") {
                        val reason = AndroidInspector.detectLockedReason(accTexts[launch.pkg].orEmpty())
                            ?: "Phát hiện màn hình tài khoản bị khóa."
                        val acc = synchronized(stateLock) { profiles[launch.pkg]?.let { effectiveAccountFor(it) } }
                        synchronized(stateLock) {
                            profiles[launch.pkg]?.let { quarantineLockedStateOnlyLocked(it, acc, it.username, reason) }
                        }
                        executeQuarantineDeviceLogout(launch.pkg)
                        return
                    }
                    if (ui == "auth_required") {
                        synchronized(stateLock) {
                            profiles[launch.pkg]?.let { p ->
                                health.getOrPut(launch.pkg) { HealthTracker() }.authPaused = true
                                p.healthState = "auth_required"
                                p.loginStatus = "logged_out"
                                p.healthMessage = "Clone chưa đăng nhập / yêu cầu xác minh — tạm dừng join server."
                                saveState()
                            }
                        }
                        return
                    }
                }
            }
            val resolved = resolveShareTarget(launch.placeId, launch.jobId, cookies)
            try {
                launchPackage(launch.pkg, resolved.placeId, resolved.jobId, launch.forceStop, launch.leaveTap)
                synchronized(stateLock) {
                    val p = profiles[launch.pkg] ?: return@synchronized
                    val doneNow = System.currentTimeMillis()
                    if (launch.fromQueue && !launch.skipIfInGame) {
                        health[launch.pkg] = HealthTracker(lastCheckMs = doneNow, lastLaunchMs = doneNow)
                    } else {
                        health.getOrPut(launch.pkg) { HealthTracker() }.lastLaunchMs = doneNow
                    }
                    lastAnyLaunchMs = doneNow
                    lastAnyLaunchPkg = launch.pkg
                    p.lastRejoinAt = doneNow
                    p.lastTargetKey = resolved.rawKey.ifEmpty { launch.rawKey }
                    p.error = null
                    if (!launch.skipIfInGame && launch.fromQueue && launch.forceStop &&
                        (resolved.placeId.isNotEmpty() || resolved.jobId.isNotEmpty()) &&
                        effectiveAccountFor(p)?.cookie?.isNotEmpty() == true
                    ) {
                        enqueueLaunch(launch.pkg, forceStop = false, earliestMs = doneNow + 14_000L, skipIfInGame = true)
                    }
                    saveState()
                }
            } catch (e: Exception) {
                synchronized(stateLock) {
                    profiles[launch.pkg]?.apply {
                        error = e.message
                        healthMessage = e.message
                    }
                    saveState()
                }
            }
        }
    }

    private fun checkRunningHealth(
        pkg: String,
        p: CloneProfile,
        h: HealthTracker,
        nowMs: Long,
        cfg: RejoinConfig,
        snap: CycleSnapshot,
        prefetchedPeers: Set<UdpPeer>? = null,
        usePrefetchedPeers: Boolean = false,
        onDeferRecovery: ((DeferredLaunch) -> Unit)? = null,
        onDeferQuarantine: ((PendingQuarantine) -> Unit)? = null,
        epoch: Long = 0L,
    ) {
        fun triggerRecovery(reason: String, forceStop: Boolean, leaveTap: Pair<Int, Int>? = null) {
            if (onDeferRecovery != null) {
                scheduleRecoveryStateLocked(pkg, p, h, nowMs, cfg, reason, forceStop, epoch, fromQueue = false, leaveTap = leaveTap)
                    ?.let(onDeferRecovery)
            } else {
                recoverPackage(pkg, p, h, nowMs, cfg, reason, forceStop, leaveTap)
            }
        }

        val inBootGrace = h.lastLaunchMs != null && nowMs - h.lastLaunchMs!! < cfg.bootGraceSec * 1000L
        val tid = AndroidInspector.parseTasks(snap.tasksText)[pkg]
        val bounds = tid?.let { AndroidInspector.taskBounds(snap.tasksText, it).first }

        val fastState = AndroidInspector.inspectActivityAuthOrAnr(snap.tasksText, snap.windowsText, pkg)
        val uiState = when {
            snap.accessibilityMap != null -> {
                val pkgTexts = snap.accessibilityMap[pkg].orEmpty()
                val sysTexts = snap.accessibilityMap["android"].orEmpty()
                AndroidInspector.inspectUiTexts(pkgTexts, sysTexts)
            }
            !snap.uiXml.isNullOrEmpty() -> AndroidInspector.inspectUiXml(snap.uiXml, pkg, bounds)
            else -> "unknown"
        }

        if (fastState == "locked" || uiState == "locked") {
            val pkgTexts = snap.accessibilityMap?.get(pkg).orEmpty()
            val reason = AndroidInspector.detectLockedReason(pkgTexts)
                ?: "Phát hiện màn hình tài khoản bị khóa / đình chỉ trên Roblox."
            val curAcc = effectiveAccountFor(p)
            if (onDeferQuarantine != null) {
                quarantineLockedStateOnlyLocked(p, curAcc, p.username, reason)
                onDeferQuarantine(PendingQuarantine(pkg))
            } else {
                quarantineLockedProfile(p, curAcc, p.username, reason)
            }
            return
        }

        if (fastState == "auth_required" || uiState == "auth_required") {
            h.authPaused = true
            h.healthySinceMs = null
            val pkgUiLower = snap.accessibilityMap?.get(pkg).orEmpty().joinToString(" | ").lowercase()
            val isChallenge = fastState == "auth_required" || listOf(
                "arkose", "captcha", "verify you are human", "two-step", "2-step",
                "verification", "authenticator", "xác minh",
            ).any { it in pkgUiLower }
            p.loginStatus = if (isChallenge) "manual_verification_required" else "logged_out"
            p.healthState = "auth_required"
            p.healthMessage = if (isChallenge) {
                "Phát hiện CAPTCHA hoặc xác minh 2 bước — tạm dừng tự rejoin để bạn xác minh thủ công."
            } else {
                "Phát hiện màn hình Đăng nhập — hãy bấm Nạp CK & Mở để đăng nhập lại."
            }
            return
        }

        if (inBootGrace) {
            h.windowClosedSinceMs = null
            h.disconnectSinceMs = null
            h.highRamHits = 0
            p.healthState = "booting"
            p.healthMessage = "Đang trong thời gian chờ khởi động game (Boot grace)."
            return
        }

        val ramMb = snap.rssMap[pkg]
        if (cfg.maxRamMb > 0 && ramMb != null && ramMb >= cfg.maxRamMb) {
            h.highRamHits += 1
            if (h.highRamHits >= 2) {
                h.highRamHits = 0
                triggerRecovery(
                    "RAM của ${p.label} đạt $ramMb MB (vượt ngưỡng ${cfg.maxRamMb} MB); đang khởi động lại tab.",
                    forceStop = true,
                )
                return
            }
        } else {
            h.highRamHits = 0
        }

        if (uiState == "teleporting" && cfg.teleportDetection) {
            h.teleportAtMs = nowMs
            h.disconnectSinceMs = null
            p.healthState = "teleporting"
            p.healthMessage = "Phát hiện đang dịch chuyển server (Teleport grace)."
        }

        val peers = if (usePrefetchedPeers) {
            prefetchedPeers
        } else if (cfg.teleportDetection || cfg.networkTimeoutSec > 0 || cfg.detectDisconnectUi) {
            try { android.udpPeers(pkg) } catch (_: Exception) { null }
        } else null

        if (peers != null) {
            if (peers.isNotEmpty() && h.lastPeers.isNotEmpty() && peers != h.lastPeers && cfg.teleportDetection) {
                h.teleportAtMs = nowMs
                h.disconnectSinceMs = null
                p.healthState = "teleporting"
                p.healthMessage = "Phát hiện chuyển kết nối server UDP (Teleport grace)."
            }
            if (peers.isNotEmpty()) {
                h.lastPeers.clear()
                h.lastPeers.addAll(peers)
                h.socketLostSinceMs = null
                h.leaveAttempts = 0
            } else if (cfg.networkTimeoutSec > 0 && (h.lastPeers.isNotEmpty() || h.lastLaunchMs != null)) {
                val inTpGrace = cfg.teleportDetection && h.teleportAtMs != null && nowMs - h.teleportAtMs!! < cfg.teleportGraceSec * 1000L
                if (!inTpGrace) {
                    if (h.socketLostSinceMs == null) h.socketLostSinceMs = nowMs
                    else if (nowMs - h.socketLostSinceMs!! >= cfg.networkTimeoutSec * 1000L) {
                        p.healthState = "disconnected"
                        h.leaveAttempts += 1
                        if (h.leaveAttempts == 1) {
                            triggerRecovery("Mất kết nối mạng UDP quá thời gian chờ; đang join lại (không tắt app).", forceStop = false)
                        } else {
                            triggerRecovery("Mất kết nối mạng UDP lặp lại; đang khởi động lại tab.", forceStop = true)
                        }
                        return
                    }
                }
            }
        }

        val inGame = peers != null && peers.isNotEmpty()
        val leaveTap = if (cfg.detectDisconnectUi && !inGame) {
            android.findAccessibilityLeaveTap(pkg) ?: detectVisualLeaveTap(pkg, snap.tasksText, snap.windowsText, snap.screenFrame)
        } else null

        val effectiveDisconnect = fastState == "disconnected" || uiState == "disconnected" || leaveTap != null
        if (cfg.detectDisconnectUi && effectiveDisconnect) {
            val inTpGrace = cfg.teleportDetection && h.teleportAtMs != null && nowMs - h.teleportAtMs!! < cfg.teleportGraceSec * 1000L
            if (inTpGrace) {
                h.disconnectSinceMs = null
                p.healthState = "teleporting"
                p.healthMessage = "Bỏ qua ngắt kết nối ngắn trong thời gian Teleport grace."
            } else {
                if (h.disconnectSinceMs == null) h.disconnectSinceMs = nowMs
                p.healthState = "disconnected"
                p.healthMessage = if (leaveTap != null) {
                    "Phát hiện bị kick / bảng lỗi có nút Leave; đang chờ xác nhận để Leave & join lại."
                } else {
                    "Phát hiện màn hình mất kết nối; đang chờ xác nhận."
                }
                if (nowMs - h.disconnectSinceMs!! >= cfg.disconnectConfirmSec * 1000L) {
                    h.leaveAttempts += 1
                    if (leaveTap != null && h.leaveAttempts <= 2) {
                        triggerRecovery("Đã phát hiện chữ Leave; bấm Leave để join lại (không tắt app).", forceStop = false, leaveTap = leaveTap)
                    } else if (uiState == "disconnected" && h.leaveAttempts == 1) {
                        triggerRecovery("Xác nhận mất kết nối; đang join lại game (giữ app).", forceStop = false)
                    } else {
                        triggerRecovery("Xác nhận mất kết nối; đang khởi động lại tab.", forceStop = true)
                    }
                    return
                }
            }
        } else {
            h.disconnectSinceMs = null
        }

        if (cfg.rejoinOnCrash) {
            val checks = android.windowChecks(pkg, snap.uiXml, snap.tasksText, snap.windowsText, snap.surfacesText)
            val (closed, readable) = checks.evaluate()
            if (!readable) {
                h.windowClosedSinceMs = null
            } else if (closed) {
                if (h.windowClosedSinceMs == null) h.windowClosedSinceMs = nowMs
                p.healthState = "window_closed"
                p.healthMessage = "Cửa sổ game chưa hiển thị (4 lớp xác nhận)."
                if (nowMs - h.windowClosedSinceMs!! >= cfg.windowGraceSec * 1000L) {
                    val liveMin = !peers.isNullOrEmpty() && cfg.networkTimeoutSec > 0
                    val reason = if (liveMin) "Cửa sổ bị thu nhỏ với kết nối sống; đang mở lại." else "Cửa sổ game bị đóng quá Window grace; đang rejoin."
                    triggerRecovery(reason, forceStop = !liveMin)
                    return
                }
            } else {
                h.windowClosedSinceMs = null
            }
        }

        h.healthySinceMs = h.healthySinceMs ?: nowMs
        if (p.healthState !in setOf("teleporting", "disconnected", "window_closed")) {
            p.healthState = "running"
            p.healthMessage = when {
                peers != null && peers.isNotEmpty() -> "Đang online trong game (${peers.size} kết nối server)."
                peers != null -> "Đang ở sảnh / chờ kết nối server."
                else -> "Đang hoạt động bình thường."
            }
        }
        if (nowMs - h.healthySinceMs!! >= 60_000L) {
            h.attempts.clear()
            p.retryCount = 0
            p.error = null
        }
    }

    fun runWatchdogNonBlocking(nowMs: Long = System.currentTimeMillis(), stateLock: Any, launchLock: Any) {
        val queuedLaunch: DeferredLaunch?
        val plan: Pair<RejoinConfig, List<String>>?
        val epoch: Long
        synchronized(stateLock) {
            if (shouldYieldForCommand()) return
            epoch = launchEpoch.get()
            val cfg = effectiveConfig()
            queuedLaunch = pickReadyQueuedLaunchLocked(nowMs, cfg, epoch)
            if (queuedLaunch == null && watch && cfg.enabled) {
                val due = profiles.values
                    .sortedBy { it.slot }
                    .filter { p ->
                        if (!p.enabled || !p.autoReopen) return@filter false
                        if (launchQueue.any { it.packageName == p.packageName }) return@filter false
                        val h = health.getOrPut(p.packageName) { HealthTracker() }
                        if (h.authPaused) {
                            p.healthState = "auth_required"
                            return@filter false
                        }
                        h.lastCheckMs == null || nowMs - h.lastCheckMs!! >= cfg.checkIntervalSec * 1000L
                    }
                    .map { it.packageName }
                plan = if (due.isEmpty()) null else cfg to due
            } else {
                plan = null
            }
        }

        if (queuedLaunch != null) {
            executeDeferredLaunch(queuedLaunch, stateLock, launchLock)
            return
        }
        if (plan == null || shouldYieldForCommand()) return

        val (cfg, duePkgs) = plan
        val runningMap = try {
            android.runningStates(duePkgs)
        } catch (_: Exception) {
            duePkgs.associateWith { android.running(it) }
        }
        if (shouldYieldForCommand()) return

        val runningPkgs = duePkgs.filter { runningMap[it] == true }
        var snap: CycleSnapshot? = null
        var udpPeersMap: Map<String, Set<UdpPeer>> = emptyMap()
        if (runningPkgs.isNotEmpty()) {
            if (cfg.teleportDetection || cfg.networkTimeoutSec > 0 || cfg.detectDisconnectUi) {
                udpPeersMap = try { android.allUdpPeers(runningPkgs) } catch (_: Exception) { emptyMap() }
                if (shouldYieldForCommand()) return
            }
            snap = captureSnapshot(nowMs, cfg, runningPkgs, udpPeersMap)
            if (shouldYieldForCommand()) return
        }
        if (shouldYieldForCommand()) return

        var pendingRecovery: DeferredLaunch? = null
        val pendingQuarantines = mutableListOf<PendingQuarantine>()
        synchronized(stateLock) {
            if (shouldYieldForCommand() || !watch || launchEpoch.get() != epoch) return
            val liveCfg = effectiveConfig()
            if (!liveCfg.enabled) return
            for (pkg in duePkgs) {
                val p = profiles[pkg] ?: continue
                if (!p.enabled || !p.autoReopen) continue
                if (launchQueue.any { it.packageName == pkg }) continue
                val h = health.getOrPut(pkg) { HealthTracker() }
                if (h.authPaused) {
                    p.healthState = "auth_required"
                    continue
                }
                h.lastCheckMs = nowMs
                if (runningMap[pkg] == true && snap != null) {
                    checkRunningHealth(
                        pkg, p, h, nowMs, liveCfg, snap,
                        prefetchedPeers = udpPeersMap[pkg],
                        usePrefetchedPeers = true,
                        onDeferRecovery = { deferred ->
                            if (pendingRecovery == null) pendingRecovery = deferred
                        },
                        onDeferQuarantine = { pq ->
                            pendingQuarantines.add(pq)
                        },
                        epoch = epoch,
                    )
                    continue
                }
                h.healthySinceMs = null
                h.windowClosedSinceMs = null
                h.disconnectSinceMs = null
                h.socketLostSinceMs = null
                h.highRamHits = 0
                h.missing += 1
                if (p.healthState != "paused_retries" || nowMs >= h.nextAllowedMs) {
                    p.healthState = if (h.missing >= 2) "crashed" else "stopped"
                }
                if (!liveCfg.rejoinOnCrash || h.missing < 2) continue
                if (pendingRecovery == null) {
                    pendingRecovery = scheduleRecoveryStateLocked(
                        pkg, p, h, nowMs, liveCfg,
                        "Tiến trình bị đóng; đang tự mở lại.",
                        forceStop = false,
                        epoch = epoch,
                        fromQueue = false,
                    )
                }
            }
        }

        if (pendingQuarantines.isNotEmpty()) {
            synchronized(launchLock) {
                for (pq in pendingQuarantines) {
                    executeQuarantineDeviceLogout(pq.pkg)
                    val shouldAuto = synchronized(stateLock) {
                        autoReplaceLocked && spareAccounts.isNotEmpty()
                    }
                    if (shouldAuto && !shouldYieldForCommand()) {
                        try {
                            assignSpareAccountToProfile(
                                pkg = pq.pkg,
                                nowMs = System.currentTimeMillis(),
                                stateLock = stateLock,
                                notePrefix = "Tự thay sau khóa · ",
                            )
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        val toLaunch = pendingRecovery
        if (toLaunch != null && !shouldYieldForCommand()) {
            executeDeferredLaunch(toLaunch, stateLock, launchLock)
        }
    }

    fun watchdog(nowMs: Long = System.currentTimeMillis()) {
        drainLaunchQueue(nowMs)
        val cfg = effectiveConfig()
        if (!watch || !cfg.enabled) return
        var snap: CycleSnapshot? = null
        for (p in profiles.values.sortedBy { it.slot }) {
            if (shouldYieldForCommand()) return
            val pkg = p.packageName
            if (!p.enabled || !p.autoReopen) continue
            if (launchQueue.any { it.packageName == pkg }) continue
            val h = health.getOrPut(pkg) { HealthTracker() }
            if (h.authPaused) {
                p.healthState = "auth_required"
                continue
            }
            if (h.lastCheckMs != null && nowMs - h.lastCheckMs!! < cfg.checkIntervalSec * 1000L) continue
            h.lastCheckMs = nowMs

            if (android.running(pkg)) {
                h.missing = 0
                if (snap == null) snap = captureSnapshot(nowMs, cfg)
                checkRunningHealth(pkg, p, h, nowMs, cfg, snap)
                if (p.error?.contains("bị khóa") == true && autoReplaceLocked && spareAccounts.isNotEmpty()) {
                    try {
                        assignSpareAccountToProfile(pkg, nowMs, notePrefix = "Tự thay sau khóa · ")
                    } catch (_: Exception) {
                    }
                }
                continue
            }

            h.healthySinceMs = null
            h.windowClosedSinceMs = null
            h.disconnectSinceMs = null
            h.socketLostSinceMs = null
            h.highRamHits = 0
            h.missing += 1
            if (p.healthState != "paused_retries" || nowMs >= h.nextAllowedMs) {
                p.healthState = if (h.missing >= 2) "crashed" else "stopped"
            }
            if (!cfg.rejoinOnCrash || h.missing < 2) continue
            recoverPackage(pkg, p, h, nowMs, cfg, "Tiến trình bị đóng; đang tự mở lại.", forceStop = false)
        }
    }

    fun collectTelemetryInputs(pkgs: Collection<String>, includeDiag: Boolean = false): TelemetryInputs {
        val runningMap = if (pkgs.isEmpty()) {
            emptyMap()
        } else {
            try { android.runningStates(pkgs) } catch (_: Exception) { pkgs.associateWith { android.running(it) } }
        }
        val alivePkgs = pkgs.filter { runningMap[it] == true }
        val tasks = if (alivePkgs.isNotEmpty()) {
            try { AndroidInspector.parseTasks(android.tasks()) } catch (_: Exception) { emptyMap() }
        } else {
            emptyMap()
        }
        val rssMap = if (alivePkgs.isNotEmpty()) {
            try { android.processRssMb(alivePkgs) } catch (_: Exception) { emptyMap() }
        } else {
            emptyMap()
        }
        val peersMap = if (alivePkgs.isNotEmpty()) {
            try { android.allUdpPeers(alivePkgs) } catch (_: Exception) { emptyMap() }
        } else {
            emptyMap()
        }
        val inGameOnlineMap = pkgs.associateWith { (peersMap[it]?.isNotEmpty()) == true }
        val memInfo = try { android.memoryInfo() } catch (_: Exception) { null }
        val devInfo = android.deviceInfo()
        val freeform = android.freeformSupported()
        val accEnabled = android.isAccessibilityEnabled()
        val cookieDbPresence = try { android.quickCookieDbPresence(pkgs) } catch (_: Exception) { emptyMap() }
        val accTexts = if (alivePkgs.isNotEmpty() && accEnabled) android.accessibilityTexts() else null
        val diag = if (includeDiag) android.collectDiagnostics(pkgs) else null
        return TelemetryInputs(tasks, rssMap, runningMap, inGameOnlineMap, memInfo, devInfo, freeform, accEnabled, diag, cookieDbPresence, accTexts)
    }

    fun buildTelemetryFromInputs(inputs: TelemetryInputs, includeDiag: Boolean = false): JSONObject {
        val profJson = JSONObject()
        for ((pkg, p) in profiles) {
            val isRunning = inputs.runningMap[pkg] == true
            val inGameOnline = isRunning && (inputs.inGameOnlineMap[pkg] == true)
            if (inputs.cookieDbPresence[pkg] == false) {
                p.sqliteStatus = "none"
                p.loginStatus = "logged_out"
            } else if (inGameOnline) {
                p.loginStatus = "logged_in"
            } else if (isRunning && inputs.accTexts != null) {
                val pkgTexts = inputs.accTexts[pkg].orEmpty()
                val ui = AndroidInspector.inspectUiTexts(pkgTexts, inputs.accTexts["android"].orEmpty())
                if (ui == "locked") {
                    p.loginStatus = "locked"
                } else if (ui == "auth_required") {
                    val lower = pkgTexts.joinToString(" | ").lowercase()
                    val isChallenge = listOf("arkose", "captcha", "verify you are human", "two-step", "2-step", "verification", "xác minh").any { it in lower }
                    p.loginStatus = if (isChallenge) "manual_verification_required" else "logged_out"
                }
            }
            val acc = effectiveAccountFor(p)
            val queuedNow = launchQueue.any { it.packageName == pkg }
            val item = p.toStateJson().apply {
                put("running", isRunning)
                put("inGameOnline", inGameOnline)
                put("hasAccount", acc != null)
                put("hasPassword", acc?.password?.isNotEmpty() == true)
                put("hasCookie", acc?.cookie?.isNotEmpty() == true)
                put("appStatus", if (isRunning) "running" else "stopped")
                if (!has("healthState")) {
                    put("healthState", if (isRunning) "running" else "stopped")
                } else if (!isRunning && !queuedNow && optString("healthState") in setOf("booting", "running", "teleporting")) {
                    put("healthState", "stopped")
                    if (p.error.isNullOrEmpty()) put("healthMessage", "Đã tắt.")
                } else if (isRunning && inGameOnline && optString("healthState") == "booting") {
                    put("healthState", "running")
                    put("healthMessage", "Đang online trong game.")
                }
                inputs.tasks[pkg]?.let { put("taskId", it) }
                if (isRunning) inputs.rssMap[pkg]?.let { put("ramMb", it) }
            }
            profJson.put(ConfigLimits.sha256Prefix16(pkg), item)
        }
        val (model, androidVer) = inputs.deviceInfo
        val (buildCode, appVer) = appVersionInfo()
        return JSONObject().apply {
            put("lastSeen", System.currentTimeMillis())
            put("model", model)
            put("android", androidVer)
            put("appVersion", appVer)
            put("buildCode", buildCode)
            put("watch", watch)
            put("streamConnected", streamConnected)
            put("excludedCount", excludedPackages.size)
            put("accessibilityEnabled", inputs.accessibilityEnabled)
            inputs.memInfo?.let { put("memory", it.toJson()) }
            if (optFpsCap > 0 || optLowGraphics || optUpdatedAt != null) {
                put("optimization", JSONObject().apply {
                    put("fpsCap", optFpsCap)
                    put("lowGraphics", optLowGraphics)
                    optUpdatedAt?.let { put("updatedAt", it) }
                })
            }
            put("rejoinConfig", effectiveConfig().toJson())
            put("profiles", profJson)
            put(
                "lockedAccounts",
                JSONArray().apply {
                    lockedAccounts.values.sortedByDescending { it.detectedAt }.forEach { put(it.toJson(includeHash = false)) }
                },
            )
            put("autoReplaceLocked", autoReplaceLocked)
            put(
                "spareAccounts",
                JSONArray().apply {
                    spareAccounts.values.forEach { put(it.toJson(includeSecrets = false)) }
                },
            )
            grid?.let { put("grid", it.toJson()) }
            put("freeform", inputs.freeform)
            put("publicKey", crypto.publicJwk())
            if (includeDiag) {
                inputs.diag?.let { put("windowDiag", it) }
            }
        }
    }

    fun buildTelemetry(includeDiag: Boolean = false): JSONObject {
        val inputs = collectTelemetryInputs(profiles.keys.toList(), includeDiag)
        return buildTelemetryFromInputs(inputs, includeDiag)
    }

    fun processCommand(firebase: FirebaseRestClient, command: JSONObject) {
        val id = command.optString("id", "")
        if (!ConfigLimits.UUID_REGEX.matches(id)) throw AgentException("Mã lệnh không hợp lệ.")
        val existing = journal[id]
        var result: JSONObject
        if (existing != null) {
            result = if (existing.optString("status") == "running") {
                JSONObject(existing.toString()).apply {
                    put("status", "failed")
                    put("message", "Agent đã dừng giữa lệnh; kiểm tra máy trước khi gửi lại.")
                    put("finishedAt", System.currentTimeMillis())
                }
            } else {
                existing
            }
        } else {
            val action = command.optString("action", "")
            val createdAt = command.getLong("createdAt")
            result = JSONObject().apply {
                put("id", id)
                put("action", action)
                put("createdAt", createdAt)
                put("status", "running")
            }
            journal[id] = result
            saveJournal()
            if (command.optLong("expiresAt", 0) < System.currentTimeMillis()) {
                result = JSONObject(result.toString()).apply {
                    put("status", "failed")
                    put("message", "Lệnh đã hết hạn trước khi máy nhận.")
                    put("finishedAt", System.currentTimeMillis())
                }
            } else {
                if (action !in FAST_ACK_ACTIONS) {
                    firebase.device("results/$id", "PUT", result)
                }
                result = try {
                    val msg = execute(command)
                    JSONObject(result.toString()).apply {
                        put("status", "succeeded")
                        put("message", msg.take(3000))
                        put("finishedAt", System.currentTimeMillis())
                    }
                } catch (e: Exception) {
                    val msg = (e.message ?: e.javaClass.simpleName).take(3000)
                    JSONObject(result.toString()).apply {
                        put("status", "failed")
                        put("message", msg)
                        put("finishedAt", System.currentTimeMillis())
                    }
                }
            }
        }
        journal[id] = result
        saveJournal()
        firebase.device("results/$id", "PUT", result)
        firebase.device("inbox/$id", "DELETE")
        val hook = postAckHook
        postAckHook = null
        hook?.invoke()
    }
}
