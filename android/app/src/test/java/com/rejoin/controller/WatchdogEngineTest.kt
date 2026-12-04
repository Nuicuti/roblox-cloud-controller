package com.rejoin.controller

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.math.BigInteger
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

class WatchdogEngineTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeAndroid : AndroidDevice {
        val opened = mutableListOf<Triple<String, String, String>>()
        val closed = mutableListOf<String>()
        var runningMap = mutableMapOf<String, Boolean>()
        var tasksOut = "ACTIVITY MANAGER ACTIVITIES\n"
        var windowsOut = "WINDOW MANAGER WINDOWS\n  Window #1 Window{1 u0 com.android.launcher/Home}\n"
        var surfacesOut = "SurfaceFlinger\nStatusBar#0\n"
        var uiXmlOut = """<hierarchy><node package="com.android.launcher" text="Home" /></hierarchy>"""
        var accMap: Map<String, List<String>>? = null
        var peersOut: Set<UdpPeer>? = emptySet()

        override fun packages() = listOf("com.roblox.client", "free.nokaA", "free.nokaB", "free.nokaC", "free.nokaD", "free.nokaE", "free.nokaF")
        override fun running(pkg: String) = runningMap[pkg] ?: false
        override fun tasks() = tasksOut
        override fun windows() = windowsOut
        override fun surfaces() = surfacesOut
        override fun uiTreeXml() = uiXmlOut
        override fun accessibilityTexts() = accMap
        override fun udpPeers(pkg: String) = peersOut
        override fun windowChecks(pkg: String, uiXml: String?, tasksText: String?, windowsText: String?, surfaceText: String?) =
            WindowChecks(
                taskList = AndroidInspector.checkTaskList(tasksText ?: tasksOut, pkg),
                windowManager = AndroidInspector.checkWindowManager(windowsText ?: windowsOut, pkg),
                surfaces = AndroidInspector.checkSurfaces(surfaceText ?: surfacesOut, pkg),
                screenTree = AndroidInspector.checkScreenTree(uiXml ?: uiXmlOut, pkg),
            )
        override fun displaySize() = 1280 to 720
        override fun freeformSupported() = true
        override fun open(pkg: String, freeform: Boolean, placeId: String, jobId: String) {
            opened.add(Triple(pkg, placeId, jobId))
        }
        override fun close(pkg: String) { closed.add(pkg) }
        override fun resize(pkg: String, bounds: RectBounds, launch: Boolean, placeId: String, jobId: String): Int {
            if (launch) opened.add(Triple(pkg, placeId, jobId))
            return 100
        }
        override fun setFreeformFlags(enabled: Boolean, previousBackup: Map<String, String>?) = emptyMap<String, String>()
        override fun deviceInfo() = "Redfinger Test" to "12"
    }

    @Test
    fun `package allowlist, deep link uri, bounds match, and udp uid parsing`() {
        assertTrue(ConfigLimits.isAllowedPackage("free.nokaA"))
        assertTrue(ConfigLimits.isAllowedPackage("com.roblox.client"))
        assertTrue(ConfigLimits.isAllowedPackage("com.roblox.clien1"))
        assertTrue(ConfigLimits.isAllowedPackage("com.noka.free1"))
        assertFalse(ConfigLimits.isAllowedPackage("com.android.settings"))
        assertFalse(ConfigLimits.isAllowedPackage("com.rejoin.controller"))
        assertEquals("roblox://experiences/start?placeId=1730877806", ConfigLimits.buildRobloxUri("1730877806"))
        assertEquals("roblox://placeId=1730877806&gameInstanceId=abc-123", ConfigLimits.buildRobloxUri("1730877806", "abc-123"))
        assertEquals("roblox://experiences/start?placeId=2809202155&linkCode=1234567890123456", ConfigLimits.buildRobloxUri("2809202155", "1234567890123456"))
        assertEquals("roblox://experiences/start?placeId=2809202155&linkCode=abcd1234", ConfigLimits.buildRobloxUri("2809202155", "link-abcd1234"))
        assertEquals("roblox://navigation/share_links?code=ab12cd34ef56&type=Server", ConfigLimits.buildRobloxUri("", "share-ab12cd34ef56"))
        assertEquals("roblox://placeId=1730877806&gameInstanceId=abc-123", ConfigLimits.buildRobloxUri("1730877806", "abc-123"))

        val resolvedVip = ConfigLimits.parseResolvedShareLinkJson(
            """{"privateServerInviteData":{"placeId":107573139811370,"linkCode":"98765432109876543210987654321098"}}""",
        )
        assertEquals(ResolvedShareTarget("107573139811370", "98765432109876543210987654321098"), resolvedVip)
        assertEquals(
            "roblox://experiences/start?placeId=107573139811370&linkCode=98765432109876543210987654321098",
            ConfigLimits.buildRobloxUri(resolvedVip!!.placeId, resolvedVip.jobId),
        )
        val resolvedAlphaVip = ConfigLimits.parseResolvedShareLinkJson(
            """{"privateServerInviteData":{"placeId":107573139811370,"linkCode":"vipAlpha99"}}""",
        )
        assertEquals(ResolvedShareTarget("107573139811370", "link-vipAlpha99"), resolvedAlphaVip)
        assertEquals(
            "roblox://experiences/start?placeId=107573139811370&linkCode=vipAlpha99",
            ConfigLimits.buildRobloxUri(resolvedAlphaVip!!.placeId, resolvedAlphaVip.jobId),
        )

        assertTrue(AndroidInspector.boundsMatch(RectBounds(6, 32, 634, 350), RectBounds(8, 32, 632, 350)))
        assertFalse(AndroidInspector.boundsMatch(RectBounds(6, 32, 800, 350), RectBounds(6, 32, 634, 350)))

        val stackDump = """
            Stack id=12 bounds=[256,162][1024,558] displayId=0 userId=0
             configuration={1.0 ?mcc?mnc [vi_VN] ldltr sw320dp w320dp h240dp 240dpi freeform mBounds=Rect(256, 162 - 1024, 558)}
              taskId=40: premium.nokaF/com.roblox.client.startup.ActivitySplash bounds=[256,162][1024,558] userId=0 visible=true
            Stack id=1 bounds=[0,0][1280,720] displayId=0 userId=0
              taskId=35: premium.nokaA/com.roblox.client.startup.ActivitySplash bounds=[0,0][1280,720] userId=0 visible=true
        """.trimIndent()
        val parsedStacks = AndroidInspector.parseStackList(stackDump)
        assertEquals(12, parsedStacks["premium.nokaF"]?.stackId)
        assertEquals(40, parsedStacks["premium.nokaF"]?.taskId)
        assertTrue(parsedStacks["premium.nokaF"]?.freeform == true)
        assertEquals(RectBounds(256, 162, 1024, 558), parsedStacks["premium.nokaF"]?.bounds)
        assertEquals(1, parsedStacks["premium.nokaA"]?.stackId)
        assertFalse(parsedStacks["premium.nokaA"]?.freeform == true)

        assertEquals(
            1280 to 720,
            AndroidInspector.parseDisplaySize(
                "Physical size: 720x1280",
                "mDisplayInfo=DisplayInfo{\"Built-in Screen\", real 720 x 1280}",
                "Display #0: init=720x1280 240dpi cur=1280x720 app=1280x720",
            ),
        )

        assertEquals(2 to 3, AndroidInspector.suggestGridShape(6, 1280, 720))
        assertEquals(3 to 2, AndroidInspector.suggestGridShape(6, 720, 1280))
        assertEquals(2 to 2, AndroidInspector.suggestGridShape(4, 1280, 720))
        assertEquals(1 to 2, AndroidInspector.suggestGridShape(2, 1280, 720))

        val winDump = """
            WINDOW MANAGER WINDOWS
              Window #3 Window{1111 u0 premium.nokaA/StatusOverlay}:
                mHasSurface=true
                mFrames=Frames{containing=[260,611][681,635] mFrame=[260,611][681,635]}
              Window #4 Window{a1b2 u0 premium.nokaA/com.roblox.client.MainActivity}:
                mHasSurface=true isReadyForDisplay()=true
                mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION}
                mFrames=Frames{containing=[4,24][427,346] parent=[4,24][427,346] display=[0,0][1280,720] mFrame=[262,161][685,483]}
                WindowStateAnimator{ mShownPosition=(262.0, 161.0) }
        """.trimIndent()
        val wf = AndroidInspector.parseWindowFrame(winDump, "premium.nokaA")
        assertEquals(RectBounds(262, 161, 685, 483), wf?.frame)
        assertEquals(RectBounds(4, 24, 427, 346), wf?.containing)
        assertEquals("(262.0,161.0)", wf?.shownPos)

        val negStackDump = """
            Stack id=58 bounds=[-252,-116][169,204] displayId=0 userId=0
              taskId=62: premium.nokaA/com.roblox.client.MainActivity bounds=[-252,-116][169,204] userId=0 visible=true
        """.trimIndent()
        val negStacks = AndroidInspector.parseStackList(negStackDump)
        assertEquals(RectBounds(-252, -116, 169, 204), negStacks["premium.nokaA"]?.bounds)

        val sfDump = """
            + Layer 0x7a (premium.nokaA/com.roblox.client.MainActivity#0)
              Region visibleRegion (count=1): [257, 172, 678, 492]
              pos=(257.0, 172.0)
        """.trimIndent()
        assertTrue(AndroidInspector.parseSurfaceLayerInfo(sfDump, "premium.nokaA")?.contains("257") == true)

        val udp = """
            sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
             12: 0100007F:1234 0100007F:0035 01 0:0 0:0 0 10142 0 1
             13: 0A00020F:9001 01020304:D188 01 0:0 0:0 0 10142 0 2
             14: 0A00020F:9002 05060708:D189 01 0:0 0:0 0 0000279f 0 3
        """.trimIndent()
        assertEquals(setOf(UdpPeer("01020304", 0xD188)), AndroidInspector.parseProcNetUdp(udp, 10142))
        assertEquals(setOf(UdpPeer("05060708", 0xD189)), AndroidInspector.parseProcNetUdp(udp, 10143))
    }

    @Test
    fun `rsa oaep sha256 plus aes gcm roundtrip matches webcrypto format`() {
        val dir = tempFolder.newFolder("crypto")
        val crypto = CryptoStore(dir)
        val jwk = crypto.publicJwk()
        val n = BigInteger(1, Base64.getUrlDecoder().decode(jwk.getString("n")))
        val e = BigInteger(1, Base64.getUrlDecoder().decode(jwk.getString("e")))
        val pubKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, e))

        val aesKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val payload = JSONArray().put(JSONObject().apply {
            put("package", "free.nokaA")
            put("username", "tester")
            put("password", "pw")
            put("cookie", "cookie_val")
        }).toString().toByteArray()

        val aesCipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
        }
        val cipherBytes = aesCipher.doFinal(payload)
        val rsaCipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").apply {
            init(Cipher.ENCRYPT_MODE, pubKey, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
        }
        val wrapped = rsaCipher.doFinal(aesKey.encoded)

        val sealed = JSONObject().apply {
            put("key", Base64.getEncoder().encodeToString(wrapped))
            put("iv", Base64.getEncoder().encodeToString(iv))
            put("data", Base64.getEncoder().encodeToString(cipherBytes))
        }
        val decoded = crypto.decryptAccounts(sealed)
        assertEquals(1, decoded.size)
        assertEquals("cookie_val", decoded[0].cookie)
    }

    @Test
    fun `four layer window check, unreadable dump protection, teleport grace, and captcha pause`() {
        val dir = tempFolder.newFolder("engine")
        val fa = FakeAndroid()
        val engine = WatchdogEngine(dir, fa, CryptoStore(dir))
        engine.scan()
        for ((pkg, p) in engine.profiles) p.enabled = (pkg == "free.nokaA")
        fa.runningMap["free.nokaA"] = true

        val cfg = RejoinConfig(
            enabled = true,
            placeId = "1730877806",
            checkIntervalSec = 5,
            delayAfterLaunchSec = 5,
            delayBetweenClonesSec = 15,
            bootGraceSec = 10,
            windowGraceSec = 15,
            disconnectConfirmSec = 10,
            teleportDetection = true,
            teleportGraceSec = 60,
            backoffSec = 5,
        )
        engine.execute(JSONObject().put("action", "set_rejoin_config").put("config", cfg.toJson()))

        // Unreadable UI dump -> never counts as closed window.
        fa.uiXmlOut = ""
        engine.watchdog(100_000)
        engine.watchdog(150_000)
        assertTrue(fa.opened.isEmpty())

        // All 4 readable and absent -> closes after windowGraceSec (15s).
        fa.uiXmlOut = """<hierarchy><node package="com.android.launcher" text="Home" /></hierarchy>"""
        engine.watchdog(200_000)
        assertTrue(fa.opened.isEmpty())
        engine.watchdog(215_000)
        assertEquals(1, fa.opened.size)
        assertEquals("free.nokaA", fa.opened[0].first)
        assertEquals("1730877806", fa.opened[0].second)
        assertEquals(listOf("free.nokaA"), fa.closed)

        // Accessibility CAPTCHA detection pauses auto-rejoin safely.
        fa.opened.clear()
        fa.accMap = mapOf("free.nokaA" to listOf("Verify you are human", "Arkose"))
        engine.watchdog(300_000)
        assertTrue(fa.opened.isEmpty())
        assertEquals("auth_required", engine.profiles["free.nokaA"]?.healthState)
        assertEquals("manual_verification_required", engine.profiles["free.nokaA"]?.loginStatus)
    }

    @Test
    fun `staggered queue spaces launches between clones`() {
        val dir = tempFolder.newFolder("queue")
        val fa = FakeAndroid()
        val engine = WatchdogEngine(dir, fa, CryptoStore(dir))
        engine.scan()
        for ((pkg, p) in engine.profiles) p.enabled = (pkg == "free.nokaA" || pkg == "free.nokaB")
        val cfg = RejoinConfig(enabled = true, placeId = "999", checkIntervalSec = 5, delayAfterLaunchSec = 5, delayBetweenClonesSec = 15)
        engine.execute(JSONObject().put("action", "set_rejoin_config").put("config", cfg.toJson()), nowMs = 1_000)
        val msg = engine.execute(JSONObject().put("action", "rejoin_all"), nowMs = 10_000)
        assertTrue(msg.contains("tuần tự"))
        assertEquals(1, fa.opened.size)
        assertFalse(engine.drainLaunchQueue(20_000))
        assertTrue(engine.drainLaunchQueue(25_000))
        assertEquals(2, fa.opened.size)
    }

    @Test
    fun `smart grid chooses optimal landscape shape for 6 active clones`() {
        val dir = tempFolder.newFolder("smart-grid")
        val fa = FakeAndroid()
        val engine = WatchdogEngine(dir, fa, CryptoStore(dir))
        engine.scan()
        // Disable com.roblox.client so 6 clones remain active
        engine.profiles["com.roblox.client"]?.enabled = false
        val msg = engine.execute(
            JSONObject()
                .put("action", "grid")
                .put("rows", 3)
                .put("cols", 2)
                .put("gap", 4)
                .put("top", 24)
                .put("bottom", 44)
                .put("smart", true),
        )
        assertTrue(msg.contains("2×3"))
        assertEquals(2, engine.grid?.rows)
        assertEquals(3, engine.grid?.cols)
        assertEquals(6, fa.opened.size)
    }

    @Test
    fun `self update reports version info and triggers updater`() {
        val dir = tempFolder.newFolder("self-update")
        var hookRan = false
        val engine = WatchdogEngine(
            storageDir = dir,
            android = FakeAndroid(),
            crypto = CryptoStore(dir),
            appVersionInfo = { 12L to "2.0.12" },
            selfUpdater = {
                "Đang cập nhật lên build #13" to { hookRan = true }
            },
        )
        val telemetry = engine.buildTelemetry()
        assertEquals("2.0.12", telemetry.getString("appVersion"))
        assertEquals(12L, telemetry.getLong("buildCode"))

        val msg = engine.execute(JSONObject().put("action", "self_update"))
        assertTrue(msg.contains("build #13"))
        assertFalse(hookRan) // Hook only runs after Firebase result + inbox ACK in processCommand
    }

    @Test
    fun `restore windowing clears grid and closes running clones without throwing`() {
        val dir = tempFolder.newFolder("restore-win")
        val fa = FakeAndroid()
        val engine = WatchdogEngine(dir, fa, CryptoStore(dir))
        engine.scan()
        engine.execute(
            JSONObject()
                .put("action", "grid")
                .put("rows", 3)
                .put("cols", 3)
                .put("gap", 4)
                .put("top", 24)
                .put("bottom", 44),
        )
        engine.profiles["free.nokaA"]?.error = "lỗi vị trí lưới cũ"
        val msg = engine.execute(JSONObject().put("action", "restore_windowing"))
        assertTrue(msg.contains("khôi phục"))
        assertEquals(null, engine.grid)
        assertEquals(null, engine.profiles["free.nokaA"]?.error)
        assertTrue(fa.closed.contains("free.nokaA"))
    }

    @Test
    fun `firebase key sanitizer removes invalid characters recursively`() {
        val dirty = JSONObject()
            .put("noka.prefs.xml", JSONObject().put("bad#key\$1[0]/x", "val"))
            .put(
                "arr",
                JSONArray().put(
                    JSONObject().put("nested.file.xml", "ok"),
                ),
            )
        val clean = NokaApkInspector.sanitizeFirebaseObject(dirty)
        assertTrue(clean.has("noka_prefs_xml"))
        val inner = clean.getJSONObject("noka_prefs_xml")
        assertTrue(inner.has("bad_key_1_0__x"))
        val arrObj = clean.getJSONArray("arr").getJSONObject(0)
        assertTrue(arrObj.has("nested_file_xml"))
    }

    @Test
    fun `app cloner window xml upsert preserves clone metadata and sets local bounds`() {
        val existing = """
            <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
            <map>
                <int name="app_cloner_current_window_bottom" value="583" />
                <long name="com.applisto.appcloner.classes.cloneTimestamp" value="1794870921006" />
                <int name="app_cloner_current_window_left" value="256" />
                <int name="app_cloner_current_window_right" value="1024" />
                <int name="app_cloner_current_window_top" value="173" />
            </map>
        """.trimIndent()
        val updated = AndroidInspector.upsertAppClonerWindowXml(existing, 0, 0, 421, 320)
        assertTrue(updated.contains("""<long name="com.applisto.appcloner.classes.cloneTimestamp" value="1794870921006" />"""))
        val parsed = AndroidInspector.parseAppClonerWindowBounds(updated)
        assertEquals(RectBounds(0, 0, 421, 320), parsed)
    }

    @Test
    fun `password only accounts decrypt cleanly and login screen analyzer identifies landing, form, and captcha`() {
        val dir = tempFolder.newFolder("pwd-login")
        val crypto = CryptoStore(dir)
        val jwk = crypto.publicJwk()
        val n = BigInteger(1, Base64.getUrlDecoder().decode(jwk.getString("n")))
        val e = BigInteger(1, Base64.getUrlDecoder().decode(jwk.getString("e")))
        val pubKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, e))
        val aesKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val payload = JSONArray().put(
            JSONObject()
                .put("package", "free.nokaA")
                .put("username", "player1")
                .put("password", "Secret!123")
                .put("cookie", ""),
        ).toString().toByteArray()
        val aesCipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
        }
        val wrapped = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").apply {
            init(Cipher.ENCRYPT_MODE, pubKey, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
        }.doFinal(aesKey.encoded)
        val sealed = JSONObject()
            .put("key", Base64.getEncoder().encodeToString(wrapped))
            .put("iv", Base64.getEncoder().encodeToString(iv))
            .put("data", Base64.getEncoder().encodeToString(aesCipher.doFinal(payload)))
        val decoded = crypto.decryptAccounts(sealed)
        assertEquals(1, decoded.size)
        assertEquals("Secret!123", decoded[0].password)
        assertEquals("", decoded[0].cookie)

        val landingXml = """
            <hierarchy>
              <node package="premium.nokaA" class="android.widget.Button" text="Tạo Tài khoản" clickable="true" bounds="[40,140][380,190]" />
              <node package="premium.nokaA" class="android.widget.Button" text="Đăng nhập" clickable="true" bounds="[40,200][380,250]" />
            </hierarchy>
        """.trimIndent()
        val landing = LoginAutomator.analyzeScreen(LoginAutomator.parseUiNodes(landingXml, "premium.nokaA"))
        assertEquals("Đăng nhập", landing.landingLoginButton?.text)
        assertEquals(null, landing.usernameNode)

        val formXml = """
            <hierarchy>
              <node package="premium.nokaA" class="android.widget.EditText" hint="Tên người dùng/Email/Điện thoại" clickable="true" bounds="[40,90][380,130]" />
              <node package="premium.nokaA" class="android.widget.EditText" hint="Mật khẩu" password="true" clickable="true" bounds="[40,140][380,180]" />
              <node package="premium.nokaA" class="android.widget.Button" text="Đăng nhập bằng thiết bị khác" clickable="true" bounds="[40,250][380,285]" />
              <node package="premium.nokaA" class="android.widget.Button" text="Đăng nhập" clickable="true" bounds="[40,195][380,235]" />
            </hierarchy>
        """.trimIndent()
        val form = LoginAutomator.analyzeScreen(LoginAutomator.parseUiNodes(formXml, "premium.nokaA"))
        assertEquals(RectBounds(40, 90, 380, 130), form.usernameNode?.bounds)
        assertEquals(RectBounds(40, 140, 380, 180), form.passwordNode?.bounds)
        assertEquals("Đăng nhập", form.submitButton?.text)

        val captchaXml = """
            <hierarchy>
              <node package="premium.nokaA" class="android.widget.TextView" text="Verify you are human" bounds="[40,100][380,150]" />
            </hierarchy>
        """.trimIndent()
        val captcha = LoginAutomator.analyzeScreen(LoginAutomator.parseUiNodes(captchaXml, "premium.nokaA"))
        assertTrue(captcha.authChallenge != null)

        val fa = FakeAndroid()
        val filledUsers = mutableListOf<String>()
        val engine = WatchdogEngine(
            storageDir = dir,
            android = fa,
            crypto = crypto,
            loginFiller = { acc ->
                filledUsers.add("${acc.packageName}:${acc.username}:${acc.password}")
                FillLoginResult("submitted", "Đã điền tài khoản ${acc.username}, mật khẩu và bấm Đăng nhập.")
            },
        )
        engine.scan()
        engine.execute(JSONObject().put("action", "set_accounts").put("sealed", sealed))
        val tele = engine.buildTelemetry(includeDiag = false).getJSONObject("profiles").getJSONObject(ConfigLimits.sha256Prefix16("free.nokaA"))
        assertTrue(tele.getBoolean("hasPassword"))
        assertFalse(tele.getBoolean("hasCookie"))
        fa.runningMap["free.nokaA"] = true
        val resMsg = engine.execute(JSONObject().put("action", "fill_login").put("package", "free.nokaA"))
        assertTrue(resMsg.contains("player1"))
        assertEquals(listOf("free.nokaA:player1:Secret!123"), filledUsers)
    }

    @Test
    fun `single clone login injects cookie and restarts only that clone`() {
        val dir = tempFolder.newFolder("single-login")
        val crypto = CryptoStore(dir)
        val fa = FakeAndroid()
        val injected = mutableListOf<String>()
        val engine = WatchdogEngine(
            storageDir = dir,
            android = fa,
            crypto = crypto,
            cookieWriter = { acc ->
                injected.add("${acc.packageName}:${acc.cookie}")
                CookieInstaller.InstallResult("valid", "Đã nạp cookie vào SQLite (${acc.username}).")
            },
        )
        engine.scan()
        engine.accounts["free.nokaB"] = AccountRecord("free.nokaB", "p2", "pw2", "_|WARNING:cookie2")
        val msg = engine.execute(JSONObject().put("action", "login").put("package", "free.nokaB"), nowMs = 5_000)
        assertTrue(msg.contains("Noka 2"))
        assertTrue(msg.contains("tắt và mở lại"))
        assertEquals(listOf("free.nokaB:_|WARNING:cookie2"), injected)
        assertEquals("written", engine.profiles["free.nokaB"]?.sqliteStatus)
        assertTrue(fa.closed.contains("free.nokaB"))
        assertEquals(1, fa.opened.size)
        assertEquals("free.nokaB", fa.opened[0].first)
    }

    @Test
    fun `fullscreen, minimize_all, and retile preserve active running clones`() {
        val dir = tempFolder.newFolder("fullscreen-retile")
        val crypto = CryptoStore(dir)
        val fa = FakeAndroid()
        val engine = WatchdogEngine(storageDir = dir, android = fa, crypto = crypto)
        engine.scan()
        fa.runningMap["free.nokaA"] = true
        fa.runningMap["free.nokaB"] = true

        val fsMsg = engine.execute(JSONObject().put("action", "fullscreen").put("package", "free.nokaA"))
        assertTrue(fsMsg.contains("toàn màn hình"))
        assertTrue(fa.opened.isEmpty())
        assertTrue(fa.closed.isEmpty())

        val minMsg = engine.execute(JSONObject().put("action", "minimize_all"))
        assertTrue(minMsg.contains("màn hình chính"))
        assertTrue(fa.opened.isEmpty())
        assertTrue(fa.closed.isEmpty())

        val retileMsg = engine.execute(JSONObject().put("action", "retile"))
        assertTrue(retileMsg.contains("lưới"))
        assertTrue(engine.grid != null)
        assertTrue(fa.opened.isEmpty())
        assertTrue(fa.closed.isEmpty())

        val closeMsg = engine.execute(JSONObject().put("action", "close_all"))
        assertTrue(closeMsg.contains("Đã đóng"))
        assertTrue(fa.closed.containsAll(listOf("free.nokaA", "free.nokaB")))
        assertFalse(engine.profiles.getValue("free.nokaA").autoReopen)
        assertTrue(engine.profiles.getValue("free.nokaA").enabled)

        engine.execute(JSONObject().put("action", "rejoin_all"))
        assertTrue(engine.profiles.getValue("free.nokaA").autoReopen)
        assertFalse(fa.opened.isEmpty())
    }

    @Test
    fun `memory parsers and telemetry include device RAM, per-clone RSS, and skip uiautomator in background loop`() {
        val meminfo = """
            MemTotal:        8192000 kB
            MemFree:          512000 kB
            MemAvailable:    2048000 kB
            SwapTotal:       2097152 kB
            SwapFree:        1048576 kB
        """.trimIndent()
        val parsed = AndroidInspector.parseProcMeminfo(meminfo, cpuCores = 8, loadAvgText = "3.45 2.80 2.10 4/500 123")
        assertEquals(8000, parsed?.totalMb)
        assertEquals(2000, parsed?.availMb)
        assertEquals(6000, parsed?.usedMb)
        assertEquals(2048, parsed?.swapTotalMb)
        assertEquals(1024, parsed?.swapFreeMb)
        assertEquals(8, parsed?.cpuCores)

        val psOut = """
            USER           PID  PPID        VSZ    RSS WCHAN            ADDR S NAME
            u0_a105       6118  5225   46134592 240268 SyS_epoll_wait      0 S premium.nokaA
            u0_a107      12446  5225   46620016 1780560 SyS_epoll_wait     0 S premium.nokaF
        """.trimIndent()
        val rssMap = AndroidInspector.parsePsRssMb(psOut, listOf("premium.nokaA", "premium.nokaF"))
        assertEquals(234, rssMap["premium.nokaA"])
        assertEquals(1738, rssMap["premium.nokaF"])
    }

    @Test
    fun `remove_profile closes tab, excludes from scan, compacts grid, and restore_profiles brings it back`() {
        val dir = tempFolder.newFolder("remove-restore")
        val crypto = CryptoStore(dir)
        val fa = FakeAndroid()
        val engine = WatchdogEngine(storageDir = dir, android = fa, crypto = crypto)
        engine.scan()
        val initialCount = engine.profiles.size
        assertTrue(initialCount >= 6)
        engine.grid = GridSettings(rows = 2, cols = 3, gap = 4, top = 18, bottom = 48)

        val rmMsg = engine.execute(JSONObject().put("action", "remove_profile").put("package", "free.nokaE"))
        assertTrue(rmMsg.contains("Đã đóng và xóa"))
        assertTrue(fa.closed.contains("free.nokaE"))
        assertFalse("free.nokaE" in engine.profiles)
        assertTrue("free.nokaE" in engine.excludedPackages)

        engine.execute(JSONObject().put("action", "remove_profile").put("package", "free.nokaF"))
        assertEquals(initialCount - 2, engine.profiles.size)
        val dupMsg = engine.execute(JSONObject().put("action", "remove_profile").put("package", "free.nokaF"))
        assertTrue(dupMsg.contains("đã được xóa"))

        // Persist and reload; scan must NOT revive removed packages automatically.
        val reloaded = WatchdogEngine(storageDir = dir, android = fa, crypto = crypto)
        reloaded.scan()
        assertFalse("free.nokaE" in reloaded.profiles)
        assertFalse("free.nokaF" in reloaded.profiles)

        val rstMsg = reloaded.execute(JSONObject().put("action", "restore_profiles"))
        assertTrue(rstMsg.contains("Đã khôi phục"))
        assertTrue("free.nokaE" in reloaded.profiles)
        assertTrue("free.nokaF" in reloaded.profiles)
    }

    @Test
    fun `high RAM watchdog triggers single-tab rejoin and optimize_ram updates telemetry`() {
        val dir = tempFolder.newFolder("ram-opt")
        val crypto = CryptoStore(dir)
        val opened = mutableListOf<String>()
        val closed = mutableListOf<String>()
        val cleared = mutableListOf<String>()
        var rssA = 1350
        var optApplied = ""
        val dev = object : AndroidDevice {
            override fun packages() = listOf("free.nokaA", "free.nokaB")
            override fun running(pkg: String) = true
            override fun tasks() = ""
            override fun windows() = ""
            override fun surfaces() = ""
            override fun uiTreeXml() = ""
            override fun accessibilityTexts() = mapOf("free.nokaA" to listOf("Game"), "free.nokaB" to listOf("Game"))
            override fun udpPeers(pkg: String) = emptySet<UdpPeer>()
            override fun processRssMb(pkgs: Collection<String>) = mapOf("free.nokaA" to rssA, "free.nokaB" to 600)
            override fun clearPackageCache(pkg: String) { cleared.add(pkg) }
            override fun trimMemoryAndClearCache(pkgs: Collection<String>) = "Trim OK (${pkgs.size})"
            override fun applyClientSettings(pkgs: Collection<String>, fpsCap: Int, lowGraphics: Boolean): String {
                optApplied = "$fpsCap:$lowGraphics:${pkgs.size}"
                return "ClientAppSettings OK ($optApplied)"
            }
            override fun windowChecks(pkg: String, uiXml: String?, tasksText: String?, windowsText: String?, surfaceText: String?) =
                WindowChecks(true, true, true, true)
            override fun displaySize() = 1280 to 720
            override fun freeformSupported() = true
            override fun open(pkg: String, freeform: Boolean, placeId: String, jobId: String) { opened.add(pkg) }
            override fun close(pkg: String) { closed.add(pkg) }
            override fun resize(pkg: String, bounds: RectBounds, launch: Boolean, placeId: String, jobId: String): Int {
                if (launch) opened.add(pkg)
                return 1
            }
            override fun setFreeformFlags(enabled: Boolean, previousBackup: Map<String, String>?) = emptyMap<String, String>()
            override fun deviceInfo() = "Redfinger Test" to "10"
        }
        val engine = WatchdogEngine(storageDir = dir, android = dev, crypto = crypto)
        engine.scan()
        val cfg = RejoinConfig(enabled = true, placeId = "2809202155", checkIntervalSec = 5, bootGraceSec = 10, maxRamMb = 1200)
        engine.execute(JSONObject().put("action", "set_rejoin_config").put("config", cfg.toJson()))

        // First high RAM hit: warning counter increments, no restart yet.
        engine.watchdog(100_000)
        assertTrue(closed.isEmpty())
        // Second consecutive high RAM hit: restarts ONLY free.nokaA without wiping game/Delta cache!
        engine.watchdog(106_000)
        assertEquals(listOf("free.nokaA"), closed)
        assertTrue(cleared.isEmpty())
        assertEquals(listOf("free.nokaA"), opened)

        // trim_ram and optimize_ram work cleanly and persist in telemetry.
        assertTrue(engine.execute(JSONObject().put("action", "trim_ram")).contains("Trim OK"))
        val optMsg = engine.execute(JSONObject().put("action", "optimize_ram").put("fpsCap", 15).put("lowGraphics", true))
        assertTrue(optMsg.contains("15:true"))
        engine.streamConnected = true
        val tele = engine.buildTelemetry(includeDiag = false)
        assertTrue(tele.getBoolean("streamConnected"))
        assertEquals(15, tele.getJSONObject("optimization").getInt("fpsCap"))
        assertTrue(tele.getJSONObject("optimization").getBoolean("lowGraphics"))
    }

    @Test
    fun `non-blocking watchdog releases stateLock while launching and commands preempt without blocking`() {
        val dir = tempFolder.newFolder("nonblock-watchdog")
        val crypto = CryptoStore(dir)
        val launchStarted = java.util.concurrent.CountDownLatch(1)
        val releaseLaunch = java.util.concurrent.CountDownLatch(1)
        val stateLock = Any()
        val launchLock = Any()
        val dev = object : AndroidDevice {
            override fun packages() = listOf("free.nokaA", "free.nokaB")
            override fun running(pkg: String) = false
            override fun tasks() = ""
            override fun windows() = ""
            override fun surfaces() = ""
            override fun uiTreeXml() = ""
            override fun accessibilityTexts() = emptyMap<String, List<String>>()
            override fun udpPeers(pkg: String) = emptySet<UdpPeer>()
            override fun windowChecks(pkg: String, uiXml: String?, tasksText: String?, windowsText: String?, surfaceText: String?) =
                WindowChecks(false, false, false, false)
            override fun displaySize() = 1280 to 720
            override fun freeformSupported() = true
            override fun open(pkg: String, freeform: Boolean, placeId: String, jobId: String) {
                launchStarted.countDown()
                releaseLaunch.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
            override fun close(pkg: String) {}
            override fun resize(pkg: String, bounds: RectBounds, launch: Boolean, placeId: String, jobId: String): Int {
                if (launch) open(pkg, true, placeId, jobId)
                return 1
            }
            override fun setFreeformFlags(enabled: Boolean, previousBackup: Map<String, String>?) = emptyMap<String, String>()
            override fun deviceInfo() = "Redfinger Test" to "10"
        }
        val engine = WatchdogEngine(storageDir = dir, android = dev, crypto = crypto)
        engine.scan()
        val cfg = RejoinConfig(enabled = true, placeId = "2809202155", checkIntervalSec = 5, delayBetweenClonesSec = 15)
        engine.execute(JSONObject().put("action", "set_rejoin_config").put("config", cfg.toJson()))
        engine.execute(JSONObject().put("action", "set_watch").put("enabled", true))

        // First missing check + second missing check schedules launch outside stateLock
        engine.runWatchdogNonBlocking(100_000, stateLock, launchLock)
        val worker = Thread {
            engine.runWatchdogNonBlocking(106_000, stateLock, launchLock)
        }.apply { start() }

        assertTrue(launchStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
        // While watchdog is mid-launch outside stateLock, set_watch command must acquire stateLock immediately!
        val startWait = System.currentTimeMillis()
        synchronized(stateLock) {
            val msg = engine.execute(JSONObject().put("action", "set_watch").put("enabled", false))
            assertTrue(msg.contains("tắt Auto-rejoin"))
        }
        val lockElapsedMs = System.currentTimeMillis() - startWait
        assertTrue("Expected stateLock immediately, took ${lockElapsedMs}ms", lockElapsedMs < 500)
        releaseLaunch.countDown()
        worker.join(2000)
    }

    private fun renderSyntheticModal(twoButtons: Boolean, deltaLightBox: Boolean = false, blankDark: Boolean = false): ScreenFrame {
        val w = 1280
        val h = 720
        val pixels = IntArray(w * h) { 0xFF12161E.toInt() }
        fun fillRect(l: Int, t: Int, r: Int, b: Int, color: Int) {
            for (y in t.coerceIn(0, h - 1)..b.coerceIn(0, h - 1)) {
                val off = y * w
                for (x in l.coerceIn(0, w - 1)..r.coerceIn(0, w - 1)) {
                    pixels[off + x] = color
                }
            }
        }
        if (blankDark) {
            fillRect(0, 0, w - 1, h - 1, 0xFF040404.toInt())
            fillRect(300, 165, 332, 197, 0xFFCC4444.toInt())
            return ScreenFrame(pixels, w, h)
        }
        if (deltaLightBox) {
            fillRect(140, 96, 498, 288, 0xFFD4D6D8.toInt())
            fillRect(210, 145, 420, 175, 0xFF9ED4F0.toInt())
            return ScreenFrame(pixels, w, h)
        }
        // Roblox dark ErrorPrompt centered in cell [0, 18, 638, 342] (after ~48px chrome -> y=66..338)
        fillRect(140, 88, 498, 308, 0xFF393B3D.toInt())
        // Horizontal divider + "Disconnected" + error message simulated strokes
        fillRect(160, 134, 478, 136, 0xFF626568.toInt())
        fillRect(245, 108, 392, 120, 0xFFEEEEEE.toInt())
        fillRect(188, 160, 446, 172, 0xFFD0D2D4.toInt())
        fillRect(208, 184, 426, 194, 0xFFD0D2D4.toInt())
        if (!twoButtons) {
            // Single wide white "Leave" button
            fillRect(172, 250, 466, 286, 0xFFFFFFFF.toInt())
            fillRect(292, 262, 346, 274, 0xFF1F2123.toInt())
        } else {
            // Left outlined "Leave" button + Right white "Reconnect" button
            fillRect(164, 250, 308, 286, 0xFF8C8F94.toInt())
            fillRect(166, 252, 306, 284, 0xFF393B3D.toInt())
            fillRect(212, 262, 260, 274, 0xFFEAECEF.toInt())
            fillRect(330, 250, 474, 286, 0xFFFFFFFF.toInt())
            fillRect(374, 262, 430, 274, 0xFF1F2123.toInt())
        }
        return ScreenFrame(pixels, w, h)
    }

    @Test
    fun `leave modal detector locates Leave button on 1-btn and 2-btn modals and ignores Delta loading screens`() {
        val cell = RectBounds(0, 18, 638, 342)
        val oneBtn = LeaveModalDetector.detectLeaveButton(renderSyntheticModal(twoButtons = false), cell)
        assertTrue(oneBtn != null)
        assertEquals(1, oneBtn!!.buttonCount)
        assertTrue(oneBtn.tapX in 260..378 && oneBtn.tapY in 250..286)

        val twoBtn = LeaveModalDetector.detectLeaveButton(renderSyntheticModal(twoButtons = true), cell)
        assertTrue(twoBtn != null)
        assertEquals(2, twoBtn!!.buttonCount)
        assertTrue("Expected tap on LEFT Leave button, got ${twoBtn.tapX}", twoBtn.tapX in 164..308 && twoBtn.tapY in 250..286)

        assertEquals(null, LeaveModalDetector.detectLeaveButton(renderSyntheticModal(twoButtons = false, deltaLightBox = true), cell))
        assertEquals(null, LeaveModalDetector.detectLeaveButton(renderSyntheticModal(twoButtons = false, blankDark = true), cell))
    }

    @Test
    fun `grid keeps already-running apps alive and smart rejoin keeps online apps while tapping Leave on kicked tabs`() {
        val dir = tempFolder.newFolder("smart-grid-rejoin")
        val crypto = CryptoStore(dir)
        val opened = mutableListOf<Triple<String, String, String>>()
        val closed = mutableListOf<String>()
        val resizedLaunchFlags = mutableListOf<Pair<String, Boolean>>()
        val tapped = mutableListOf<Pair<Int, Int>>()
        val kickedFrame = renderSyntheticModal(twoButtons = false)
        val dev = object : AndroidDevice {
            override fun packages() = listOf("premium.nokaA", "premium.nokaB", "premium.nokaC", "premium.nokaD")
            override fun running(pkg: String) = pkg != "premium.nokaD"
            override fun tasks() = ""
            override fun windows() = "WINDOW MANAGER WINDOWS\n" +
                "  Window #1 Window{1 u0 premium.nokaA/Main}: mFrame=[0,18][638,342]\n" +
                "  Window #2 Window{2 u0 premium.nokaB/Main}: mFrame=[642,18][1276,342]\n" +
                "  Window #3 Window{3 u0 premium.nokaC/Main}: mFrame=[0,346][638,670]\n"
            override fun surfaces() = ""
            override fun uiTreeXml() = ""
            override fun accessibilityTexts(): Map<String, List<String>>? = null
            override fun udpPeers(pkg: String) = when (pkg) {
                "premium.nokaA" -> setOf(UdpPeer("01020304", 53640)) // Online in-game
                else -> emptySet() // nokaB kicked, nokaC lobby
            }
            override fun captureScreenRgba() = kickedFrame
            override fun detectLeaveTap(pkg: String, bounds: RectBounds?, screen: ScreenFrame?): Pair<Int, Int>? =
                if (pkg == "premium.nokaB") 319 to 268 else null
            override fun tapScreen(x: Int, y: Int) { tapped.add(x to y) }
            override fun windowChecks(pkg: String, uiXml: String?, tasksText: String?, windowsText: String?, surfaceText: String?) =
                WindowChecks(true, true, true, true)
            override fun displaySize() = 1280 to 720
            override fun freeformSupported() = true
            override fun open(pkg: String, freeform: Boolean, placeId: String, jobId: String) {
                opened.add(Triple(pkg, placeId, jobId))
            }
            override fun close(pkg: String) { closed.add(pkg) }
            override fun resize(pkg: String, bounds: RectBounds, launch: Boolean, placeId: String, jobId: String): Int {
                resizedLaunchFlags.add(pkg to launch)
                if (launch) opened.add(Triple(pkg, placeId, jobId))
                return 1
            }
            override fun setFreeformFlags(enabled: Boolean, previousBackup: Map<String, String>?) = emptyMap<String, String>()
            override fun deviceInfo() = "Redfinger Test" to "10"
        }
        val engine = WatchdogEngine(storageDir = dir, android = dev, crypto = crypto)
        engine.scan()
        val cfg = RejoinConfig(enabled = true, placeId = "2809202155", checkIntervalSec = 5, delayBetweenClonesSec = 0, disconnectConfirmSec = 5)
        engine.execute(JSONObject().put("action", "set_rejoin_config").put("config", cfg.toJson()))

        // 1) Grid arranges running nokaA/B/C without killing/launching them, and opens only stopped nokaD.
        val gridMsg = engine.execute(
            JSONObject().put("action", "grid").put("rows", 2).put("cols", 2).put("gap", 4).put("top", 18).put("bottom", 48),
        )
        assertTrue(gridMsg.contains("2×2"))
        assertTrue(closed.isEmpty())
        assertTrue(resizedLaunchFlags.contains("premium.nokaA" to false))
        assertTrue(resizedLaunchFlags.contains("premium.nokaD" to true))
        assertEquals(listOf("premium.nokaD"), opened.map { it.first })

        // 2) Smart rejoin_all keeps online nokaA untouched, taps Leave & rejoins nokaB without closing,
        // sends warm join to nokaC, and opens nokaD — zero force-stops!
        opened.clear()
        val rejMsg = engine.execute(JSONObject().put("action", "rejoin_all"), nowMs = 10_000)
        assertTrue(closed.isEmpty())
        assertFalse(opened.any { it.first == "premium.nokaA" })
        assertTrue(opened.any { it.first == "premium.nokaB" && it.second == "2809202155" })
        assertTrue(opened.any { it.first == "premium.nokaC" && it.second == "2809202155" })
        assertEquals(listOf(319 to 268), tapped)
        assertTrue(rejMsg.contains("giữ nguyên 1"))

        // 3) Watchdog also automatically detects Leave modal on nokaB after disconnectConfirmSec and leaves without force-stop.
        opened.clear()
        tapped.clear()
        engine.health["premium.nokaB"] = HealthTracker(lastCheckMs = 90_000, lastLaunchMs = 1_000)
        engine.watchdog(200_000) // first detection sets disconnectSinceMs
        assertTrue(tapped.isEmpty())
        engine.watchdog(206_000) // confirmed -> taps Leave + deep link rejoin without close()
        assertTrue(closed.isEmpty())
        assertEquals(listOf(319 to 268), tapped)
        assertTrue(opened.any { it.first == "premium.nokaB" })
    }

    @Test
    fun `native noka floating taskbar layout, input parser, and non-freeform grid + minimize work cleanly`() {
        val sampleInput = """
            Display: 0
            Windows:
            0: name='Window{dcf5555 u0 StatusBar}', displayId=0, visible=true, canReceiveKeys=false, frame=[0,0][1280,18], touchableRegion=[0,0][1280,18]
            2: name='Window{3c4e7cb u0 premium.nokaB/com.roblox.client.startup.LauncherAliasMain}', displayId=0, visible=true, canReceiveKeys=false, frame=[429,379][850,403], touchableRegion=[429,379][850,403]
            3: name='Window{6a73b45 u0 premium.nokaB/com.roblox.client.startup.LauncherAliasMain}', displayId=0, visible=true, canReceiveKeys=false, frame=[850,58][874,379], touchableRegion=[850,58][874,379]
            4: name='Window{e342f89 u0 premium.nokaB/com.roblox.client.startup.LauncherAliasMain}', displayId=0, visible=true, canReceiveKeys=false, frame=[429,-2][850,58], touchableRegion=[429,0][850,58]
            5: name='Window{9e7a78d u0 premium.nokaB/com.roblox.client.startup.LauncherAliasMain}', displayId=0, visible=true, canReceiveKeys=false, frame=[405,58][429,379], touchableRegion=[405,58][429,379]
            6: name='Window{18fb0b7 u0 premium.nokaB/com.roblox.client.startup.LauncherAliasMain}', displayId=0, visible=true, canReceiveKeys=false, frame=[420,13][841,334], touchableRegion=[420,13][841,334]
            7: name='Window{20ce751 u0 premium.nokaB/com.roblox.client.ActivityNativeMain}', displayId=0, visible=true, canReceiveKeys=true, frame=[429,58][850,379], touchableRegion=[429,58][850,379]
        """.trimIndent()
        val winSet = AndroidInspector.parseInputNokaWindows(sampleInput, "premium.nokaB")
        assertEquals(RectBounds(429, 58, 850, 379), winSet?.mainFrame)
        assertEquals(RectBounds(429, 0, 850, 58), winSet?.titleBar)
        assertEquals(RectBounds(405, 58, 429, 379), winSet?.leftBorder)
        assertEquals(RectBounds(850, 58, 874, 379), winSet?.rightBorder)
        assertEquals(RectBounds(429, 379, 850, 403), winSet?.bottomBorder)

        val contentCell = AndroidInspector.nativeContentBoundsForCell(RectBounds(4, 24, 638, 344), titleBarHeight = 36)
        assertEquals(RectBounds(4, 60, 638, 344), contentCell)
        val layout = AndroidInspector.computeNokaBarLayout(contentCell, titleBarHeight = 36, minBarY = 20)
        assertEquals(620 to 42, layout.closeTap)
        assertEquals(584 to 42, layout.maximizeTap)
        assertEquals(548 to 42, layout.minimizeTap)
        assertTrue(layout.titleDragPoint.first in 16..512)

        val xmlWithOrig = AndroidInspector.upsertAppClonerWindowXml("<map />", 4, 60, 638, 344, syncOriginal = true)
        assertEquals(RectBounds(4, 60, 638, 344), AndroidInspector.parseAppClonerWindowBounds(xmlWithOrig))
        assertTrue(xmlWithOrig.contains("app_cloner_original_window_top\" value=\"60\""))

        val dir = tempFolder.newFolder("native-noka-mode")
        val crypto = CryptoStore(dir)
        val minimizedPkgs = mutableListOf<String>()
        val freeformFlagChanges = mutableListOf<Boolean>()
        val openModes = mutableListOf<Pair<String, Boolean>>()
        val dev = object : AndroidDevice {
            override fun packages() = listOf("premium.nokaA", "premium.nokaB")
            override fun running(pkg: String) = pkg == "premium.nokaA"
            override fun tasks() = ""
            override fun windows() = ""
            override fun surfaces() = ""
            override fun uiTreeXml() = ""
            override fun accessibilityTexts(): Map<String, List<String>>? = null
            override fun udpPeers(pkg: String) = emptySet<UdpPeer>()
            override fun windowChecks(pkg: String, uiXml: String?, tasksText: String?, windowsText: String?, surfaceText: String?) =
                WindowChecks(true, true, true, true)
            override fun displaySize() = 1280 to 720
            override fun nativeFloatingSupported(pkgs: Collection<String>) = pkgs.isNotEmpty()
            override fun freeformSupported() = false // System Android Freeform is OFF!
            override fun minimizeProfile(pkg: String) { minimizedPkgs.add(pkg) }
            override fun open(pkg: String, freeform: Boolean, placeId: String, jobId: String) {
                openModes.add(pkg to freeform)
            }
            override fun close(pkg: String) {}
            override fun resize(pkg: String, bounds: RectBounds, launch: Boolean, placeId: String, jobId: String): Int {
                if (launch) openModes.add(pkg to false)
                return 1
            }
            override fun setFreeformFlags(enabled: Boolean, previousBackup: Map<String, String>?): Map<String, String> {
                freeformFlagChanges.add(enabled)
                return emptyMap()
            }
            override fun deviceInfo() = "Redfinger Test" to "10"
        }
        val engine = WatchdogEngine(storageDir = dir, android = dev, crypto = crypto)
        engine.scan()

        // Grid must succeed without freeformSupported() when native Noka floating mode is supported.
        val gridMsg = engine.execute(JSONObject().put("action", "grid").put("rows", 1).put("cols", 2).put("gap", 4).put("top", 20).put("bottom", 48))
        assertTrue(gridMsg.contains("1×2"))
        assertTrue(openModes.all { !it.second })

        // Per-clone minimize routes to Noka's built-in [-] handler.
        val minMsg = engine.execute(JSONObject().put("action", "minimize").put("package", "premium.nokaA"))
        assertTrue(minMsg.contains("thu nhỏ"))
        assertEquals(listOf("premium.nokaA"), minimizedPkgs)

        // Calling enable_freeform while on Noka native mode strips Android Freeform flags to avoid 2 stacked bars.
        val efMsg = engine.execute(JSONObject().put("action", "enable_freeform"))
        assertTrue(efMsg.contains("tắt khung tự do Android"))
        assertEquals(listOf(false), freeformFlagChanges)
    }

    @Test
    fun `enabling auto-rejoin automatically configures grid and arranges running clones without killing them`() {
        val dir = tempFolder.newFolder("auto-grid-on-watch")
        val crypto = CryptoStore(dir)
        val resized = mutableListOf<Pair<String, Boolean>>()
        val closed = mutableListOf<String>()
        val dev = object : AndroidDevice {
            override fun packages() = listOf("premium.nokaA", "premium.nokaB", "premium.nokaC", "premium.nokaD")
            override fun running(pkg: String) = pkg == "premium.nokaA" || pkg == "premium.nokaB"
            override fun tasks() = ""
            override fun windows() = ""
            override fun surfaces() = ""
            override fun uiTreeXml() = ""
            override fun accessibilityTexts(): Map<String, List<String>>? = null
            override fun udpPeers(pkg: String) = emptySet<UdpPeer>()
            override fun windowChecks(pkg: String, uiXml: String?, tasksText: String?, windowsText: String?, surfaceText: String?) =
                WindowChecks(true, true, true, true)
            override fun displaySize() = 1280 to 720
            override fun nativeFloatingSupported(pkgs: Collection<String>) = pkgs.isNotEmpty()
            override fun freeformSupported() = false
            override fun open(pkg: String, freeform: Boolean, placeId: String, jobId: String) {}
            override fun close(pkg: String) { closed.add(pkg) }
            override fun resize(pkg: String, bounds: RectBounds, launch: Boolean, placeId: String, jobId: String): Int {
                resized.add(pkg to launch)
                return 1
            }
            override fun setFreeformFlags(enabled: Boolean, previousBackup: Map<String, String>?) = emptyMap<String, String>()
            override fun deviceInfo() = "Redfinger Test" to "10"
        }
        val engine = WatchdogEngine(storageDir = dir, android = dev, crypto = crypto)
        engine.scan()
        assertEquals(null, engine.grid)

        // Confirming server target with Watchdog OFF does not force grid layout yet.
        val savedCfg = RejoinConfig(enabled = false, placeId = "2809202155", jobId = "1234567890123456")
        val saveMsg = engine.execute(JSONObject().put("action", "set_rejoin_config").put("config", savedCfg.toJson()))
        assertTrue(saveMsg.contains("Tắt"))
        assertEquals(null, engine.grid)
        assertTrue(resized.isEmpty())

        // Turning Auto-rejoin ON sets optimal 2x2 grid and arranges currently running clones without closing them.
        val watchMsg = engine.execute(JSONObject().put("action", "set_watch").put("enabled", true))
        assertTrue(watchMsg.contains("2×2"))
        assertEquals(GridSettings(rows = 2, cols = 2, gap = 4, top = 24, bottom = 44), engine.grid)
        assertTrue(closed.isEmpty())
        assertEquals(listOf("premium.nokaA" to false, "premium.nokaB" to false), resized)
    }

    private fun sealTestAccounts(crypto: CryptoStore, rows: List<Map<String, String>>): JSONObject {
        val jwk = crypto.publicJwk()
        val n = BigInteger(1, Base64.getUrlDecoder().decode(jwk.getString("n")))
        val e = BigInteger(1, Base64.getUrlDecoder().decode(jwk.getString("e")))
        val pubKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(n, e))
        val aesKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val payload = JSONArray().apply {
            for (row in rows) {
                put(
                    JSONObject()
                        .put("package", row["package"] ?: "")
                        .put("username", row["username"] ?: "")
                        .put("password", row["password"] ?: "")
                        .put("cookie", row["cookie"] ?: ""),
                )
            }
        }.toString().toByteArray()
        val aesCipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
        }
        val wrapped = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").apply {
            init(Cipher.ENCRYPT_MODE, pubKey, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
        }.doFinal(aesKey.encoded)
        return JSONObject()
            .put("key", Base64.getEncoder().encodeToString(wrapped))
            .put("iv", Base64.getEncoder().encodeToString(iv))
            .put("data", Base64.getEncoder().encodeToString(aesCipher.doFinal(payload)))
    }

    @Test
    fun `share link VIP resolves with clone cookies, launches lobby clones, and switches online clones when target changes`() {
        val dir = tempFolder.newFolder("share-vip-resolve")
        val crypto = CryptoStore(dir)
        val sealed = sealTestAccounts(
            crypto,
            listOf(
                mapOf("package" to "premium.nokaA", "username" to "acc1", "password" to "", "cookie" to "cookie-A"),
                mapOf("package" to "premium.nokaB", "username" to "acc2", "password" to "", "cookie" to "cookie-B"),
            ),
        )
        val opened = mutableListOf<Triple<String, String, String>>()
        val closed = mutableListOf<String>()
        val peersByPkg = mutableMapOf(
            "premium.nokaA" to setOf(UdpPeer("01020304", 53640)),
            "premium.nokaB" to emptySet(),
        )
        val dev = object : AndroidDevice {
            override fun packages() = listOf("premium.nokaA", "premium.nokaB")
            override fun running(pkg: String) = true
            override fun tasks() = ""
            override fun windows() = ""
            override fun surfaces() = ""
            override fun uiTreeXml() = ""
            override fun accessibilityTexts(): Map<String, List<String>>? = null
            override fun udpPeers(pkg: String) = peersByPkg[pkg] ?: emptySet()
            override fun windowChecks(pkg: String, uiXml: String?, tasksText: String?, windowsText: String?, surfaceText: String?) =
                WindowChecks(true, true, true, true)
            override fun displaySize() = 1280 to 720
            override fun nativeFloatingSupported(pkgs: Collection<String>) = false
            override fun freeformSupported() = true
            override fun open(pkg: String, freeform: Boolean, placeId: String, jobId: String) {
                opened.add(Triple(pkg, placeId, jobId))
            }
            override fun close(pkg: String) { closed.add(pkg) }
            override fun resize(pkg: String, bounds: RectBounds, launch: Boolean, placeId: String, jobId: String): Int {
                if (launch) opened.add(Triple(pkg, placeId, jobId))
                return 1
            }
            override fun setFreeformFlags(enabled: Boolean, previousBackup: Map<String, String>?) = emptyMap<String, String>()
            override fun deviceInfo() = "Redfinger Test" to "10"
        }
        var resolverCalls = 0
        val engine = WatchdogEngine(
            storageDir = dir,
            android = dev,
            crypto = crypto,
            shareResolver = { code, cookies ->
                resolverCalls++
                assertTrue(cookies.isNotEmpty())
                when (code) {
                    "2aa85796b6c08147bf2b4eb4e4d3970d" -> ResolvedShareTarget("107573139811370", "998877665544332211")
                    "newworld123456" -> ResolvedShareTarget("107573139811370", "112233445566778899")
                    else -> null
                }
            },
        )
        engine.scan()
        engine.execute(JSONObject().put("action", "set_accounts").put("sealed", sealed))

        // 1) Joining a Share VIP link switches online nokaA (different/unknown prior server) and joins warm nokaB using resolved linkCode.
        val cfg1 = RejoinConfig(enabled = true, placeId = "", jobId = "share-2aa85796b6c08147bf2b4eb4e4d3970d", delayAfterLaunchSec = 0, delayBetweenClonesSec = 0)
        engine.execute(JSONObject().put("action", "set_rejoin_config").put("config", cfg1.toJson()), nowMs = 1_000)
        val msg1 = engine.execute(JSONObject().put("action", "rejoin_all"), nowMs = 2_000)
        assertTrue(msg1.contains("đổi server 1"))
        assertTrue(msg1.contains("join lại không tắt app 1"))
        assertEquals(listOf("premium.nokaA"), closed)
        assertEquals(1, resolverCalls) // 5-min cache reuses resolved Share link across clones
        assertEquals(
            listOf(
                Triple("premium.nokaA", "107573139811370", "998877665544332211"),
                Triple("premium.nokaB", "107573139811370", "998877665544332211"),
            ),
            opened,
        )

        // 2) Once both are online in that exact SVV server, smart rejoin keeps both untouched.
        opened.clear()
        closed.clear()
        peersByPkg["premium.nokaB"] = setOf(UdpPeer("01020304", 53641))
        val msg2 = engine.execute(JSONObject().put("action", "rejoin_all"), nowMs = 5_000)
        assertTrue(msg2.contains("giữ nguyên"))
        assertTrue(opened.isEmpty())
        assertTrue(closed.isEmpty())

        // 3) Pasting a new Share VIP link switches both online clones into the new private server.
        val cfg2 = RejoinConfig(enabled = true, placeId = "", jobId = "share-newworld123456", delayAfterLaunchSec = 0, delayBetweenClonesSec = 0)
        engine.execute(JSONObject().put("action", "set_rejoin_config").put("config", cfg2.toJson()), nowMs = 60_000)
        val msg3 = engine.execute(JSONObject().put("action", "rejoin_all"), nowMs = 61_000)
        assertTrue(msg3.contains("đổi server 2"))
        assertEquals(2, resolverCalls)
        assertEquals(listOf("premium.nokaA", "premium.nokaB"), closed)
        assertEquals(
            listOf(
                Triple("premium.nokaA", "107573139811370", "112233445566778899"),
                Triple("premium.nokaB", "107573139811370", "112233445566778899"),
            ),
            opened,
        )
    }

    @Test
    fun `idle telemetry skips heavy dumpsys and ps queries, reports appRamMb, and persistent root script wraps exit codes`() {
        // 1) Persistent RootShell script + sentinel parser verification.
        val script = RootShell.buildSessionScript("echo ok; false", "__REJOIN_EOF_abc123__")
        assertTrue(script.contains("</dev/null || __rc=\$?"))
        assertTrue(script.contains("'__REJOIN_EOF_abc123__:'\"\$__rc\""))
        assertEquals(0, RootShell.parseSentinelLine("__REJOIN_EOF_abc123__:0", "__REJOIN_EOF_abc123__"))
        assertEquals(127, RootShell.parseSentinelLine("__REJOIN_EOF_abc123__:127", "__REJOIN_EOF_abc123__"))
        assertEquals(null, RootShell.parseSentinelLine("regular output", "__REJOIN_EOF_abc123__"))

        // 2) Self RAM parser reads smaps_rollup Pss / fallback PSS / status VmRSS and serializes appRamMb.
        assertEquals(42, AndroidInspector.parseSelfRamMb("Pss:               42600 kB\nRss: 60000 kB", null))
        assertEquals(39, AndroidInspector.parseSelfRamMb(null, "Name:\trejoin\nVmRSS:\t   39800 kB\n"))
        assertEquals(35, AndroidInspector.parseSelfRamMb(null, "VmRSS:\t   40000 kB", fallbackPssMb = 35))
        val memJson = SystemMemInfo(totalMb = 7190, availMb = 6650, usedMb = 540, appRamMb = 38).toJson()
        assertEquals(38, memJson.getInt("appRamMb"))

        val topPsSample = """
            RSS   NAME
            245760 system_server
            102400 com.google.android.gms
            81920  com.google.android.gms:persistent
            61440  /vendor/bin/surfaceflinger
            38912  com.rejoin.controller
            512    tiny_daemon
        """.trimIndent()
        val topList = AndroidInspector.parseTopProcessesMb(topPsSample, limit = 3)
        assertEquals(listOf("system_server" to 240, "com.google.android.gms" to 180, "surfaceflinger" to 60), topList)

        val dropScript = AndroidInspector.buildTrimMemoryScript(listOf("premium.nokaA"), disableGms = false, enableGms = false)
        assertTrue(dropScript.contains("am send-trim-memory --user 0 'premium.nokaA' RUNNING_LOW"))
        assertTrue(dropScript.contains("echo 3 > /proc/sys/vm/drop_caches"))

        val disableGmsScript = AndroidInspector.buildTrimMemoryScript(emptyList(), disableGms = true, enableGms = false)
        assertTrue(disableGmsScript.contains("pm disable-user --user 0 'com.google.android.gms'"))
        assertTrue(disableGmsScript.contains("am force-stop --user 0 'com.google.android.gms'"))
        assertTrue(disableGmsScript.contains("drop_caches"))

        val enableGmsScript = AndroidInspector.buildTrimMemoryScript(emptyList(), disableGms = false, enableGms = true)
        assertTrue(enableGmsScript.contains("pm enable --user 0 'com.google.android.gms'"))
        assertFalse(enableGmsScript.contains("drop_caches"))

        // 3) Idle telemetry avoids heavy tasks/ps/udp IPC when no clone is running, and scopes ps to alive clones only.
        val dir = tempFolder.newFolder("idle-telemetry")
        val crypto = CryptoStore(dir)
        val runningSet = mutableSetOf<String>()
        var taskCalls = 0
        var rssCalls = 0
        var lastRssPkgs: List<String> = emptyList()
        var peerCalls = 0
        val dev = object : AndroidDevice {
            override fun packages() = listOf("premium.nokaA", "premium.nokaB")
            override fun running(pkg: String) = pkg in runningSet
            override fun runningStates(pkgs: Collection<String>) = pkgs.associateWith { it in runningSet }
            override fun tasks(): String {
                taskCalls++
                return ""
            }
            override fun windows() = ""
            override fun surfaces() = ""
            override fun uiTreeXml() = ""
            override fun accessibilityTexts(): Map<String, List<String>>? = null
            override fun udpPeers(pkg: String) = emptySet<UdpPeer>()
            override fun allUdpPeers(pkgs: Collection<String>): Map<String, Set<UdpPeer>> {
                peerCalls++
                return pkgs.associateWith { emptySet() }
            }
            override fun processRssMb(pkgs: Collection<String>): Map<String, Int> {
                rssCalls++
                lastRssPkgs = pkgs.toList()
                return pkgs.associateWith { 450 }
            }
            override fun windowChecks(pkg: String, uiXml: String?, tasksText: String?, windowsText: String?, surfaceText: String?) =
                WindowChecks(true, true, true, true)
            override fun displaySize() = 1280 to 720
            override fun freeformSupported() = true
            override fun open(pkg: String, freeform: Boolean, placeId: String, jobId: String) {}
            override fun close(pkg: String) {}
            override fun resize(pkg: String, bounds: RectBounds, launch: Boolean, placeId: String, jobId: String) = 1
            override fun setFreeformFlags(enabled: Boolean, previousBackup: Map<String, String>?) = emptyMap<String, String>()
            override fun deviceInfo() = "Redfinger Test" to "10"
        }
        val engine = WatchdogEngine(storageDir = dir, android = dev, crypto = crypto)
        engine.scan()

        // No clones running -> zero tasks(), zero ps(), zero udpPeers() calls!
        val idleInputs = engine.collectTelemetryInputs(engine.profiles.keys, includeDiag = false)
        assertEquals(0, taskCalls)
        assertEquals(0, rssCalls)
        assertEquals(0, peerCalls)
        assertTrue(idleInputs.rssMap.isEmpty())

        // One clone running -> tasks/ps/udp run and only query the running package.
        runningSet.add("premium.nokaA")
        val activeInputs = engine.collectTelemetryInputs(engine.profiles.keys, includeDiag = false)
        assertEquals(1, taskCalls)
        assertEquals(1, rssCalls)
        assertEquals(1, peerCalls)
        assertEquals(listOf("premium.nokaA"), lastRssPkgs)
        assertEquals(450, activeInputs.rssMap["premium.nokaA"])
    }

    @Test
    fun `extracts SQLite cookies, tracks logged_in vs logged_out, and restores backed-up cookies across Noka ARX reinstall`() {
        val dir = tempFolder.newFolder("cookie-db-backup-arx")
        val crypto = CryptoStore(dir)
        val installedPkgs = mutableListOf("premium.nokaA", "premium.nokaB")
        val probes = mutableMapOf(
            "premium.nokaA" to CookieInstaller.SqliteCookieProbe(
                supported = true,
                hasDb = true,
                cookieValue = "_|WARNING:cookie_from_db_1",
                cookieStatus = "valid",
                username = "PlayerOne",
            ),
            "premium.nokaB" to CookieInstaller.SqliteCookieProbe(
                supported = true,
                hasDb = false,
            ),
        )
        val injected = mutableListOf<Pair<String, String>>()
        val opened = mutableListOf<String>()
        val accMap = mutableMapOf<String, List<String>>()
        val dev = object : AndroidDevice {
            override fun packages() = installedPkgs.toList()
            override fun running(pkg: String) = pkg in accMap
            override fun tasks() = ""
            override fun windows() = ""
            override fun surfaces() = ""
            override fun uiTreeXml() = ""
            override fun accessibilityTexts(): Map<String, List<String>>? = accMap.takeIf { it.isNotEmpty() }
            override fun probeCookieDb(pkg: String, verifyRemote: Boolean) =
                probes[pkg] ?: CookieInstaller.SqliteCookieProbe(supported = true, hasDb = false)
            override fun udpPeers(pkg: String) = emptySet<UdpPeer>()
            override fun windowChecks(pkg: String, uiXml: String?, tasksText: String?, windowsText: String?, surfaceText: String?) =
                WindowChecks(true, true, true, true)
            override fun displaySize() = 1280 to 720
            override fun freeformSupported() = true
            override fun open(pkg: String, freeform: Boolean, placeId: String, jobId: String) {
                opened.add(pkg)
            }
            override fun close(pkg: String) {}
            override fun resize(pkg: String, bounds: RectBounds, launch: Boolean, placeId: String, jobId: String): Int {
                if (launch) opened.add(pkg)
                return 1
            }
            override fun setFreeformFlags(enabled: Boolean, previousBackup: Map<String, String>?) = emptyMap<String, String>()
            override fun deviceInfo() = "Redfinger Test" to "10"
        }
        val engine = WatchdogEngine(
            storageDir = dir,
            android = dev,
            crypto = crypto,
            cookieWriter = { acc ->
                injected.add(acc.packageName to acc.cookie)
                CookieInstaller.InstallResult("valid", "Đã nạp cookie vào SQLite (${acc.username}).")
            },
        )

        // 1) Status deep check reads SQLite DBs: nokaA is logged_in and backed up; nokaB has empty/missing DB -> logged_out.
        engine.scan()
        val statusMsg = engine.execute(JSONObject().put("action", "status").put("force", true))
        assertTrue(statusMsg.contains("1 đã đăng nhập"))
        assertTrue(statusMsg.contains("1 chưa đăng nhập"))
        assertEquals("logged_in", engine.profiles["premium.nokaA"]?.loginStatus)
        assertEquals("PlayerOne", engine.profiles["premium.nokaA"]?.username)
        assertEquals("_|WARNING:cookie_from_db_1", engine.accounts["premium.nokaA"]?.cookie)
        assertEquals("logged_out", engine.profiles["premium.nokaB"]?.loginStatus)
        assertEquals("none", engine.profiles["premium.nokaB"]?.sqliteStatus)

        // 2) Vietnamese Roblox landing screen ("Tạo Tài khoản" + "Đăng nhập") marks logged_out and pauses watchdog safely.
        accMap["premium.nokaB"] = listOf("Tạo Tài khoản", "Đăng nhập")
        engine.profiles["premium.nokaB"]?.enabled = true
        engine.execute(
            JSONObject().put("action", "set_rejoin_config").put(
                "config",
                RejoinConfig(enabled = true, placeId = "107573139811370", bootGraceSec = 10, checkIntervalSec = 5, delayAfterLaunchSec = 0, delayBetweenClonesSec = 0).toJson(),
            ),
        )
        engine.watchdog(50_000)
        assertEquals("logged_out", engine.profiles["premium.nokaB"]?.loginStatus)
        assertEquals("auth_required", engine.profiles["premium.nokaB"]?.healthState)

        // 3) User switches from Noka PREMIUM to newly installed Noka ARX (new package names, empty SQLite DBs).
        installedPkgs.clear()
        installedPkgs.addAll(listOf("arx.nokaA", "arx.nokaB"))
        probes.clear()
        accMap.clear()
        engine.scan()
        assertFalse("premium.nokaA" in engine.profiles)
        assertTrue("arx.nokaA" in engine.profiles)
        assertEquals(1, engine.profiles["arx.nokaA"]?.slot)
        assertEquals("logged_out", engine.profiles["arx.nokaA"]?.loginStatus)
        assertEquals("_|WARNING:cookie_from_db_1", engine.accounts["arx.nokaA"]?.cookie)
        assertEquals("PlayerOne", engine.profiles["arx.nokaA"]?.username)

        // 4) One click login_all injects the backed-up SQLite cookie into fresh arx.nokaA and opens it logged in.
        val loginMsg = engine.execute(JSONObject().put("action", "login_all"), nowMs = 60_000)
        assertTrue(loginMsg.contains("PlayerOne"))
        assertEquals(listOf("arx.nokaA" to "_|WARNING:cookie_from_db_1"), injected)
        assertEquals(listOf("arx.nokaA"), opened)
        assertEquals("logged_in", engine.profiles["arx.nokaA"]?.loginStatus)

        // 5) SqliteColumnSpec auto-fills any unfamiliar NOT NULL WebView columns cleanly.
        val defaults = CookieInstaller.missingRequiredDefaults(
            existingKeys = setOf("value", "host_key"),
            specs = listOf(
                CookieInstaller.SqliteColumnSpec("value", "TEXT", notNull = true, hasDefault = false),
                CookieInstaller.SqliteColumnSpec("source_type", "INTEGER", notNull = true, hasDefault = false),
                CookieInstaller.SqliteColumnSpec("extra_tag", "TEXT", notNull = true, hasDefault = false),
                CookieInstaller.SqliteColumnSpec("optional_col", "TEXT", notNull = false, hasDefault = false),
            ),
        )
        assertEquals(0, defaults["source_type"])
        assertEquals("", defaults["extra_tag"])
        assertFalse(defaults.containsKey("value"))
        assertFalse(defaults.containsKey("optional_col"))

        // 6) buildCloseAllScript launches parallel force-stop across all 6 clones in a single shell invocation.
        val closeAllCmd = AndroidInspector.buildCloseAllScript(
            listOf("premium.nokaA", "premium.nokaB", "premium.nokaC", "premium.nokaD", "premium.nokaE", "premium.nokaF"),
        )
        assertTrue(closeAllCmd.contains("am force-stop --user 0 'premium.nokaA' >/dev/null 2>&1 &"))
        assertTrue(closeAllCmd.contains("am force-stop --user 0 'premium.nokaF' >/dev/null 2>&1 & wait"))
    }

    @Test
    fun `locked account detection logs out wipes cookies moves to separate list and blocks relogin`() {
        val dir = tempFolder.newFolder("locked-quarantine")
        val crypto = CryptoStore(dir)
        val installedPkgs = mutableListOf("premium.nokaA", "premium.nokaB")
        val probes = mutableMapOf(
            "premium.nokaA" to CookieInstaller.SqliteCookieProbe(
                supported = true,
                hasDb = true,
                cookieValue = "_|WARNING:cookie_locked_1",
                cookieStatus = "valid",
                username = "LockedUserA",
            ),
            "premium.nokaB" to CookieInstaller.SqliteCookieProbe(
                supported = true,
                hasDb = true,
                cookieValue = "_|WARNING:cookie_banned_2",
                cookieStatus = "locked",
                username = "BannedUserB",
                lockReason = "Roblox: Ban 7 Days",
            ),
        )
        val accMap = mutableMapOf<String, List<String>>()
        val closed = mutableListOf<String>()
        val clearedCookies = mutableListOf<String>()
        val injected = mutableListOf<String>()

        // 1) Pure Roblox API & UI lock parsers.
        assertEquals(
            "locked",
            AndroidInspector.inspectUiTexts(listOf("Account Deleted", "Moderator Note", "Log Out"), emptyList()),
        )
        assertEquals(
            "auth_required",
            AndroidInspector.inspectUiTexts(listOf("Arkose Labs", "Verify you are human"), emptyList()),
        )
        assertNotNull(CookieInstaller.parseNotApprovedReason("""{"punishmentId":123,"punishmentTypeDescription":"Ban 7 Days"}"""))
        assertNull(CookieInstaller.parseNotApprovedReason("""{"punishmentTypeDescription":"Warn"}"""))
        assertNull(CookieInstaller.parseNotApprovedReason("{}"))
        assertNotNull(CookieInstaller.parseAuthenticatedErrorLockReason(403, """{"errors":[{"message":"User is moderated."}]}"""))
        assertTrue(CookieInstaller.parseUserBannedFlag("""{"id":1,"isBanned":true}"""))
        assertFalse(CookieInstaller.parseUserBannedFlag("""{"id":1,"isBanned":false}"""))

        val dev = object : AndroidDevice {
            override fun packages() = installedPkgs.toList()
            override fun running(pkg: String) = pkg in accMap
            override fun tasks() = ""
            override fun windows() = ""
            override fun surfaces() = ""
            override fun uiTreeXml() = ""
            override fun accessibilityTexts(): Map<String, List<String>>? = accMap.takeIf { it.isNotEmpty() }
            override fun probeCookieDb(pkg: String, verifyRemote: Boolean): CookieInstaller.SqliteCookieProbe {
                val p = probes[pkg] ?: return CookieInstaller.SqliteCookieProbe(supported = true, hasDb = false)
                return if (verifyRemote) {
                    p
                } else {
                    p.copy(
                        cookieStatus = if (p.hasDb && p.cookieValue.isNotEmpty()) "unverified" else "none",
                        username = "",
                        lockReason = "",
                    )
                }
            }
            override fun clearPackageCookies(pkg: String): Boolean {
                clearedCookies.add(pkg)
                probes[pkg] = CookieInstaller.SqliteCookieProbe(supported = true, hasDb = false)
                return true
            }
            override fun udpPeers(pkg: String) = emptySet<UdpPeer>()
            override fun windowChecks(pkg: String, uiXml: String?, tasksText: String?, windowsText: String?, surfaceText: String?) =
                WindowChecks(true, true, true, true)
            override fun displaySize() = 1280 to 720
            override fun freeformSupported() = true
            override fun open(pkg: String, freeform: Boolean, placeId: String, jobId: String) {}
            override fun close(pkg: String) {
                closed.add(pkg)
                accMap.remove(pkg)
            }
            override fun resize(pkg: String, bounds: RectBounds, launch: Boolean, placeId: String, jobId: String) = 1
            override fun setFreeformFlags(enabled: Boolean, previousBackup: Map<String, String>?) = emptyMap<String, String>()
            override fun deviceInfo() = "Redfinger Test" to "12"
        }

        val engine = WatchdogEngine(
            storageDir = dir,
            android = dev,
            crypto = crypto,
            cookieWriter = { acc ->
                injected.add(acc.packageName)
                CookieInstaller.InstallResult("valid", "OK")
            },
        )
        engine.scan()

        // 2) Deep status detects BannedUserB in SQLite (status="locked") -> logs out, wipes DB, moves to lockedAccounts.
        val statusMsg = engine.execute(JSONObject().put("action", "status").put("force", true))
        assertTrue(statusMsg.contains("1 acc bị khóa"))
        assertTrue("premium.nokaB" in closed)
        assertTrue("premium.nokaB" in clearedCookies)
        assertFalse("premium.nokaB" in engine.accounts)
        assertEquals("", engine.profiles["premium.nokaB"]?.username)
        assertEquals("logged_out", engine.profiles["premium.nokaB"]?.loginStatus)
        assertEquals(false, engine.profiles["premium.nokaB"]?.autoReopen)
        assertEquals(1, engine.lockedAccounts.size)
        assertTrue(engine.lockedAccounts.values.any { it.username == "BannedUserB" })

        // 3) Live Watchdog detects Account Deleted UI on LockedUserA -> closes, clears cookies, quarantines.
        closed.clear()
        clearedCookies.clear()
        accMap["premium.nokaA"] = listOf("Account Deleted", "Moderator Note", "Offensive Item", "Log Out")
        engine.profiles["premium.nokaA"]?.enabled = true
        engine.execute(
            JSONObject().put("action", "set_rejoin_config").put(
                "config",
                RejoinConfig(enabled = true, placeId = "107573139811370", checkIntervalSec = 5).toJson(),
            ),
        )
        engine.watchdog(50_000)
        assertTrue("premium.nokaA" in closed)
        assertTrue("premium.nokaA" in clearedCookies)
        assertFalse("premium.nokaA" in engine.accounts)
        assertEquals("", engine.profiles["premium.nokaA"]?.username)
        assertEquals(false, engine.profiles["premium.nokaA"]?.enabled)
        assertEquals(2, engine.lockedAccounts.size)

        // 4) Telemetry exposes lockedAccounts safely without leaking cookieHash, and blocks re-importing same locked user/cookie.
        val tele = engine.buildTelemetry(includeDiag = false)
        val teleLocked = tele.getJSONArray("lockedAccounts")
        assertEquals(2, teleLocked.length())
        assertFalse(teleLocked.getJSONObject(0).has("cookieHash"))

        val fakeSealed = sealTestAccounts(
            crypto,
            listOf(
                mapOf("package" to "premium.nokaA", "username" to "LockedUserA", "password" to "pass123", "cookie" to "_|WARNING:cookie_locked_1"),
            ),
        )
        var blockedImport = false
        try {
            engine.execute(JSONObject().put("action", "set_accounts").put("sealed", fakeSealed))
        } catch (e: AgentException) {
            blockedImport = e.message?.contains("bị khóa") == true
        }
        assertTrue(blockedImport)

        // 5) Even across restart + package rename (Noka ARX), quarantined accounts stay in lockedAccounts & never inherit or login.
        installedPkgs.clear()
        installedPkgs.addAll(listOf("arx.nokaA", "arx.nokaB"))
        val reloaded = WatchdogEngine(storageDir = dir, android = dev, crypto = crypto)
        assertEquals(2, reloaded.lockedAccounts.size)
        reloaded.scan()
        assertFalse("arx.nokaA" in reloaded.accounts)
        assertFalse("arx.nokaB" in reloaded.accounts)
        assertTrue(injected.isEmpty())

        // 6) Explicit manage_locked unblocks the account so it can be assigned again.
        val lockId = reloaded.lockedAccounts.values.first { it.username == "LockedUserA" }.id
        val unlockMsg = reloaded.execute(JSONObject().put("action", "manage_locked").put("targetId", lockId))
        assertTrue(unlockMsg.contains("LockedUserA"))
        assertEquals(1, reloaded.lockedAccounts.size)
        val okMsg = reloaded.execute(
            JSONObject().put("action", "set_accounts").put(
                "sealed",
                sealTestAccounts(
                    crypto,
                    listOf(
                        mapOf("package" to "arx.nokaA", "username" to "LockedUserA", "password" to "pass123", "cookie" to "_|WARNING:cookie_new"),
                    ),
                ),
            ),
        )
        assertTrue(okMsg.contains("Đã lưu"))
        assertTrue("arx.nokaA" in reloaded.accounts)

        // 7) Live login encountering CookieInstaller.LockedAccountException quarantines & wipes cookies immediately.
        closed.clear()
        clearedCookies.clear()
        val throwingEngine = WatchdogEngine(
            storageDir = dir,
            android = dev,
            crypto = crypto,
            cookieWriter = {
                throw CookieInstaller.LockedAccountException("Roblox: Account Terminated", "LockedUserA")
            },
        )
        val loginLockMsg = throwingEngine.execute(JSONObject().put("action", "login").put("package", "arx.nokaA"))
        assertTrue(loginLockMsg.contains("bị khóa"))
        assertTrue("arx.nokaA" in closed)
        assertTrue("arx.nokaA" in clearedCookies)
        assertFalse("arx.nokaA" in throwingEngine.accounts)
        assertEquals(2, throwingEngine.lockedAccounts.size)
    }

    @Test
    fun `spare account pool checks status quarantines locked spares and replaces quarantined slots automatically or on demand`() {
        val dir = tempFolder.newFolder("spare-pool")
        val crypto = CryptoStore(dir)
        val installedPkgs = listOf("premium.nokaA", "premium.nokaB")
        val probes = mutableMapOf(
            "premium.nokaB" to CookieInstaller.SqliteCookieProbe(
                supported = true,
                hasDb = true,
                cookieValue = "_|WARNING:cookie_banned_cloneB",
                cookieStatus = "locked",
                username = "BannedCloneB",
                lockReason = "Roblox: User is moderated",
            ),
        )
        val opened = mutableListOf<String>()
        val closed = mutableListOf<String>()
        val cleared = mutableListOf<String>()
        val injected = mutableListOf<Pair<String, String>>()
        val filledUsers = mutableListOf<String>()

        val dev = object : AndroidDevice {
            override fun packages() = installedPkgs
            override fun running(pkg: String) = pkg in opened
            override fun tasks() = ""
            override fun windows() = ""
            override fun surfaces() = ""
            override fun uiTreeXml() = ""
            override fun accessibilityTexts(): Map<String, List<String>>? = null
            override fun probeCookieDb(pkg: String, verifyRemote: Boolean): CookieInstaller.SqliteCookieProbe {
                val p = probes[pkg] ?: return CookieInstaller.SqliteCookieProbe(supported = true, hasDb = false)
                return if (verifyRemote) {
                    p
                } else {
                    p.copy(cookieStatus = if (p.hasDb && p.cookieValue.isNotEmpty()) "unverified" else "none", username = "", lockReason = "")
                }
            }
            override fun clearPackageCookies(pkg: String): Boolean {
                cleared.add(pkg)
                probes[pkg] = CookieInstaller.SqliteCookieProbe(supported = true, hasDb = false)
                return true
            }
            override fun udpPeers(pkg: String) = emptySet<UdpPeer>()
            override fun windowChecks(pkg: String, uiXml: String?, tasksText: String?, windowsText: String?, surfaceText: String?) =
                WindowChecks(true, true, true, true)
            override fun displaySize() = 1280 to 720
            override fun freeformSupported() = true
            override fun open(pkg: String, freeform: Boolean, placeId: String, jobId: String) {
                opened.add(pkg)
            }
            override fun close(pkg: String) {
                closed.add(pkg)
                opened.remove(pkg)
            }
            override fun resize(pkg: String, bounds: RectBounds, launch: Boolean, placeId: String, jobId: String) = 1
            override fun setFreeformFlags(enabled: Boolean, previousBackup: Map<String, String>?) = emptyMap<String, String>()
            override fun deviceInfo() = "Redfinger Test" to "12"
        }

        val engine = WatchdogEngine(
            storageDir = dir,
            android = dev,
            crypto = crypto,
            cookieWriter = { acc ->
                injected.add(acc.packageName to acc.cookie)
                probes[acc.packageName] = CookieInstaller.SqliteCookieProbe(
                    supported = true,
                    hasDb = true,
                    cookieValue = acc.cookie,
                    cookieStatus = "valid",
                    username = acc.username,
                )
                CookieInstaller.InstallResult("valid", "OK")
            },
            loginFiller = { acc ->
                filledUsers.add("${acc.packageName}:${acc.username}")
                FillLoginResult("logged_in", "OK")
            },
            spareChecker = { ck ->
                when (ck.trim()) {
                    "_|WARNING:spare_good_1" -> CookieInstaller.AccountCheckResult("valid", "SpareGood1")
                    "_|WARNING:spare_locked_2" -> CookieInstaller.AccountCheckResult("locked", "SpareLocked2", "Roblox: Account Deleted")
                    "_|WARNING:spare_expired_3" -> CookieInstaller.AccountCheckResult("invalid", "", "HTTP 401")
                    else -> CookieInstaller.AccountCheckResult("unverified", "")
                }
            },
        )
        engine.scan()

        // 1) Import spare pool via E2EE add_spares (no clone-package requirement).
        val sparesSealed = sealTestAccounts(
            crypto,
            listOf(
                mapOf("package" to "", "username" to "SpareExpired3", "password" to "", "cookie" to "_|WARNING:spare_expired_3"),
                mapOf("package" to "", "username" to "SpareLocked2", "password" to "", "cookie" to "_|WARNING:spare_locked_2"),
                mapOf("package" to "", "username" to "", "password" to "", "cookie" to "_|WARNING:spare_good_1"),
                mapOf("package" to "", "username" to "SparePass4", "password" to "pass444", "cookie" to ""),
            ),
        )
        val addMsg = engine.execute(JSONObject().put("action", "add_spares").put("sealed", sparesSealed))
        assertTrue(addMsg.contains("Đã thêm 4 acc"))
        assertEquals(4, engine.spareAccounts.size)

        // 2) check_spares validates each cookie, quarantines SpareLocked2 directly to lockedAccounts, marks expired & valid.
        val checkMsg = engine.execute(JSONObject().put("action", "check_spares"))
        assertTrue(checkMsg.contains("2/3 acc dùng được"))
        assertTrue(checkMsg.contains("1 cookie sống"))
        assertTrue(checkMsg.contains("đã loại 1 bị khóa"))
        assertEquals(3, engine.spareAccounts.size)
        assertTrue(engine.lockedAccounts.values.any { it.username == "SpareLocked2" })

        val tele = engine.buildTelemetry(includeDiag = false)
        assertTrue(tele.getBoolean("autoReplaceLocked"))
        val teleSpares = tele.getJSONArray("spareAccounts")
        assertEquals(3, teleSpares.length())
        for (i in 0 until teleSpares.length()) {
            val row = teleSpares.getJSONObject(i)
            assertFalse(row.has("cookie"))
            assertFalse(row.has("password"))
        }

        // 3) Deep status catches BannedCloneB on nokaB -> quarantines it AND auto-replaces with SpareGood1!
        val statusMsg = engine.execute(JSONObject().put("action", "status").put("force", true))
        assertTrue(statusMsg.contains("1 acc bị khóa"))
        assertTrue(statusMsg.contains("SpareGood1"))
        assertTrue("premium.nokaB" in cleared)
        assertEquals("SpareGood1", engine.profiles["premium.nokaB"]?.username)
        assertEquals("logged_in", engine.profiles["premium.nokaB"]?.loginStatus)
        assertTrue("premium.nokaB" in opened)
        assertEquals(listOf("premium.nokaB" to "_|WARNING:spare_good_1"), injected)
        assertTrue(engine.lockedAccounts.values.any { it.username == "BannedCloneB" })
        assertEquals(2, engine.spareAccounts.size)

        // 4) Manual replace_from_spares fills empty nokaA with SparePass4 (skipping expired SpareExpired3).
        val repMsg = engine.execute(JSONObject().put("action", "replace_from_spares"))
        assertTrue(repMsg.contains("SparePass4"))
        assertEquals("SparePass4", engine.profiles["premium.nokaA"]?.username)
        assertEquals(listOf("premium.nokaA:SparePass4"), filledUsers)
        assertEquals("logged_in", engine.profiles["premium.nokaA"]?.loginStatus)
        assertEquals(1, engine.spareAccounts.size)

        // 5) Reload persists remaining spare & clean_invalid removes expired SpareExpired3.
        val reloaded = WatchdogEngine(storageDir = dir, android = dev, crypto = crypto)
        assertEquals(1, reloaded.spareAccounts.size)
        assertEquals("invalid", reloaded.spareAccounts.values.first().status)
        val purgeMsg = reloaded.execute(JSONObject().put("action", "manage_spares").put("targetId", "__invalid__"))
        assertTrue(purgeMsg.contains("Đã xóa 1 acc hết hạn"))
        assertEquals(0, reloaded.spareAccounts.size)
    }

    @Test
    fun `add_spares auto-fills waiting empty slots and logged-out open works even when slot exceeds grid`() {
        val dir = tempFolder.newFolder("autofill-and-open")
        val crypto = CryptoStore(dir)
        val launchedTargets = mutableListOf<Pair<String, String>>()
        val injected = mutableListOf<String>()

        val dev = object : AndroidDevice {
            override fun packages() = listOf("premium.nokaA", "premium.nokaB")
            override fun running(pkg: String) = false
            override fun tasks() = ""
            override fun windows() = ""
            override fun surfaces() = ""
            override fun uiTreeXml() = ""
            override fun accessibilityTexts(): Map<String, List<String>>? = null
            override fun probeCookieDb(pkg: String, verifyRemote: Boolean) =
                CookieInstaller.SqliteCookieProbe(supported = true, hasDb = false)
            override fun udpPeers(pkg: String) = emptySet<UdpPeer>()
            override fun windowChecks(pkg: String, uiXml: String?, tasksText: String?, windowsText: String?, surfaceText: String?) =
                WindowChecks(true, true, true, true)
            override fun displaySize() = 1280 to 720
            override fun freeformSupported() = true
            override fun open(pkg: String, freeform: Boolean, placeId: String, jobId: String) {
                launchedTargets.add(pkg to placeId)
            }
            override fun close(pkg: String) {}
            override fun resize(pkg: String, bounds: RectBounds, launch: Boolean, placeId: String, jobId: String): Int {
                if (launch) launchedTargets.add(pkg to placeId)
                return 1
            }
            override fun setFreeformFlags(enabled: Boolean, previousBackup: Map<String, String>?) = emptyMap<String, String>()
            override fun deviceInfo() = "Redfinger Test" to "12"
        }

        val engine = WatchdogEngine(
            storageDir = dir,
            android = dev,
            crypto = crypto,
            cookieWriter = { acc ->
                injected.add(acc.username)
                CookieInstaller.InstallResult("valid", "OK")
            },
            spareChecker = { _ ->
                CookieInstaller.AccountCheckResult("valid", "AutoSpareUser")
            },
        )
        engine.scan()
        engine.grid = GridSettings(rows = 1, cols = 1, gap = 4, top = 24, bottom = 44)
        engine.execute(
            JSONObject().put("action", "set_rejoin_config").put(
                "config",
                RejoinConfig(enabled = false, placeId = "104067066727140", delayAfterLaunchSec = 0, delayBetweenClonesSec = 0).toJson(),
            ),
        )

        // 1) Opening logged-out slot=2 while grid=1x1 does not throw and opens login launcher (placeId="").
        val openMsg = engine.execute(JSONObject().put("action", "open").put("package", "premium.nokaB"), nowMs = 10_000)
        assertTrue(openMsg.contains("Đã mở"))
        assertEquals(listOf("premium.nokaB" to ""), launchedTargets)

        // 2) add_spares with enabled=true immediately auto-fills empty slots without waiting for another click.
        launchedTargets.clear()
        val addMsg = engine.execute(
            JSONObject()
                .put("action", "add_spares")
                .put("enabled", true)
                .put(
                    "sealed",
                    sealTestAccounts(
                        crypto,
                        listOf(
                            mapOf("package" to "", "username" to "AutoSpareUser", "password" to "", "cookie" to "_|WARNING:auto_1"),
                        ),
                    ),
                ),
            nowMs = 20_000,
        )
        assertTrue(addMsg.contains("Tự thay"))
        assertEquals(listOf("AutoSpareUser"), injected)
        assertEquals("AutoSpareUser", engine.profiles["premium.nokaA"]?.username)
        assertTrue(launchedTargets.any { it.first == "premium.nokaA" && it.second == "104067066727140" })
    }

    @Test
    fun `replace_from_spares replaces expired HTTP 401 cookie slot even when account record is still attached`() {
        val dir = tempFolder.newFolder("replace-expired-cookie")
        val crypto = CryptoStore(dir)
        val launched = mutableListOf<String>()

        val dev = object : AndroidDevice {
            override fun packages() = listOf("premium.nokaA", "premium.nokaD")
            override fun running(pkg: String) = true
            override fun tasks() = ""
            override fun windows() = ""
            override fun surfaces() = ""
            override fun uiTreeXml() = ""
            override fun accessibilityTexts(): Map<String, List<String>>? = null
            override fun udpPeers(pkg: String) = if (pkg == "premium.nokaA") setOf(UdpPeer("01020304", 53640)) else emptySet()
            override fun windowChecks(pkg: String, uiXml: String?, tasksText: String?, windowsText: String?, surfaceText: String?) =
                WindowChecks(true, true, true, true)
            override fun displaySize() = 1280 to 720
            override fun freeformSupported() = true
            override fun open(pkg: String, freeform: Boolean, placeId: String, jobId: String) { launched.add(pkg) }
            override fun close(pkg: String) {}
            override fun resize(pkg: String, bounds: RectBounds, launch: Boolean, placeId: String, jobId: String): Int {
                if (launch) launched.add(pkg)
                return 1
            }
            override fun setFreeformFlags(enabled: Boolean, previousBackup: Map<String, String>?) = emptyMap<String, String>()
            override fun deviceInfo() = "Redfinger Test" to "12"
        }

        val engine = WatchdogEngine(
            storageDir = dir,
            android = dev,
            crypto = crypto,
            cookieWriter = { acc ->
                if (acc.cookie == "_|WARNING:dead_401") {
                    throw AgentException("Roblox xác nhận cookie đã hết hạn hoặc không hợp lệ (HTTP 401).")
                }
                CookieInstaller.InstallResult("valid", "OK")
            },
            spareChecker = { _ -> CookieInstaller.AccountCheckResult("valid", "FreshSpareUser") },
        )
        engine.scan()
        engine.execute(
            JSONObject().put("action", "set_accounts").put(
                "sealed",
                sealTestAccounts(
                    crypto,
                    listOf(
                        mapOf("package" to "premium.nokaA", "username" to "HealthyUser", "password" to "", "cookie" to "_|WARNING:good_a"),
                        mapOf("package" to "premium.nokaD", "username" to "DeadCookieUser", "password" to "pw", "cookie" to "_|WARNING:dead_401"),
                    ),
                ),
            ),
        )
        try {
            engine.execute(JSONObject().put("action", "login").put("package", "premium.nokaD"))
            org.junit.Assert.fail("Expected HTTP 401 failure")
        } catch (_: AgentException) {
        }
        assertEquals("invalid", engine.profiles["premium.nokaD"]?.cookieStatus)
        assertEquals("logged_out", engine.profiles["premium.nokaD"]?.loginStatus)

        engine.execute(
            JSONObject()
                .put("action", "add_spares")
                .put("enabled", false)
                .put(
                    "sealed",
                    sealTestAccounts(
                        crypto,
                        listOf(mapOf("package" to "", "username" to "FreshSpareUser", "password" to "", "cookie" to "_|WARNING:fresh_spare")),
                    ),
                ),
        )
        assertEquals(1, engine.spareAccounts.size)

        val repMsg = engine.execute(JSONObject().put("action", "replace_from_spares"), nowMs = 30_000)
        assertTrue(repMsg.contains("FreshSpareUser"))
        assertEquals("FreshSpareUser", engine.profiles["premium.nokaD"]?.username)
        assertEquals("valid", engine.profiles["premium.nokaD"]?.cookieStatus)
        assertEquals(0, engine.spareAccounts.size)
        assertTrue(launched.contains("premium.nokaD"))
    }
}
