package com.rejoin.controller

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import org.json.JSONObject
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.File
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

data class RectBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun centerInside(outer: RectBounds): Boolean {
        val cx = (left + right) / 2
        val cy = (top + bottom) / 2
        return cx in outer.left..outer.right && cy in outer.top..outer.bottom
    }
}

data class WindowChecks(
    val taskList: Boolean?,
    val windowManager: Boolean?,
    val surfaces: Boolean?,
    val screenTree: Boolean?,
) {
    fun evaluate(): Pair<Boolean, Boolean> {
        val list = listOf(taskList, windowManager, surfaces, screenTree)
        if (list.any { it == true }) return false to true
        if (list.any { it == null }) return false to false
        return true to true
    }
}

data class UdpPeer(val addrHex: String, val port: Int)

data class TaskPlacement(
    val pkg: String,
    val taskId: Int,
    val stackId: Int?,
    val bounds: RectBounds?,
    val freeform: Boolean,
)

data class WindowFrameInfo(
    val frame: RectBounds?,
    val containing: RectBounds?,
    val shownPos: String?,
)

enum class NokaBarButton {
    MINIMIZE,
    MAXIMIZE_RESTORE,
    CLOSE,
}

data class NokaBarLayout(
    val contentFrame: RectBounds,
    val barRect: RectBounds,
    val titleDragPoint: Pair<Int, Int>,
    val minimizeTap: Pair<Int, Int>,
    val maximizeTap: Pair<Int, Int>,
    val closeTap: Pair<Int, Int>,
)

data class InputWindowSet(
    val mainFrame: RectBounds?,
    val titleBar: RectBounds?,
    val leftBorder: RectBounds?,
    val rightBorder: RectBounds?,
    val bottomBorder: RectBounds?,
)

object AndroidInspector {
    private val HIST_RE = Regex("""\bHist\s+#\d+:\s+ActivityRecord\{""")
    private val TASK_PKG_RE = Regex("""\bu0\s+((?:[A-Za-z][A-Za-z0-9_]*\.)*[A-Za-z0-9_]*(?:noka|roblox|arceus)[A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)*)/[^\s}]+\s+t(\d+)\b""", RegexOption.IGNORE_CASE)
    private val TASK_SPLIT_RE = Regex("""(?m)(?=^[ \t]*\*[ \t]*(?:Task|TaskRecord)\{)""")
    private val STACK_SPLIT_RE = Regex("""(?m)(?=^[ \t]*Stack\s+#\d+:)""")
    private val STACK_ID_RE = Regex("""\bStackId=(\d+)\b""")
    private val STACK_HEADER_ID_RE = Regex("""Stack\s+#(\d+):""")
    private val BOUNDS_RECT_RE = Regex("""(?:mBounds|bounds)=Rect\((-?\d+),\s*(-?\d+)\s*-\s*(-?\d+),\s*(-?\d+)\)""")
    private val BOUNDS_BRACKET_RE = Regex("""(?:mBounds|bounds)=\[(-?\d+),\s*(-?\d+)\]\[(-?\d+),\s*(-?\d+)\]""")
    private val STACK_LIST_HEADER_RE = Regex("""^\s*Stack\s+id=(\d+)\b""")
    private val STACK_LIST_TASK_RE = Regex("""^\s*taskId=(\d+):\s*([A-Za-z0-9_.]+)/""")
    private val BRACKET_PAIR_RE = Regex("""\[(-?\d+),\s*(-?\d+)\]\[(-?\d+),\s*(-?\d+)\]""")

    private fun parseBoundsFromText(text: String): RectBounds? {
        val rm = BOUNDS_RECT_RE.find(text)
        if (rm != null) {
            return RectBounds(
                rm.groupValues[1].toInt(),
                rm.groupValues[2].toInt(),
                rm.groupValues[3].toInt(),
                rm.groupValues[4].toInt(),
            )
        }
        val bm = BOUNDS_BRACKET_RE.find(text)
        if (bm != null) {
            return RectBounds(
                bm.groupValues[1].toInt(),
                bm.groupValues[2].toInt(),
                bm.groupValues[3].toInt(),
                bm.groupValues[4].toInt(),
            )
        }
        return null
    }

    fun parseDisplaySize(wmSizeOut: String?, dumpsysDisplayOut: String?, dumpsysWindowDisplaysOut: String?): Pair<Int, Int>? {
        if (!dumpsysWindowDisplaysOut.isNullOrEmpty()) {
            val cur = Regex("""\bcur=(\d+)x(\d+)\b""").find(dumpsysWindowDisplaysOut)
            if (cur != null) {
                val w = cur.groupValues[1].toInt()
                val h = cur.groupValues[2].toInt()
                if (w > 0 && h > 0) return w to h
            }
        }
        if (!dumpsysDisplayOut.isNullOrEmpty()) {
            val real = Regex("""mDisplayInfo=DisplayInfo\{[^\n]*?\breal\s+(\d+)\s*x\s*(\d+)""").find(dumpsysDisplayOut)
            if (real != null) {
                val w = real.groupValues[1].toInt()
                val h = real.groupValues[2].toInt()
                if (w > 0 && h > 0) return w to h
            }
        }
        if (!wmSizeOut.isNullOrEmpty()) {
            val matches = Regex("""(?:Physical|Override) size:\s*(\d+)x(\d+)""").findAll(wmSizeOut).toList()
            val last = matches.lastOrNull()
            if (last != null) {
                val w = last.groupValues[1].toInt()
                val h = last.groupValues[2].toInt()
                if (w > 0 && h > 0) return w to h
            }
        }
        return null
    }

    fun parseTasks(text: String?): Map<String, Int> {
        if (text.isNullOrEmpty()) return emptyMap()
        val result = linkedMapOf<String, Int>()
        for (line in text.lines()) {
            if (!HIST_RE.containsMatchIn(line)) continue
            val m = TASK_PKG_RE.find(line) ?: continue
            result.putIfAbsent(m.groupValues[1], m.groupValues[2].toInt())
        }
        return result
    }

    fun parseStackList(stackListText: String?): Map<String, TaskPlacement> {
        if (stackListText.isNullOrEmpty()) return emptyMap()
        val result = linkedMapOf<String, TaskPlacement>()
        var currentStackId: Int? = null
        var currentStackBounds: RectBounds? = null
        var currentStackFreeform = false

        for (line in stackListText.lines()) {
            val sh = STACK_LIST_HEADER_RE.find(line)
            if (sh != null) {
                currentStackId = sh.groupValues[1].toIntOrNull()
                currentStackBounds = parseBoundsFromText(line) ?: BRACKET_PAIR_RE.find(line)?.let {
                    RectBounds(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toInt(), it.groupValues[4].toInt())
                }
                currentStackFreeform = line.contains("freeform", ignoreCase = true) ||
                    line.contains("windowingMode=5") ||
                    line.contains("mode=5")
                continue
            }
            if (currentStackId != null && (line.contains("configuration=") || line.contains("mBounds="))) {
                if (line.contains("freeform", ignoreCase = true) || line.contains("windowingMode=5") || line.contains("mode=5")) {
                    currentStackFreeform = true
                }
                if (currentStackBounds == null) {
                    currentStackBounds = parseBoundsFromText(line)
                }
                continue
            }
            val tm = STACK_LIST_TASK_RE.find(line)
            if (tm != null) {
                val taskId = tm.groupValues[1].toIntOrNull() ?: continue
                val pkg = tm.groupValues[2]
                val tBounds = parseBoundsFromText(line) ?: BRACKET_PAIR_RE.find(line)?.let {
                    RectBounds(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toInt(), it.groupValues[4].toInt())
                } ?: currentStackBounds
                val isFreeform = currentStackFreeform ||
                    line.contains("freeform", ignoreCase = true) ||
                    line.contains("windowingMode=5") ||
                    line.contains("mode=5")
                result.putIfAbsent(
                    pkg,
                    TaskPlacement(
                        pkg = pkg,
                        taskId = taskId,
                        stackId = currentStackId,
                        bounds = tBounds,
                        freeform = isFreeform,
                    ),
                )
            }
        }
        return result
    }

    fun taskBounds(text: String?, taskId: Int): Pair<RectBounds?, Boolean> {
        if (text.isNullOrEmpty()) return null to false
        val idPattern = Regex("""#$taskId\b""")
        val modePattern = Regex("""(?:windowingMode|mode)=(?:5\b|freeform\b)""", RegexOption.IGNORE_CASE)

        for (stackBlock in STACK_SPLIT_RE.split(text)) {
            val stackHeader = stackBlock.substringBefore("* Task")
            val stackFreeform = modePattern.containsMatchIn(stackHeader)
            val stackRect = parseBoundsFromText(stackHeader)

            for (chunk in TASK_SPLIT_RE.split(stackBlock)) {
                val first = chunk.lineSequence().firstOrNull() ?: ""
                if (!idPattern.containsMatchIn(first)) continue
                val header = chunk.substringBefore("Hist #")
                val rect = parseBoundsFromText(header) ?: stackRect
                val freeform = stackFreeform || header.contains("freeform", ignoreCase = true) || modePattern.containsMatchIn(header)
                return rect to freeform
            }
        }
        return null to false
    }

    fun taskStackId(text: String?, taskId: Int): Int? {
        if (text.isNullOrEmpty()) return null
        val idPattern = Regex("""#$taskId\b""")
        for (stackBlock in STACK_SPLIT_RE.split(text)) {
            val stackNum = STACK_HEADER_ID_RE.find(stackBlock)?.groupValues?.get(1)?.toIntOrNull()
            for (chunk in TASK_SPLIT_RE.split(stackBlock)) {
                val first = chunk.lineSequence().firstOrNull() ?: ""
                if (!idPattern.containsMatchIn(first)) continue
                val header = chunk.substringBefore("Hist #")
                return STACK_ID_RE.find(header)?.groupValues?.get(1)?.toIntOrNull() ?: stackNum
            }
        }
        return null
    }

    fun boundsMatch(actual: RectBounds?, target: RectBounds?, tolerance: Int = 6): Boolean {
        if (actual == null || target == null) return false
        return abs(actual.left - target.left) <= tolerance &&
            abs(actual.top - target.top) <= tolerance &&
            abs(actual.right - target.right) <= tolerance &&
            abs(actual.bottom - target.bottom) <= tolerance
    }

    fun gridBounds(width: Int, height: Int, rows: Int, cols: Int, gap: Int, top: Int, bottom: Int): List<RectBounds> {
        if (rows !in 1..6 || cols !in 1..6 || gap !in 0..40 || top !in 0..250 || bottom !in 0..250) {
            throw AgentException("Thông số lưới không hợp lệ.")
        }
        val availW = width - gap * (cols + 1)
        val availH = height - top - bottom - gap * (rows + 1)
        if (availW / cols < 160 || availH / rows < 120) {
            throw AgentException("Ô lưới quá nhỏ. Giảm hàng/cột hoặc khoảng cách.")
        }
        val cells = mutableListOf<RectBounds>()
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val left = gap + c * gap + availW * c / cols
                val right = gap + c * gap + availW * (c + 1) / cols
                val upper = top + gap + r * gap + availH * r / rows
                val lower = top + gap + r * gap + availH * (r + 1) / rows
                cells.add(RectBounds(left, upper, right, lower))
            }
        }
        return cells
    }

    fun suggestGridShape(count: Int, width: Int, height: Int): Pair<Int, Int> {
        val n = maxOf(1, count)
        val landscape = width >= height
        return when {
            n <= 1 -> 1 to 1
            n == 2 -> if (landscape) 1 to 2 else 2 to 1
            n == 3 -> if (landscape) (if (width >= 960) 1 to 3 else 2 to 2) else 3 to 1
            n == 4 -> 2 to 2
            n <= 6 -> if (landscape) 2 to 3 else 3 to 2
            n <= 9 -> 3 to 3
            else -> {
                val big = minOf(6, kotlin.math.ceil(kotlin.math.sqrt(n.toDouble())).toInt())
                val small = minOf(6, (n + big - 1) / big)
                if (landscape) small to big else big to small
            }
        }
    }

    fun parseWindowFrame(windowsText: String?, pkg: String): WindowFrameInfo? {
        if (windowsText.isNullOrEmpty() || !windowsText.contains("Window{")) {
            return null
        }
        val blockSplit = Regex("""(?m)(?=^[ \t]*(?:Window\s+#\d+\s+)?Window\{)""")
        val pkgRe = Regex("""\b${Regex.escape(pkg)}(?:/|\}|\s)""")
        val primaryBracketRe = Regex("""\b(?:mFrame|frame|mShownFrame)=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")
        val primaryRectRe = Regex("""\b(?:mFrame|frame|mShownFrame)=Rect\((-?\d+),\s*(-?\d+)\s*-\s*(-?\d+),\s*(-?\d+)\)""")
        val secondaryBracketRe = Regex("""\b(?:mCompatFrame|mVisibleFrame)=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")
        val surfRectRe = Regex("""\brect=\((-?\d+),\s*(-?\d+),\s*(-?\d+),\s*(-?\d+)\)""")
        val containingRe = Regex("""\bcontaining=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")
        val shownPosRe = Regex("""\b(?:mShownPosition|pos)=\((-?\d+(?:\.\d+)?),\s*(-?\d+(?:\.\d+)?)\)""")

        var best: WindowFrameInfo? = null
        var bestScore = Long.MIN_VALUE
        for (block in blockSplit.split(windowsText)) {
            if (!pkgRe.containsMatchIn(block)) continue
            if (block.contains("mHasSurface=false") && block.contains("mViewVisibility=0x8")) continue

            val fm = primaryBracketRe.find(block) ?: primaryRectRe.find(block) ?: secondaryBracketRe.find(block)
            val frame = fm?.let {
                RectBounds(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toInt(), it.groupValues[4].toInt())
            } ?: surfRectRe.find(block)?.let {
                val x = it.groupValues[1].toInt()
                val y = it.groupValues[2].toInt()
                val w = it.groupValues[3].toInt()
                val h = it.groupValues[4].toInt()
                if (w > 0 && h > 0) RectBounds(x, y, x + w, y + h) else null
            }
            val cm = containingRe.find(block)
            val containing = cm?.let {
                RectBounds(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toInt(), it.groupValues[4].toInt())
            }
            val sp = shownPosRe.find(block)?.let { "(${it.groupValues[1]},${it.groupValues[2]})" }
            val refRect = frame ?: containing
            if (refRect == null && sp == null) continue

            var score = 0L
            if (block.contains("BASE_APPLICATION")) score += 1_000_000L
            if (block.contains("ActivityNativeMain") || block.contains("ActivityProtocolLaunch")) score += 400_000L
            if (!block.contains("FLAG_NOT_FOCUSABLE") && !block.contains("0x00020b28") && !block.contains("0x00020b38")) {
                score += 100_000L
            }
            if (block.contains("mHasSurface=true")) score += 200_000L
            if (refRect != null) {
                val rw = (refRect.right - refRect.left).coerceAtLeast(0)
                val rh = (refRect.bottom - refRect.top).coerceAtLeast(0)
                if (rw >= 100 && rh >= 80) score += 500_000L
                score += (rw.toLong() * rh.toLong()) / 10L
            }
            if (score > bestScore) {
                bestScore = score
                best = WindowFrameInfo(frame = frame, containing = containing, shownPos = sp)
            }
        }
        return best
    }

    fun parseSurfaceLayerInfo(sfText: String?, pkg: String): String? {
        if (sfText.isNullOrEmpty()) return null
        val lines = sfText.lines()
        val pkgEsc = Regex.escape(pkg)
        val headerRe = Regex("""(?:Layer|name=).*$pkgEsc""", RegexOption.IGNORE_CASE)
        val hwcRowRe = Regex("""$pkgEsc[^\n]*\|\s*[\d.\s-]+""", RegexOption.IGNORE_CASE)
        for (i in lines.indices) {
            val line = lines[i]
            if (headerRe.containsMatchIn(line)) {
                val snippet = lines.drop(i + 1).take(14)
                    .map { it.trim() }
                    .filter {
                        it.contains("bounds", ignoreCase = true) ||
                            it.contains("pos=", ignoreCase = true) ||
                            it.contains("position", ignoreCase = true) ||
                            it.contains("Region", ignoreCase = true) ||
                            it.contains("tx=", ignoreCase = true) ||
                            it.contains("frame", ignoreCase = true)
                    }
                    .take(3)
                    .joinToString("; ")
                if (snippet.isNotEmpty()) return snippet.take(140)
            }
            if (hwcRowRe.containsMatchIn(line)) {
                return line.trim().take(140)
            }
        }
        return null
    }

    fun summarizeWindowLines(windowsText: String?, pkg: String): String {
        if (windowsText.isNullOrEmpty()) return "win-empty"
        val blockSplit = Regex("""(?m)(?=^[ \t]*(?:Window\s+#\d+\s+)?Window\{)""")
        val pkgRe = Regex("""\b${Regex.escape(pkg)}(?:/|\}|\s)""")
        val candidates = blockSplit.split(windowsText).filter { pkgRe.containsMatchIn(it) }
        val block = candidates.maxByOrNull { b ->
            (if (b.contains("BASE_APPLICATION")) 100 else 0) +
                (if (b.contains("mHasSurface=true")) 20 else 0) +
                (if (b.contains("containing=")) 10 else 0)
        } ?: return "no-win-for-$pkg(hasWin=${windowsText.contains("Window{")},len=${windowsText.length})"
        val lines = block.lines().map { it.trim() }.filter {
            it.contains("Frame", ignoreCase = true) ||
                it.contains("containing=", ignoreCase = true) ||
                it.contains("mAttrs=", ignoreCase = true) ||
                it.contains("pos=", ignoreCase = true)
        }
        return lines.take(4).joinToString(" | ").ifEmpty { block.lines().take(3).joinToString(" ").trim() }.take(180)
    }

    fun checkTaskList(tasksText: String?, pkg: String): Boolean? {
        if (tasksText.isNullOrEmpty() || !tasksText.contains("ACTIVITY MANAGER")) return null
        return pkg in parseTasks(tasksText)
    }

    fun checkWindowManager(windowsText: String?, pkg: String): Boolean? {
        if (windowsText.isNullOrEmpty() || (!windowsText.contains("WINDOW MANAGER") && !windowsText.contains("Window{"))) {
            return null
        }
        val blockSplit = Regex("""(?m)(?=^[ \t]*Window\s+#\d+\s+Window\{)""")
        val pkgRe = Regex("""\bu0\s+${Regex.escape(pkg)}(?:/|\}|\s)""")
        for (block in blockSplit.split(windowsText)) {
            if (!pkgRe.containsMatchIn(block)) continue
            if (block.contains("mHasSurface=false") && block.contains("mViewVisibility=0x8")) continue
            return true
        }
        return false
    }

    fun checkSurfaces(surfaceText: String?, pkg: String): Boolean? {
        val lines = surfaceText?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        if (lines.size < 2) return null
        val pkgRe = Regex("""(?:^|[\s\[/])${Regex.escape(pkg)}(?:[/\]#:\s]|$)""")
        return lines.any { pkgRe.containsMatchIn(it) }
    }

    fun checkScreenTree(uiXml: String?, pkg: String): Boolean? {
        if (uiXml.isNullOrEmpty() || !uiXml.contains("<hierarchy")) return null
        return uiXml.contains("""package="$pkg"""")
    }

    fun detectLockedReason(texts: Collection<String>): String? {
        if (texts.isEmpty()) return null
        val joined = texts.joinToString(" | ").lowercase()
        val directMarkers = listOf(
            "account deleted" to "Roblox: Account Deleted",
            "account terminated" to "Roblox: Account Terminated",
            "account has been terminated" to "Roblox: Tài khoản đã bị chấm dứt",
            "account has been deleted" to "Roblox: Tài khoản đã bị xóa",
            "account has been suspended" to "Roblox: Tài khoản đã bị đình chỉ",
            "account suspended" to "Roblox: Account Suspended",
            "account has been permanently" to "Roblox: Tài khoản bị khóa vĩnh viễn",
            "account has been locked" to "Roblox: Account Locked",
            "your account is locked" to "Roblox: Tài khoản đã bị khóa",
            "account is locked" to "Roblox: Tài khoản đã bị khóa",
            "account locked" to "Roblox: Account Locked",
            "account disabled" to "Roblox: Account Disabled",
            "account is disabled" to "Roblox: Tài khoản bị vô hiệu hóa",
            "your account has been disabled" to "Roblox: Tài khoản đã bị vô hiệu hóa",
            "your account has been banned" to "Roblox: Tài khoản đã bị cấm",
            "account has been banned" to "Roblox: Tài khoản đã bị cấm",
            "permanently banned" to "Roblox: Bị cấm vĩnh viễn",
            "your account has been moderated" to "Roblox: Tài khoản bị kiểm duyệt / khóa",
            "tài khoản đã bị xóa" to "Roblox: Tài khoản đã bị xóa",
            "tài khoản bị xóa" to "Roblox: Tài khoản bị xóa",
            "tài khoản đã bị khóa" to "Roblox: Tài khoản đã bị khóa",
            "tài khoản bị khóa" to "Roblox: Tài khoản bị khóa",
            "tài khoản đã bị đình chỉ" to "Roblox: Tài khoản bị đình chỉ",
            "tài khoản bị đình chỉ" to "Roblox: Tài khoản bị đình chỉ",
            "tài khoản đã bị cấm" to "Roblox: Tài khoản đã bị cấm",
            "tài khoản bị cấm" to "Roblox: Tài khoản bị cấm",
            "tài khoản đã bị chấm dứt" to "Roblox: Tài khoản đã bị chấm dứt",
            "tài khoản đã bị vô hiệu hóa" to "Roblox: Tài khoản bị vô hiệu hóa",
        )
        directMarkers.firstOrNull { it.first in joined }?.let { return it.second }

        val banDurationMatch = Regex("""\b(banned for \d+\s*(?:day|days|hour|hours|month|months|year|years)|bị cấm\s+\d+\s*(?:ngày|giờ|tháng|năm)|bị đình chỉ\s+\d+\s*(?:ngày|giờ|tháng|năm))\b""")
            .find(joined)
        if (banDurationMatch != null) {
            return "Roblox: ${banDurationMatch.value}"
        }

        val hasModNote = listOf("moderator note", "ghi chú của người điều hành", "ghi chú kiểm duyệt").any { it in joined }
        val hasModContext = listOf(
            "log out", "đăng xuất", "offensive item", "mục vi phạm",
            "banned", "deleted", "suspended", "bị cấm", "bị xóa",
        ).any { it in joined }
        if (hasModNote && hasModContext) {
            return "Roblox: Tài khoản bị kiểm duyệt / khóa (Moderator Note)"
        }
        return null
    }

    fun inspectActivityAuthOrAnr(tasksText: String?, windowsText: String?, pkg: String): String {
        if (!windowsText.isNullOrEmpty()) {
            val anr = Regex("""Application Not Responding:\s*${Regex.escape(pkg)}\b""", RegexOption.IGNORE_CASE)
            if (anr.containsMatchIn(windowsText)) return "disconnected"
        }
        if (!tasksText.isNullOrEmpty()) {
            val actRe = Regex("""\bHist\s+#0:\s+ActivityRecord\{[^\n]*\bu0\s+${Regex.escape(pkg)}/([^\s}]+)""")
            val act = actRe.find(tasksText)?.groupValues?.get(1)?.lowercase() ?: ""
            if (listOf("not-approved", "notapproved").any { it in act }) {
                return "locked"
            }
            if (listOf("arkose", "funcaptcha", "captcha", "twostep", "challenge").any { it in act }) {
                return "auth_required"
            }
        }
        return "unknown"
    }

    fun inspectUiTexts(pkgTexts: List<String>, systemTexts: List<String>): String {
        val sysJoined = systemTexts.joinToString(" | ").lowercase()
        if (listOf("isn't responding", "không phản hồi").any { it in sysJoined } &&
            listOf("close app", "đóng ứng dụng").any { it in sysJoined }
        ) {
            return "disconnected"
        }
        if (pkgTexts.isEmpty()) return "unknown"
        if (detectLockedReason(pkgTexts) != null) return "locked"
        val joined = pkgTexts.joinToString(" | ").lowercase()

        val authMarkers = listOf(
            "arkose", "captcha", "verify you are human", "two-step verification",
            "2-step verification", "security notification", "xác minh 2 bước",
            "xác minh bạn là con người",
        )
        if (authMarkers.any { it in joined }) return "auth_required"
        val hasLogin = listOf("log in", "đăng nhập").any { it in joined }
        val hasLoginForm = listOf("sign up", "tạo tài khoản", "đăng ký", "forgot password", "quên mật khẩu", "username/email/phone", "tên người dùng", "mật khẩu").any { it in joined }
        if (hasLogin && hasLoginForm) return "auth_required"

        val disconnectMarkers = listOf(
            "disconnected", "lost connection", "connection failed",
            "same account launched", "you were kicked", "error code:", "error code ",
            "đã mất kết nối", "mất kết nối", "mã lỗi:", "mã lỗi ",
        )
        if (disconnectMarkers.any { it in joined }) return "disconnected"
        if (("reconnect" in joined && "leave" in joined) || ("kết nối lại" in joined && "rời" in joined)) {
            return "disconnected"
        }

        val teleportMarkers = listOf(
            "teleporting", "joining server", "waiting for an available server",
            "đang dịch chuyển", "đang tham gia",
        )
        if (teleportMarkers.any { it in joined }) return "teleporting"

        return "active"
    }

    fun inspectUiXml(uiXml: String?, pkg: String, bounds: RectBounds?): String {
        if (uiXml.isNullOrEmpty() || !uiXml.contains("<hierarchy")) return "unknown"
        val pkgTexts = mutableListOf<String>()
        val systemTexts = mutableListOf<String>()
        val boundsRe = Regex("""\[(\d+),(\d+)\]\[(\d+),(\d+)\]""")
        try {
            val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            val doc = builder.parse(InputSource(StringReader(uiXml)))
            val nodes = doc.getElementsByTagName("node")
            for (i in 0 until nodes.length) {
                val elem = nodes.item(i) as? Element ?: continue
                val nodePkg = elem.getAttribute("package")
                val textVal = elem.getAttribute("text").trim()
                val descVal = elem.getAttribute("content-desc").trim()
                val combined = listOf(textVal, descVal).filter { it.isNotEmpty() }.joinToString(" ")
                if (combined.isNotEmpty()) {
                    if (nodePkg == pkg) {
                        pkgTexts.add(combined)
                    } else if (nodePkg == "android" && bounds != null) {
                        val bStr = elem.getAttribute("bounds")
                        val bm = boundsRe.matchEntire(bStr)
                        if (bm != null) {
                            val r = RectBounds(
                                bm.groupValues[1].toInt(),
                                bm.groupValues[2].toInt(),
                                bm.groupValues[3].toInt(),
                                bm.groupValues[4].toInt(),
                            )
                            if (r.centerInside(bounds)) systemTexts.add(combined)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            return "unknown"
        }
        return inspectUiTexts(pkgTexts, systemTexts)
    }

    fun parseProcNetUdp(text: String?, uid: Int?): Set<UdpPeer>? {
        if (text.isNullOrEmpty()) return null
        val lines = text.lines()
        if (lines.size < 2) return emptySet()
        val uidTokens = uid?.let { setOf(it.toString(), "%08x".format(it), Integer.toHexString(it)) }
        val peers = mutableSetOf<UdpPeer>()
        val ws = Regex("""\s+""")
        for (line in lines.drop(1)) {
            val cols = line.trim().split(ws)
            if (cols.size < 8) continue
            val sockUid = cols[7].lowercase()
            if (uidTokens != null && sockUid !in uidTokens) continue
            val rem = cols[2]
            val colon = rem.indexOf(':')
            if (colon <= 0) continue
            val addrHex = rem.substring(0, colon)
            val portHex = rem.substring(colon + 1)
            val port = portHex.toIntOrNull(16) ?: continue
            if (port == 0 || port == 53) continue
            if (addrHex.length == 8 && (addrHex == "00000000" || addrHex == "0100007F")) continue
            if (addrHex.length == 32 && (addrHex == "0".repeat(32) || addrHex == "0".repeat(30) + "0100" || addrHex.endsWith("0100007F"))) {
                continue
            }
            peers.add(UdpPeer(addrHex.uppercase(), port))
        }
        return peers
    }

    private val APP_CLONER_CUR_KEYS = setOf(
        "app_cloner_current_window_left",
        "app_cloner_current_window_top",
        "app_cloner_current_window_right",
        "app_cloner_current_window_bottom",
    )

    private val APP_CLONER_ORIG_KEYS = setOf(
        "app_cloner_original_window_left",
        "app_cloner_original_window_top",
        "app_cloner_original_window_right",
        "app_cloner_original_window_bottom",
    )

    fun parseAppClonerWindowBounds(xml: String?): RectBounds? {
        if (xml.isNullOrEmpty()) return null
        fun readInt(name: String): Int? =
            Regex("""<int\s+name="${Regex.escape(name)}"\s+value="(-?\d+)"\s*/>""").find(xml)?.groupValues?.get(1)?.toIntOrNull()
        val l = readInt("app_cloner_current_window_left") ?: return null
        val t = readInt("app_cloner_current_window_top") ?: return null
        val r = readInt("app_cloner_current_window_right") ?: return null
        val b = readInt("app_cloner_current_window_bottom") ?: return null
        return RectBounds(l, t, r, b)
    }

    fun upsertAppClonerWindowXml(
        existingXml: String?,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        syncOriginal: Boolean = false,
    ): String {
        val dropKeys = if (syncOriginal) APP_CLONER_CUR_KEYS + APP_CLONER_ORIG_KEYS else APP_CLONER_CUR_KEYS
        val keptLines = (existingXml ?: "")
            .lines()
            .map { it.trim() }
            .filter { line ->
                line.isNotEmpty() &&
                    !line.startsWith("<?xml") &&
                    !line.startsWith("<map") &&
                    !line.startsWith("</map") &&
                    dropKeys.none { key -> line.contains("""name="$key"""") }
            }
        val winEntries = buildList {
            add("""<int name="app_cloner_current_window_left" value="$left" />""")
            add("""<int name="app_cloner_current_window_top" value="$top" />""")
            add("""<int name="app_cloner_current_window_right" value="$right" />""")
            add("""<int name="app_cloner_current_window_bottom" value="$bottom" />""")
            if (syncOriginal) {
                add("""<int name="app_cloner_original_window_left" value="$left" />""")
                add("""<int name="app_cloner_original_window_top" value="$top" />""")
                add("""<int name="app_cloner_original_window_right" value="$right" />""")
                add("""<int name="app_cloner_original_window_bottom" value="$bottom" />""")
            }
        }
        return buildString {
            appendLine("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>")
            appendLine("<map>")
            for (line in keptLines) {
                append("    ").appendLine(line)
            }
            for (entry in winEntries) {
                append("    ").appendLine(entry)
            }
            append("</map>")
        }
    }

    /**
     * Converts a desired full grid cell `[left, top, right, bottom]` into App Cloner FloatingApp
     * content bounds so Noka's built-in dark taskbar (`titleBarHeight` tall above content.top)
     * sits cleanly at `cell.top` below the status bar without overlapping upper grid rows.
     */
    fun nativeContentBoundsForCell(cell: RectBounds, titleBarHeight: Int = 36, minContentHeight: Int = 80): RectBounds {
        val barH = titleBarHeight.coerceIn(24, 96)
        val contentTop = maxOf(cell.top + barH, barH)
        val contentBottom = maxOf(cell.bottom, contentTop + minContentHeight)
        return RectBounds(
            left = cell.left.coerceAtLeast(0),
            top = contentTop,
            right = maxOf(cell.right, cell.left.coerceAtLeast(0) + 160),
            bottom = contentBottom,
        )
    }

    fun computeNokaBarLayout(
        contentFrame: RectBounds,
        titleBarHeight: Int = 36,
        minBarY: Int = 18,
    ): NokaBarLayout {
        val barH = titleBarHeight.coerceIn(28, 96)
        val slot = barH
        val barTop = (contentFrame.top - barH).coerceAtLeast(0)
        val barBottom = maxOf(contentFrame.top, barTop + 20)
        val safeBarTop = maxOf(barTop, minBarY)
        val centerY = if (barBottom > safeBarTop) {
            (safeBarTop + barBottom) / 2
        } else {
            (barTop + barBottom) / 2
        }.coerceAtLeast(maxOf(minBarY, 4))
        val width = (contentFrame.right - contentFrame.left).coerceAtLeast(80)
        val closeX = (contentFrame.right - slot / 2).coerceIn(contentFrame.left + 8, contentFrame.right - 4)
        val maxX = (contentFrame.right - (slot * 3) / 2).coerceIn(contentFrame.left + 8, maxOf(contentFrame.left + 8, closeX - 24))
        val minX = (contentFrame.right - (slot * 5) / 2).coerceIn(contentFrame.left + 8, maxOf(contentFrame.left + 8, maxX - 24))
        val preferredDragX = contentFrame.left + (width * 28 / 100).coerceIn(24, 180)
        val dragX = preferredDragX.coerceIn(
            contentFrame.left + 12,
            maxOf(contentFrame.left + 12, minX - slot),
        )
        return NokaBarLayout(
            contentFrame = contentFrame,
            barRect = RectBounds(contentFrame.left, barTop, contentFrame.right, barBottom),
            titleDragPoint = dragX to centerY,
            minimizeTap = minX to centerY,
            maximizeTap = maxX to centerY,
            closeTap = closeX to centerY,
        )
    }

    fun parseInputNokaWindows(inputText: String?, pkg: String): InputWindowSet? {
        if (inputText.isNullOrEmpty()) return null
        val pkgEsc = Regex.escape(pkg)
        val pkgLineRe = Regex("""Window\{[^}]*\bu0\s+$pkgEsc/([^'}\s]+)""")
        val frameRe = Regex("""\bframe=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")
        val touchRe = Regex("""\btouchableRegion=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")
        data class Entry(
            val activity: String,
            val frame: RectBounds,
            val touchable: RectBounds?,
            val canReceiveKeys: Boolean,
        )
        val entries = mutableListOf<Entry>()
        for (line in inputText.lineSequence()) {
            val pm = pkgLineRe.find(line) ?: continue
            if (line.contains("visible=false")) continue
            val fm = frameRe.find(line) ?: continue
            val frame = RectBounds(
                fm.groupValues[1].toInt(),
                fm.groupValues[2].toInt(),
                fm.groupValues[3].toInt(),
                fm.groupValues[4].toInt(),
            )
            val touch = touchRe.find(line)?.let { tm ->
                RectBounds(
                    tm.groupValues[1].toInt(),
                    tm.groupValues[2].toInt(),
                    tm.groupValues[3].toInt(),
                    tm.groupValues[4].toInt(),
                )
            }
            entries.add(
                Entry(
                    activity = pm.groupValues[1],
                    frame = frame,
                    touchable = touch,
                    canReceiveKeys = line.contains("canReceiveKeys=true"),
                ),
            )
        }
        if (entries.isEmpty()) return null

        val mainEntry = entries.maxByOrNull { e ->
            val w = (e.frame.right - e.frame.left).coerceAtLeast(0)
            val h = (e.frame.bottom - e.frame.top).coerceAtLeast(0)
            var score = 0L
            if (e.canReceiveKeys) score += 2_000_000L
            if (e.activity.contains("ActivityNativeMain") || e.activity.contains("ActivityProtocolLaunch")) score += 1_000_000L
            if (w >= 100 && h >= 80) score += 500_000L
            score + (w.toLong() * h.toLong()) / 10L
        } ?: return null
        val main = mainEntry.frame
        if (main.right - main.left < 80 || main.bottom - main.top < 60) {
            return InputWindowSet(mainFrame = null, titleBar = null, leftBorder = null, rightBorder = null, bottomBorder = null)
        }

        var titleBar: RectBounds? = null
        var leftBorder: RectBounds? = null
        var rightBorder: RectBounds? = null
        var bottomBorder: RectBounds? = null
        for (e in entries) {
            if (e === mainEntry) continue
            val r = e.touchable ?: e.frame
            val w = r.right - r.left
            val h = r.bottom - r.top
            if (titleBar == null && w >= 80 && h in 20..80 && abs(r.bottom - main.top) <= 12 && r.left <= main.left + 20) {
                titleBar = r
            } else if (leftBorder == null && e.touchable != null && w in 10..48 && h >= 60 && abs(r.right - main.left) <= 12) {
                leftBorder = r
            } else if (rightBorder == null && e.touchable != null && w in 10..48 && h >= 60 && abs(r.left - main.right) <= 12) {
                rightBorder = r
            } else if (bottomBorder == null && e.touchable != null && h in 10..48 && w >= 60 && abs(r.top - main.bottom) <= 12) {
                bottomBorder = r
            }
        }
        return InputWindowSet(
            mainFrame = main,
            titleBar = titleBar,
            leftBorder = leftBorder,
            rightBorder = rightBorder,
            bottomBorder = bottomBorder,
        )
    }

    fun parseSelfRamMb(
        smapsRollupText: String?,
        statusText: String?,
        fallbackPssMb: Int? = null,
    ): Int? {
        if (!smapsRollupText.isNullOrEmpty()) {
            val m = Regex("""^Pss:\s+(\d+)\s*kB""", RegexOption.MULTILINE).find(smapsRollupText)
            val kb = m?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (kb != null && kb > 0L) {
                return ((kb + 512L) / 1024L).toInt().coerceAtLeast(1)
            }
        }
        if (fallbackPssMb != null && fallbackPssMb > 0) {
            return fallbackPssMb
        }
        if (!statusText.isNullOrEmpty()) {
            val m = Regex("""^VmRSS:\s+(\d+)\s*kB""", RegexOption.MULTILINE).find(statusText)
            val kb = m?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (kb != null && kb > 0L) {
                return ((kb + 512L) / 1024L).toInt().coerceAtLeast(1)
            }
        }
        return null
    }

    fun parseProcMeminfo(
        meminfoText: String?,
        totalHintMb: Int = 0,
        availHintMb: Int = 0,
        lowMemory: Boolean = false,
        cpuCores: Int = 1,
        loadAvgText: String? = null,
        appRamMb: Int? = null,
    ): SystemMemInfo? {
        val kb = mutableMapOf<String, Long>()
        if (!meminfoText.isNullOrEmpty()) {
            val re = Regex("""^([A-Za-z0-9_()]+):\s+(\d+)\s*kB""", RegexOption.MULTILINE)
            for (m in re.findAll(meminfoText)) {
                val value = m.groupValues[2].toLongOrNull() ?: continue
                kb[m.groupValues[1]] = value
            }
        }
        val totalMb = kb["MemTotal"]?.let { (it / 1024L).toInt() }?.takeIf { it > 0 } ?: totalHintMb
        if (totalMb <= 0) return null
        val availMb = kb["MemAvailable"]?.let { (it / 1024L).toInt() }
            ?: run {
                val free = kb["MemFree"]
                val cached = kb["Cached"] ?: 0L
                val buffers = kb["Buffers"] ?: 0L
                if (free != null) ((free + cached + buffers) / 1024L).toInt() else null
            }
            ?: availHintMb
        val usedMb = (totalMb - availMb).coerceAtLeast(0)
        val swapTotalMb = ((kb["SwapTotal"] ?: 0L) / 1024L).toInt()
        val swapFreeMb = ((kb["SwapFree"] ?: 0L) / 1024L).toInt()
        val load1m = loadAvgText?.trim()?.split(Regex("""\s+"""))?.firstOrNull()?.toDoubleOrNull() ?: 0.0
        return SystemMemInfo(
            totalMb = totalMb,
            availMb = availMb.coerceIn(0, totalMb),
            usedMb = usedMb.coerceIn(0, totalMb),
            swapTotalMb = swapTotalMb,
            swapFreeMb = swapFreeMb.coerceIn(0, swapTotalMb),
            cpuCores = cpuCores.coerceAtLeast(1),
            load1m = load1m,
            lowMemory = lowMemory,
            appRamMb = appRamMb,
        )
    }

    private fun aggregatePsRssKb(psText: String?, normalizeName: (String) -> String): Map<String, Long> {
        if (psText.isNullOrEmpty()) return emptyMap()
        val totalsKb = mutableMapOf<String, Long>()
        val ws = Regex("""\s+""")
        for (rawLine in psText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val cols = line.split(ws)
            if (cols.size < 2 || cols[0].equals("USER", true) || cols[0].equals("RSS", true)) continue
            val name = normalizeName(cols.last())
            if (name.isEmpty()) continue
            val rssKb = when {
                cols.size == 2 -> cols[0].toLongOrNull()
                cols.size >= 8 -> cols[4].toLongOrNull()
                else -> null
            } ?: continue
            if (rssKb > 0) totalsKb[name] = (totalsKb[name] ?: 0L) + rssKb
        }
        return totalsKb
    }

    fun parsePsRssMb(psText: String?, pkgs: Collection<String>): Map<String, Int> {
        if (pkgs.isEmpty()) return emptyMap()
        val targetSet = pkgs.toSet()
        return aggregatePsRssKb(psText) { raw ->
            val pkg = raw.substringBefore(':')
            if (pkg in targetSet) pkg else ""
        }.mapValues { (_, kb) -> (kb / 1024L).toInt() }
    }

    val GMS_PACKAGES = listOf(
        "com.google.android.gms",
        "com.android.vending",
        "com.google.android.gsf",
    )

    fun buildTrimMemoryScript(
        alivePkgs: Collection<String>,
        disableGms: Boolean = false,
        enableGms: Boolean = false,
    ): String {
        val cmds = mutableListOf<String>()
        if (enableGms) {
            for (gPkg in GMS_PACKAGES) {
                val qG = RootShell.quote(gPkg)
                cmds.add("(/system/bin/pm enable --user 0 $qG || /system/bin/pm enable $qG) >/dev/null 2>&1 || true")
            }
            return cmds.joinToString("; ")
        }
        if (disableGms) {
            for (gPkg in GMS_PACKAGES) {
                val qG = RootShell.quote(gPkg)
                cmds.add("(/system/bin/pm disable-user --user 0 $qG || /system/bin/pm disable $qG) >/dev/null 2>&1 || true")
                cmds.add("/system/bin/am force-stop --user 0 $qG >/dev/null 2>&1 || true")
            }
        }
        for (pkg in alivePkgs) {
            if (!ConfigLimits.isAllowedPackage(pkg)) continue
            cmds.add("/system/bin/am send-trim-memory --user 0 ${RootShell.quote(pkg)} RUNNING_LOW >/dev/null 2>&1 || true")
        }
        cmds.add("/system/bin/am kill-all >/dev/null 2>&1 || true")
        cmds.add("/system/bin/pm trim-caches 1G >/dev/null 2>&1 || true")
        cmds.add("/system/bin/sync >/dev/null 2>&1 || sync >/dev/null 2>&1 || true")
        cmds.add("if [ -w /proc/sys/vm/drop_caches ]; then (echo 3 > /proc/sys/vm/drop_caches 2>/dev/null && echo __REJOIN_DROP_OK__) || true; fi")
        return cmds.joinToString("; ")
    }

    fun buildCloseAllScript(pkgs: Collection<String>): String {
        val allowed = pkgs.filter { ConfigLimits.isAllowedPackage(it) }
        if (allowed.isEmpty()) return ""
        return allowed.joinToString(" ") { pkg ->
            "/system/bin/am force-stop --user 0 ${RootShell.quote(pkg)} >/dev/null 2>&1 &"
        } + " wait"
    }

    fun parseTopProcessesMb(psText: String?, limit: Int = 5): List<Pair<String, Int>> {
        if (limit <= 0) return emptyList()
        return aggregatePsRssKb(psText) { raw ->
            raw.substringAfterLast('/').substringBefore(':')
        }.entries
            .map { it.key to (it.value / 1024L).toInt() }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(limit)
    }
}

data class SystemMemInfo(
    val totalMb: Int,
    val availMb: Int,
    val usedMb: Int,
    val swapTotalMb: Int = 0,
    val swapFreeMb: Int = 0,
    val cpuCores: Int = 1,
    val load1m: Double = 0.0,
    val lowMemory: Boolean = false,
    val appRamMb: Int? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("totalMb", totalMb)
        put("availMb", availMb)
        put("usedMb", usedMb)
        put("swapTotalMb", swapTotalMb)
        put("swapFreeMb", swapFreeMb)
        put("cpuCores", cpuCores)
        put("load1m", Math.round(load1m * 100.0) / 100.0)
        put("lowMemory", lowMemory)
        appRamMb?.let { put("appRamMb", it) }
    }
}

interface AndroidDevice {
    fun packages(): List<String>
    fun appLabel(pkg: String): String? = null
    fun scanDiagnostics(): String = ""
    fun running(pkg: String): Boolean
    fun runningStates(pkgs: Collection<String>): Map<String, Boolean> = pkgs.associateWith { running(it) }
    fun tasks(): String
    fun windows(): String
    fun surfaces(): String
    fun uiTreeXml(): String
    fun accessibilityTexts(): Map<String, List<String>>?
    fun isAccessibilityEnabled(): Boolean = false
    fun ensureAccessibilityEnabled(): Boolean = isAccessibilityEnabled()
    fun probeCookieDb(pkg: String, verifyRemote: Boolean = false): CookieInstaller.SqliteCookieProbe =
        CookieInstaller.SqliteCookieProbe(supported = false)
    fun quickCookieDbPresence(pkgs: Collection<String>): Map<String, Boolean> = emptyMap()
    fun clearPackageCookies(pkg: String): Boolean = false
    fun memoryInfo(): SystemMemInfo? = null
    fun processRssMb(pkgs: Collection<String>): Map<String, Int> = emptyMap()
    fun clearPackageCache(pkg: String) {}
    fun trimMemoryAndClearCache(pkgs: Collection<String>): String = ""
    fun deepTrimAndToggleGms(pkgs: Collection<String>, manageGms: Boolean = false, enableGms: Boolean = false): String =
        trimMemoryAndClearCache(pkgs)
    fun applyClientSettings(pkgs: Collection<String>, fpsCap: Int, lowGraphics: Boolean): String = ""
    fun udpPeers(pkg: String): Set<UdpPeer>?
    fun allUdpPeers(pkgs: Collection<String>): Map<String, Set<UdpPeer>> {
        val out = linkedMapOf<String, Set<UdpPeer>>()
        for (p in pkgs) udpPeers(p)?.let { out[p] = it }
        return out
    }
    fun captureScreenRgba(): ScreenFrame? = null
    fun findAccessibilityLeaveTap(pkg: String): Pair<Int, Int>? = null
    fun detectLeaveTap(pkg: String, bounds: RectBounds?, screen: ScreenFrame?): Pair<Int, Int>? {
        findAccessibilityLeaveTap(pkg)?.let { return it }
        val match = LeaveModalDetector.detectLeaveButton(screen, bounds)
        return match?.let { it.tapX to it.tapY }
    }
    fun tapScreen(x: Int, y: Int) {}
    fun windowChecks(pkg: String, uiXml: String?, tasksText: String?, windowsText: String?, surfaceText: String?): WindowChecks
    fun displaySize(): Pair<Int, Int>
    fun systemBarInsets(): Pair<Int, Int> = 24 to 44
    fun windowFrame(pkg: String): WindowFrameInfo? = null
    fun beginGridPass() {}
    fun lastResizeNote(): String? = null
    fun sanitizeNegativeBounds(pkgs: Collection<String>): Int = 0
    fun collectDiagnostics(pkgs: Collection<String>): JSONObject? = null
    fun refreshDiagnostics(pkgs: Collection<String>): JSONObject? = null
    fun resetAppClonerWindows(pkgs: Collection<String>) {}
    fun focusPackage(pkg: String) {}
    fun showFullscreen(pkg: String, allPkgs: Collection<String>, placeId: String = "", jobId: String = "") {}
    fun minimizeProfile(pkg: String) {}
    fun minimizeAll(allPkgs: Collection<String>) {}
    fun nativeFloatingSupported(pkgs: Collection<String>): Boolean = false
    fun freeformSupported(): Boolean
    fun open(pkg: String, freeform: Boolean = false, placeId: String = "", jobId: String = "")
    fun close(pkg: String)
    fun closeAll(pkgs: Collection<String>): Int {
        var closedCount = 0
        for (p in pkgs) {
            if (running(p)) {
                close(p)
                closedCount++
            }
        }
        return closedCount
    }
    fun resize(pkg: String, bounds: RectBounds, launch: Boolean = true, placeId: String = "", jobId: String = ""): Int
    fun setFreeformFlags(enabled: Boolean, previousBackup: Map<String, String>?): Map<String, String>
    fun deviceInfo(): Pair<String, String>
}

class RootAndroidDevice(private val context: Context) : AndroidDevice {
    private val uidCache = mutableMapOf<String, Int>()
    private val nativeFloatingCache = mutableMapOf<String, Boolean>()
    private var flagsEnsured = false
    private var systemFreeformCleared = false
    private var resizeDiag: String? = null
    @Volatile
    private var cachedDiag: JSONObject? = null
    @Volatile
    private var lastDiagMs: Long = 0L
    @Volatile
    private var diagRefreshing: Boolean = false
    @Volatile
    private var cachedFreeformSupported: Boolean? = null
    @Volatile
    private var cachedDeviceInfo: Pair<String, String>? = null

    override fun beginGridPass() {
        resizeDiag = null
    }

    override fun lastResizeNote(): String? = resizeDiag

    override fun isAccessibilityEnabled(): Boolean = RejoinAccessibilityService.isConnected()

    override fun ensureAccessibilityEnabled(): Boolean {
        if (!RejoinAccessibilityService.isConnected()) {
            RootShell.ensureAccessibilityEnabled(context.packageName)
            try {
                Thread.sleep(350)
            } catch (_: InterruptedException) {
            }
        }
        return RejoinAccessibilityService.isConnected()
    }

    override fun probeCookieDb(pkg: String, verifyRemote: Boolean): CookieInstaller.SqliteCookieProbe =
        CookieInstaller.readCookieFromSqlite(context, pkg, verifyRemote = verifyRemote)

    override fun quickCookieDbPresence(pkgs: Collection<String>): Map<String, Boolean> =
        CookieInstaller.quickCookieDbPresence(pkgs)

    override fun clearPackageCookies(pkg: String): Boolean =
        CookieInstaller.clearCookies(context, pkg)

    override fun memoryInfo(): SystemMemInfo? {
        var totalHint = 0
        var availHint = 0
        var lowMem = false
        try {
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            if (am != null) {
                val mi = android.app.ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                totalHint = (mi.totalMem / (1024L * 1024L)).toInt()
                availHint = (mi.availMem / (1024L * 1024L)).toInt()
                lowMem = mi.lowMemory
            }
        } catch (_: Exception) {
        }
        val memText = try {
            File("/proc/meminfo").readText()
        } catch (_: Exception) {
            RootShell.run(listOf("/system/bin/cat", "/proc/meminfo"), check = false, timeoutSec = 3).output
        }
        val loadText = try {
            File("/proc/loadavg").readText()
        } catch (_: Exception) {
            ""
        }
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val smapsText = try { File("/proc/self/smaps_rollup").readText() } catch (_: Exception) { null }
        val statusText = if (smapsText == null) {
            try { File("/proc/self/status").readText() } catch (_: Exception) { null }
        } else null
        val dbgPssMb = if (smapsText == null) {
            try {
                val mi = android.os.Debug.MemoryInfo()
                android.os.Debug.getMemoryInfo(mi)
                (mi.getTotalPss() / 1024).takeIf { it > 0 }
            } catch (_: Exception) {
                null
            }
        } else null
        val selfRamMb = AndroidInspector.parseSelfRamMb(smapsText, statusText, dbgPssMb)
        return AndroidInspector.parseProcMeminfo(memText, totalHint, availHint, lowMem, cores, loadText, selfRamMb)
    }

    override fun processRssMb(pkgs: Collection<String>): Map<String, Int> {
        if (pkgs.isEmpty()) return emptyMap()
        val psOut = RootShell.runRaw(
            "(/system/bin/ps -A -o RSS,NAME 2>/dev/null || /system/bin/ps -A)",
            check = false,
            timeoutSec = 4,
        ).output
        return AndroidInspector.parsePsRssMb(psOut, pkgs)
    }

    override fun clearPackageCache(pkg: String) {
        // Only trim safe WebView GPU/HTTP caches on explicit request; never wipe app assets/Delta setup cache.
        if (!ConfigLimits.isAllowedPackage(pkg)) return
        val dataDir = "/data/data/$pkg"
        val targets = listOf(
            "$dataDir/app_webview/Default/GPUCache",
            "$dataDir/app_webview/Default/Code Cache",
        )
        val cmd = targets.joinToString("; ") { dir ->
            val q = RootShell.quote(dir)
            "if [ -d $q ]; then /system/bin/find $q -mindepth 1 -delete 2>/dev/null || true; fi"
        }
        RootShell.runRaw(cmd, check = false, timeoutSec = 5)
    }

    override fun trimMemoryAndClearCache(pkgs: Collection<String>): String =
        deepTrimAndToggleGms(pkgs, manageGms = false, enableGms = false)

    override fun deepTrimAndToggleGms(pkgs: Collection<String>, manageGms: Boolean, enableGms: Boolean): String {
        if (manageGms && enableGms) {
            val enableScript = AndroidInspector.buildTrimMemoryScript(emptyList(), disableGms = false, enableGms = true)
            RootShell.runRaw(enableScript, check = false, timeoutSec = 10)
            return "Đã bật lại Google Play Services & CH Play (com.google.android.gms / Vending / GSF)."
        }
        val beforeUsed = memoryInfo()?.usedMb
        val runningMap = try {
            runningStates(pkgs)
        } catch (_: Exception) {
            pkgs.associateWith { running(it) }
        }
        val alive = pkgs.filter { ConfigLimits.isAllowedPackage(it) && runningMap[it] == true }
        val disableGms = manageGms && !enableGms
        val script = AndroidInspector.buildTrimMemoryScript(alive, disableGms = disableGms, enableGms = false)
        val res = RootShell.runRaw(script, check = false, timeoutSec = 12)
        val droppedKernelCache = res.output.contains("__REJOIN_DROP_OK__")
        Thread.sleep(if (disableGms) 550L else 350L)
        val afterUsed = memoryInfo()?.usedMb
        val psOut = RootShell.runRaw(
            "(/system/bin/ps -A -o RSS,NAME 2>/dev/null || /system/bin/ps -A)",
            check = false,
            timeoutSec = 4,
        ).output
        val top = AndroidInspector.parseTopProcessesMb(psOut, limit = 5)
        val diffNote = if (beforeUsed != null && afterUsed != null) {
            val saved = (beforeUsed - afterUsed).coerceAtLeast(0)
            " (RAM máy: $beforeUsed -> $afterUsed MB, giảm ~$saved MB)"
        } else {
            ""
        }
        val topNote = if (top.isNotEmpty()) {
            " | Top RAM: " + top.joinToString(", ") { (name, mb) -> "$name ${mb}MB" }
        } else {
            ""
        }
        val gmsNote = if (disableGms) " + tắt hẳn Google Play Services" else ""
        val kernelNote = if (droppedKernelCache) " + xả cache nhân Linux" else " (drop_caches bị kernel máy ảo hạn chế)"
        return "Đã trim ${alive.size} tab$gmsNote + dọn app nền rác$kernelNote$diffNote$topNote."
    }

    override fun applyClientSettings(pkgs: Collection<String>, fpsCap: Int, lowGraphics: Boolean): String {
        val samplePkg = pkgs.firstOrNull { ConfigLimits.isAllowedPackage(it) }
            ?: throw AgentException("Chưa có bản clone nào để áp dụng ClientAppSettings.")
        val tmpGlobal = "/data/local/tmp/ClientAppSettings.json"
        val qGlobal = RootShell.quote(tmpGlobal)

        if (fpsCap == 0 && !lowGraphics) {
            RootShell.runRaw("/system/bin/rm -f $qGlobal", check = false, timeoutSec = 4)
            var cleaned = 0
            for (pkg in pkgs) {
                if (!ConfigLimits.isAllowedPackage(pkg)) continue
                val dataDir = "/data/data/$pkg"
                val f1 = RootShell.quote("$dataDir/files/exe/ClientSettings/ClientAppSettings.json")
                val f2 = RootShell.quote("$dataDir/files/ClientSettings/ClientAppSettings.json")
                RootShell.runRaw("/system/bin/rm -f $f1 $f2", check = false, timeoutSec = 4)
                cleaned++
            }
            return "Đã xóa file ghi đè ClientAppSettings trên $cleaned tab (khôi phục mặc định gốc Noka); bấm Rejoin tất cả để áp dụng."
        }

        val baseJson = try {
            val apkPath = RootShell.run(listOf("/system/bin/pm", "path", samplePkg), check = false, timeoutSec = 4).output
                .lines()
                .firstOrNull { it.startsWith("package:") }
                ?.removePrefix("package:")
                ?.trim()
                ?: context.packageManager.getApplicationInfo(samplePkg, 0).sourceDir
            var loaded: JSONObject? = null
            if (!apkPath.isNullOrEmpty() && File(apkPath).canRead()) {
                java.util.zip.ZipFile(apkPath).use { zip ->
                    zip.getEntry("assets/ClientSettings/ClientAppSettings.json")?.let { entry ->
                        loaded = JSONObject(zip.getInputStream(entry).bufferedReader().readText())
                    }
                }
            }
            loaded ?: JSONObject()
        } catch (_: Exception) {
            JSONObject()
        }

        if (fpsCap > 0) {
            val safeFps = fpsCap.coerceAtLeast(15)
            baseJson.put("DFIntTaskSchedulerTargetFps", safeFps.toString())
            baseJson.put("DFIntPhysicsStepLimitMaxFPS", safeFps.toString())
        }
        if (lowGraphics) {
            baseJson.put("FFlagDisablePostFx", "True")
            baseJson.put("FIntRenderShadowIntensity", "0")
            baseJson.put("FIntFRMMaxGrassDistance", "0")
            baseJson.put("FIntFRMMinGrassDistance", "0")
        }

        val payload = baseJson.toString(2)
        val globalCmd = buildString {
            appendLine("cat <<'REJOIN_CS_EOF' > $qGlobal")
            append(payload).appendLine()
            appendLine("REJOIN_CS_EOF")
            appendLine("/system/bin/chmod 644 $qGlobal")
        }
        RootShell.runRaw(globalCmd, check = false, timeoutSec = 5)

        var appliedCount = 0
        for (pkg in pkgs) {
            if (!ConfigLimits.isAllowedPackage(pkg)) continue
            val dataDir = "/data/data/$pkg"
            val qData = RootShell.quote(dataDir)
            val dirs = listOf("$dataDir/files/exe/ClientSettings", "$dataDir/files/ClientSettings")
            val script = buildString {
                appendLine("OWNER=\$(/system/bin/stat -c '%u:%g' $qData 2>/dev/null)")
                for (dir in dirs) {
                    val qDir = RootShell.quote(dir)
                    val qFile = RootShell.quote("$dir/ClientAppSettings.json")
                    appendLine("/system/bin/mkdir -p $qDir")
                    appendLine("if [ -n \"\$OWNER\" ]; then /system/bin/chown \"\$OWNER\" $qDir; fi")
                    appendLine("/system/bin/chmod 755 $qDir")
                    appendLine("/system/bin/cp $qGlobal $qFile")
                    appendLine("if [ -n \"\$OWNER\" ]; then /system/bin/chown \"\$OWNER\" $qFile; fi")
                    appendLine("/system/bin/chmod 644 $qFile")
                    appendLine("/system/bin/restorecon $qFile 2>/dev/null || true")
                }
            }
            RootShell.runRaw(script, check = false, timeoutSec = 5)
            appliedCount++
        }
        val fpsLabel = if (fpsCap > 0) "${fpsCap.coerceAtLeast(15)} FPS" else "FPS mặc định Noka"
        val gfxLabel = if (lowGraphics) "tắt PostFX/bóng đổ" else "đồ họa gốc"
        return "Đã ghi ClientAppSettings ($fpsLabel, $gfxLabel) cho $appliedCount tab; bấm Rejoin tất cả để game áp dụng."
    }

    override fun collectDiagnostics(pkgs: Collection<String>): JSONObject? {
        // Only auto-collect full apk/dumpsys diagnostics once per process; avoid hammering SurfaceFlinger every 60s.
        if (cachedDiag == null && !diagRefreshing) {
            diagRefreshing = true
            Thread({
                try {
                    refreshDiagnostics(pkgs)
                } catch (_: Exception) {
                } finally {
                    diagRefreshing = false
                }
            }, "NokaDiagWorker").apply {
                isDaemon = true
                start()
            }
        }
        return cachedDiag
    }

    override fun refreshDiagnostics(pkgs: Collection<String>): JSONObject? {
        val diag = NokaApkInspector.collect(context, pkgs)
        cachedDiag = diag
        lastDiagMs = System.currentTimeMillis()
        return diag
    }

    override fun sanitizeNegativeBounds(pkgs: Collection<String>): Int {
        var fixed = 0
        val stacks = try { AndroidInspector.parseStackList(stackListText()) } catch (_: Exception) { emptyMap() }
        val tText = try { tasks() } catch (_: Exception) { "" }
        for (pkg in pkgs) {
            val sBounds = stacks[pkg]?.bounds
            val tId = stacks[pkg]?.taskId ?: AndroidInspector.parseTasks(tText)[pkg]
            val dBounds = tId?.let { AndroidInspector.taskBounds(tText, it).first }
            val b = sBounds ?: dBounds
            if (b != null && (b.left < 0 || b.top < 0 || b.right <= b.left || b.bottom <= b.top)) {
                close(pkg)
                fixed++
            }
        }
        return fixed
    }

    override fun windowFrame(pkg: String): WindowFrameInfo? = AndroidInspector.parseWindowFrame(windows(), pkg)

    override fun systemBarInsets(): Pair<Int, Int> {
        fun dimenPx(name: String, fallback: Int): Int {
            return try {
                val id = context.resources.getIdentifier(name, "dimen", "android")
                if (id > 0) context.resources.getDimensionPixelSize(id) else fallback
            } catch (_: Exception) {
                fallback
            }
        }
        val top = dimenPx("status_bar_height", 24).coerceIn(18, 80)
        val bottom = maxOf(dimenPx("navigation_bar_height", 48), 48).coerceIn(44, 120)
        return top to bottom
    }

    private fun collectInstalledPackages(): Set<String> {
        val found = linkedSetOf<String>()
        try {
            val apps = context.packageManager.getInstalledApplications(0)
            for (ai in apps) {
                found.add(ai.packageName)
            }
        } catch (_: Exception) {
        }
        for (args in listOf(
            listOf("/system/bin/pm", "list", "packages", "--user", "0"),
            listOf("/system/bin/pm", "list", "packages"),
        )) {
            try {
                val res = RootShell.run(args, check = false, timeoutSec = 10)
                if (res.exitCode == 0 && res.output.isNotEmpty()) {
                    res.output.lines()
                        .filter { it.startsWith("package:") }
                        .mapTo(found) { it.removePrefix("package:").trim() }
                }
            } catch (_: Exception) {
            }
        }
        return found
    }

    override fun packages(): List<String> {
        return collectInstalledPackages()
            .filter { ConfigLimits.isAllowedPackage(it) }
            .sorted()
    }

    override fun appLabel(pkg: String): String? {
        return try {
            val ai = context.packageManager.getApplicationInfo(pkg, 0)
            context.packageManager.getApplicationLabel(ai).toString().trim().ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }

    override fun scanDiagnostics(): String {
        val all = collectInstalledPackages()
        val thirdParty = mutableListOf<String>()
        try {
            val pm = context.packageManager
            for (ai in pm.getInstalledApplications(0)) {
                val isSys = (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                if (!isSys && ai.packageName != context.packageName) {
                    val label = pm.getApplicationLabel(ai).toString().trim()
                    thirdParty.add("${ai.packageName} ($label)")
                }
            }
        } catch (_: Exception) {
        }
        val sample = thirdParty.sorted().take(10).joinToString(", ")
        return "Tổng gói=${all.size}; app ngoài=[${sample.ifEmpty { "không có" }}]"
    }

    override fun running(pkg: String): Boolean {
        val res = RootShell.run(listOf("/system/bin/pidof", pkg), check = false, timeoutSec = 5)
        if (res.exitCode !in listOf(0, 1)) throw AgentException("Không kiểm tra được tiến trình Android.")
        return res.exitCode == 0 && Regex("""[\d\s]+""").matches(res.output.trim())
    }

    override fun runningStates(pkgs: Collection<String>): Map<String, Boolean> {
        if (pkgs.isEmpty()) return emptyMap()
        val allowed = pkgs.filter { ConfigLimits.isAllowedPackage(it) }
        if (allowed.isEmpty()) return emptyMap()
        val quoted = allowed.joinToString(" ") { RootShell.quote(it) }
        val cmd = "for p in $quoted; do /system/bin/pidof \"\$p\" >/dev/null 2>&1 && echo \"\$p\"; done"
        val res = RootShell.runRaw(cmd, check = false, timeoutSec = 5)
        if (res.timedOut) return pkgs.associateWith { running(it) }
        val alive = res.output.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return pkgs.associateWith { it in alive }
    }

    override fun tasks(): String =
        RootShell.run(listOf("/system/bin/dumpsys", "activity", "activities"), check = false, timeoutSec = 10).output

    override fun windows(): String =
        RootShell.run(listOf("/system/bin/dumpsys", "window", "windows"), check = false, timeoutSec = 10).output

    override fun surfaces(): String =
        RootShell.run(listOf("/system/bin/dumpsys", "SurfaceFlinger", "--list"), check = false, timeoutSec = 4).output

    override fun uiTreeXml(): String {
        val dumpPath = "/data/local/tmp/rejoin_ui_dump.xml"
        val dumpRes = RootShell.run(listOf("/system/bin/uiautomator", "dump", "--compressed", dumpPath), check = false, timeoutSec = 4)
        if (dumpRes.timedOut || dumpRes.exitCode != 0 || dumpRes.output.contains("ERROR:")) return ""
        val readRes = RootShell.run(listOf("/system/bin/cat", dumpPath), check = false, timeoutSec = 4)
        return if (readRes.output.contains("<hierarchy")) readRes.output else ""
    }

    override fun accessibilityTexts(): Map<String, List<String>>? = RejoinAccessibilityService.snapshot()

    private fun packageUid(pkg: String): Int? {
        uidCache[pkg]?.let { return it }
        try {
            val uid = context.packageManager.getApplicationInfo(pkg, 0).uid
            uidCache[pkg] = uid
            return uid
        } catch (_: Exception) {
        }
        val res = RootShell.run(listOf("/system/bin/stat", "-c", "%u", "/data/data/$pkg"), check = false, timeoutSec = 5)
        val parsed = res.output.trim().toIntOrNull()
        if (parsed != null) uidCache[pkg] = parsed
        return parsed
    }

    override fun udpPeers(pkg: String): Set<UdpPeer>? {
        val uid = packageUid(pkg) ?: return null
        val peers = mutableSetOf<UdpPeer>()
        var readable = false
        for (path in listOf("/proc/net/udp", "/proc/net/udp6")) {
            val content = try {
                File(path).readText()
            } catch (_: Exception) {
                RootShell.run(listOf("/system/bin/cat", path), check = false, timeoutSec = 5).output
            }
            val parsed = AndroidInspector.parseProcNetUdp(content, uid)
            if (parsed != null) {
                readable = true
                peers.addAll(parsed)
            }
        }
        return if (readable) peers else null
    }

    override fun allUdpPeers(pkgs: Collection<String>): Map<String, Set<UdpPeer>> {
        if (pkgs.isEmpty()) return emptyMap()
        val uids = pkgs.mapNotNull { p -> packageUid(p)?.let { p to it } }
        if (uids.isEmpty()) return emptyMap()
        val contents = listOf("/proc/net/udp", "/proc/net/udp6").map { path ->
            try {
                File(path).readText()
            } catch (_: Exception) {
                RootShell.run(listOf("/system/bin/cat", path), check = false, timeoutSec = 5).output
            }
        }
        val out = linkedMapOf<String, MutableSet<UdpPeer>>()
        for ((pkg, uid) in uids) {
            var readable = false
            val set = mutableSetOf<UdpPeer>()
            for (content in contents) {
                val parsed = AndroidInspector.parseProcNetUdp(content, uid)
                if (parsed != null) {
                    readable = true
                    set.addAll(parsed)
                }
            }
            if (readable) out[pkg] = set
        }
        return out
    }

    override fun captureScreenRgba(): ScreenFrame? {
        val path = "/data/local/tmp/.rejoin_cap.png"
        val qPath = RootShell.quote(path)
        val res = RootShell.runRaw("/system/bin/screencap -p $qPath && /system/bin/chmod 644 $qPath", check = false, timeoutSec = 5)
        if (res.timedOut || res.exitCode != 0) return null
        val file = File(path)
        if (!file.exists() || !file.canRead()) return null
        val bmp = BitmapFactory.decodeFile(path) ?: return null
        return try {
            val w = bmp.width
            val h = bmp.height
            if (w <= 0 || h <= 0) return null
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            ScreenFrame(pixels, w, h)
        } finally {
            bmp.recycle()
        }
    }

    override fun findAccessibilityLeaveTap(pkg: String): Pair<Int, Int>? =
        RejoinAccessibilityService.findDisconnectLeaveTap(pkg)

    override fun tapScreen(x: Int, y: Int) {
        RootShell.run(listOf("/system/bin/input", "tap", x.toString(), y.toString()), check = false, timeoutSec = 4)
    }

    override fun windowChecks(pkg: String, uiXml: String?, tasksText: String?, windowsText: String?, surfaceText: String?): WindowChecks {
        val tText = tasksText ?: tasks()
        val wText = windowsText ?: windows()
        val sText = surfaceText ?: surfaces()
        val aMap = accessibilityTexts()
        val treeCheck = if (aMap != null) {
            aMap.containsKey(pkg)
        } else {
            val xml = uiXml ?: uiTreeXml()
            AndroidInspector.checkScreenTree(xml, pkg)
        }
        return WindowChecks(
            taskList = AndroidInspector.checkTaskList(tText, pkg),
            windowManager = AndroidInspector.checkWindowManager(wText, pkg),
            surfaces = AndroidInspector.checkSurfaces(sText, pkg),
            screenTree = treeCheck,
        )
    }

    override fun displaySize(): Pair<Int, Int> {
        try {
            val dm = context.getSystemService(DisplayManager::class.java)
            val disp = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (disp != null) {
                val p = Point()
                @Suppress("DEPRECATION")
                disp.getRealSize(p)
                if (p.x > 0 && p.y > 0) return p.x to p.y
            }
        } catch (_: Exception) {
        }
        val winDisplays = RootShell.run(listOf("/system/bin/dumpsys", "window", "displays"), check = false, timeoutSec = 6).output
        val display = RootShell.run(listOf("/system/bin/dumpsys", "display"), check = false, timeoutSec = 6).output
        val wm = RootShell.run(listOf("/system/bin/wm", "size"), check = false, timeoutSec = 5).output
        return AndroidInspector.parseDisplaySize(wm, display, winDisplays)
            ?: throw AgentException("Không đọc được kích thước màn hình.")
    }

    override fun freeformSupported(): Boolean {
        cachedFreeformSupported?.let { return it }
        return try {
            val features = RootShell.run(listOf("/system/bin/pm", "list", "features"), check = false, timeoutSec = 8).output
            val setting = RootShell.run(listOf("/system/bin/settings", "get", "global", "enable_freeform_support"), check = false, timeoutSec = 5).output
            val help = RootShell.run(listOf("/system/bin/am", "help"), check = false, timeoutSec = 5).output
            val supported = (features.contains("android.software.freeform_window_management") || setting.trim() == "1") &&
                (help.contains("--windowingMode") || help.contains("resize <TASK_ID>") || Build.VERSION.SDK_INT >= 29)
            cachedFreeformSupported = supported
            supported
        } catch (_: Exception) {
            false
        }
    }

    private fun stackListText(): String {
        val amOut = RootShell.run(listOf("/system/bin/am", "stack", "list"), check = false, timeoutSec = 6).output
        if (amOut.contains("taskId=") || amOut.contains("Stack id=")) return amOut
        return RootShell.run(listOf("/system/bin/cmd", "activity", "stack", "list"), check = false, timeoutSec = 6).output
    }

    private fun ensureRuntimeFreeformFlags() {
        if (flagsEnsured) return
        val script = listOf(
            "/system/bin/settings put global enable_freeform_support 1",
            "/system/bin/settings put global force_resizable_activities 1",
            "/system/bin/settings put global hidden_api_policy 1",
            "/system/bin/settings put global hidden_api_policy_p_apps 1",
            "/system/bin/settings put global hidden_api_policy_pre_p_apps 1",
        ).joinToString("; ")
        RootShell.runRaw(script, check = false, timeoutSec = 5)
        flagsEnsured = true
    }

    private fun runWindowHelper(vararg helperArgs: String): ShellResult {
        val apkPath = context.packageCodePath
        val quotedArgs = helperArgs.joinToString(" ") { RootShell.quote(it) }
        val cmd = "CLASSPATH=${RootShell.quote(apkPath)} /system/bin/app_process /system/bin com.rejoin.controller.WindowHelper $quotedArgs"
        return RootShell.runRaw(cmd, check = false, timeoutSec = 8)
    }

    private fun inspectPlacement(pkg: String): TaskPlacement? {
        val tText = tasks()
        val sText = stackListText()
        val fromStacks = AndroidInspector.parseStackList(sText)[pkg]
        val taskIdFromDump = AndroidInspector.parseTasks(tText)[pkg]
        val taskId = taskIdFromDump ?: fromStacks?.taskId ?: return null
        val (dumpRect, dumpFreeform) = AndroidInspector.taskBounds(tText, taskId)
        val dumpStackId = AndroidInspector.taskStackId(tText, taskId)
        val stackId = fromStacks?.stackId ?: dumpStackId
        val rect = fromStacks?.bounds ?: dumpRect
        val freeform = dumpFreeform || (fromStacks?.freeform == true)
        return TaskPlacement(pkg = pkg, taskId = taskId, stackId = stackId, bounds = rect, freeform = freeform)
    }

    private fun waitForTaskId(pkg: String, timeoutMs: Long = 12_000L): TaskPlacement {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val placement = inspectPlacement(pkg)
            if (placement != null) return placement
            Thread.sleep(450)
        }
        throw AgentException("Chưa tìm thấy cửa sổ đang hoạt động của $pkg")
    }

    private fun switchTaskWindowingMode(taskId: Int, mode: Int) {
        runWindowHelper("mode", taskId.toString(), mode.toString())
        RootShell.run(listOf("/system/bin/am", "task", "set-windowing-mode", taskId.toString(), mode.toString()), check = false, timeoutSec = 5)
        RootShell.run(listOf("/system/bin/cmd", "activity", "task", "set-windowing-mode", taskId.toString(), mode.toString()), check = false, timeoutSec = 5)
    }

    private fun switchTaskToFreeform(taskId: Int) = switchTaskWindowingMode(taskId, 5)

    private fun nokaTitleBarHeightPx(): Int =
        (48f * context.resources.displayMetrics.density).toInt().coerceIn(32, 96)

    private fun inputDump(): String =
        RootShell.run(listOf("/system/bin/dumpsys", "input"), check = false, timeoutSec = 5).output

    private fun swipeScreen(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 260) {
        RootShell.run(
            listOf("/system/bin/input", "swipe", x1.toString(), y1.toString(), x2.toString(), y2.toString(), durationMs.toString()),
            check = false,
            timeoutSec = 5,
        )
    }

    private fun isNativeFloatingApp(pkg: String): Boolean {
        nativeFloatingCache[pkg]?.let { return it }
        if (!ConfigLimits.isAllowedPackage(pkg)) return false
        val dataDir = "/data/data/$pkg"
        val qSettings = RootShell.quote("$dataDir/files/cloneSettings.json")
        val qPref = RootShell.quote("$dataDir/shared_prefs/${pkg}_preferences.xml")
        val res = RootShell.runRaw(
            "if grep -qE '\"floatingApp\"[[:space:]]*:[[:space:]]*true' $qSettings 2>/dev/null || " +
                "grep -q 'app_cloner_current_window_' $qPref 2>/dev/null; then echo YES; else echo NO; fi",
            check = false,
            timeoutSec = 3,
        ).output.trim()
        val supported = res.contains("YES")
        nativeFloatingCache[pkg] = supported
        return supported
    }

    override fun nativeFloatingSupported(pkgs: Collection<String>): Boolean {
        val targets = pkgs.filter { ConfigLimits.isAllowedPackage(it) }
        return targets.isNotEmpty() && targets.all { isNativeFloatingApp(it) }
    }

    private fun disableSystemFreeformForNoka() {
        if (systemFreeformCleared) return
        val cur = RootShell.run(listOf("/system/bin/settings", "get", "global", "enable_freeform_support"), check = false, timeoutSec = 3).output.trim()
        if (cur == "1") {
            RootShell.run(listOf("/system/bin/settings", "put", "global", "enable_freeform_support", "0"), check = false, timeoutSec = 3)
            RootShell.run(listOf("/system/bin/settings", "put", "global", "force_resizable_activities", "0"), check = false, timeoutSec = 3)
            cachedFreeformSupported = null
            flagsEnsured = false
        }
        systemFreeformCleared = true
    }

    private fun currentNokaWindowSet(pkg: String): InputWindowSet? {
        val inText = inputDump()
        val parsed = AndroidInspector.parseInputNokaWindows(inText, pkg)
        if (parsed?.mainFrame != null) return parsed
        val wf = windowFrame(pkg)?.frame ?: return parsed
        return InputWindowSet(
            mainFrame = wf,
            titleBar = null,
            leftBorder = null,
            rightBorder = null,
            bottomBorder = null,
        )
    }

    private fun tryTapNokaBarButton(pkg: String, button: NokaBarButton, focusFirst: Boolean = true): Boolean {
        if (focusFirst) {
            focusPackage(pkg)
            Thread.sleep(160)
        }
        val ws = currentNokaWindowSet(pkg) ?: return false
        val main = ws.mainFrame ?: return false
        val titleBarH = nokaTitleBarHeightPx()
        val (barTop, _) = systemBarInsets()
        val minBarY = maxOf(barTop.coerceAtLeast(18) + 2, 20)
        val layout = AndroidInspector.computeNokaBarLayout(main, titleBarHeight = titleBarH, minBarY = minBarY)
        val tapY = ws.titleBar?.let { tb ->
            val safeTop = maxOf(tb.top, minBarY)
            val safeBottom = maxOf(main.top, safeTop + 12)
            (safeTop + safeBottom) / 2
        } ?: layout.minimizeTap.second
        val tapX = when (button) {
            NokaBarButton.MINIMIZE -> layout.minimizeTap.first
            NokaBarButton.MAXIMIZE_RESTORE -> layout.maximizeTap.first
            NokaBarButton.CLOSE -> layout.closeTap.first
        }
        tapScreen(tapX, tapY)
        return true
    }

    override fun showFullscreen(pkg: String, allPkgs: Collection<String>, placeId: String, jobId: String) {
        for (other in allPkgs) {
            if (other == pkg) continue
            try {
                val p = inspectPlacement(other)
                if (p != null && p.freeform) {
                    switchTaskWindowingMode(p.taskId, 1)
                }
            } catch (_: Exception) {
            }
        }
        val (w, h) = displaySize()
        val (barTop, _) = systemBarInsets()

        if (isNativeFloatingApp(pkg)) {
            disableSystemFreeformForNoka()
            val titleBarH = nokaTitleBarHeightPx()
            val fsRect = AndroidInspector.nativeContentBoundsForCell(RectBounds(0, barTop, w, h), titleBarH)
            // Keep app_cloner_original_window_* pointing at the grid cell so tapping [□] later restores the grid cell.
            syncAppClonerWindowPrefs(pkg, fsRect.left, fsRect.top, fsRect.right, fsRect.bottom, stopFirst = false, syncOriginal = false)

            val isRunning = running(pkg)
            val existing = inspectPlacement(pkg)
            if (isRunning && existing != null) {
                if (existing.freeform) {
                    switchTaskWindowingMode(existing.taskId, 1)
                    Thread.sleep(220)
                }
                focusPackage(pkg)
                Thread.sleep(160)
                val cur = currentNokaWindowSet(pkg)?.mainFrame
                if (cur != null) {
                    val alreadyFull = (cur.right - cur.left >= w - 48) && (cur.bottom - cur.top >= h - barTop - titleBarH - 60)
                    if (!alreadyFull) {
                        tryTapNokaBarButton(pkg, NokaBarButton.MAXIMIZE_RESTORE, focusFirst = false)
                        Thread.sleep(240)
                    }
                }
                return
            }

            if (isRunning) {
                close(pkg)
                Thread.sleep(250)
            }
            open(pkg, freeform = false, placeId = placeId, jobId = jobId)
            return
        }

        syncAppClonerWindowPrefs(pkg, 0, barTop, w, h, stopFirst = false, syncOriginal = false)

        val isRunning = running(pkg)
        val existing = inspectPlacement(pkg)
        if (isRunning && existing != null) {
            if (existing.freeform) {
                switchTaskWindowingMode(existing.taskId, 1)
                Thread.sleep(220)
            }
            runWindowHelper("focus", existing.taskId.toString())
            try {
                val comp = resolveLauncher(pkg)
                RootShell.run(
                    listOf(
                        "/system/bin/am", "start", "-W", "--user", "0",
                        "--activity-reorder-to-front", "--windowingMode", "1",
                        "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-n", comp,
                    ),
                    check = false, timeoutSec = 8,
                )
            } catch (_: Exception) {
                focusPackage(pkg)
            }
            return
        }

        if (isRunning) {
            close(pkg)
            Thread.sleep(250)
        }
        open(pkg, freeform = false, placeId = placeId, jobId = jobId)
        try {
            val started = waitForTaskId(pkg, timeoutMs = 8_000L)
            if (started.freeform) switchTaskWindowingMode(started.taskId, 1)
            runWindowHelper("focus", started.taskId.toString())
        } catch (_: Exception) {
        }
    }

    override fun minimizeProfile(pkg: String) {
        if (!running(pkg)) return
        try {
            val existing = inspectPlacement(pkg)
            if (existing != null && existing.freeform) {
                switchTaskWindowingMode(existing.taskId, 1)
                Thread.sleep(200)
            }
        } catch (_: Exception) {
        }
        if (isNativeFloatingApp(pkg) && tryTapNokaBarButton(pkg, NokaBarButton.MINIMIZE, focusFirst = true)) {
            Thread.sleep(220)
            return
        }
        RootShell.run(
            listOf(
                "/system/bin/am", "start", "-W", "--user", "0",
                "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME",
            ),
            check = false, timeoutSec = 6,
        )
    }

    override fun minimizeAll(allPkgs: Collection<String>) {
        for (pkg in allPkgs) {
            try {
                val p = inspectPlacement(pkg)
                if (p != null && p.freeform) {
                    switchTaskWindowingMode(p.taskId, 1)
                }
            } catch (_: Exception) {
            }
        }
        if (nativeFloatingSupported(allPkgs)) {
            val initialInput = inputDump()
            val visiblePkgs = allPkgs.filter { pkg ->
                running(pkg) && AndroidInspector.parseInputNokaWindows(initialInput, pkg)?.mainFrame != null
            }
            for (pkg in visiblePkgs) {
                tryTapNokaBarButton(pkg, NokaBarButton.MINIMIZE, focusFirst = true)
                Thread.sleep(160)
            }
            val afterInput = inputDump()
            val stillVisible = allPkgs.any { AndroidInspector.parseInputNokaWindows(afterInput, it)?.mainFrame != null }
            if (!stillVisible) return
        }
        RootShell.run(
            listOf(
                "/system/bin/am", "start", "-W", "--user", "0",
                "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME",
            ),
            check = false, timeoutSec = 8,
        )
    }

    private fun placementSatisfied(p: TaskPlacement?, target: RectBounds, tolerance: Int = 24): Boolean {
        if (p == null || !p.freeform || p.bounds == null) return false
        return AndroidInspector.boundsMatch(p.bounds, target, tolerance = tolerance)
    }

    private fun resolveLauncher(pkg: String): String {
        val out = RootShell.run(
            listOf(
                "/system/bin/cmd", "package", "resolve-activity", "--brief", "--user", "0",
                "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-p", pkg,
            ),
        ).output
        val lineRe = Regex("""${Regex.escape(pkg)}/[A-Za-z0-9_.${'$'}]+""")
        return out.lines().reversed().map { it.trim() }.firstOrNull { lineRe.matches(it) }
            ?: throw AgentException("Không tìm thấy màn hình mở ứng dụng: $pkg")
    }

    override fun open(pkg: String, freeform: Boolean, placeId: String, jobId: String) {
        val useFreeform = freeform && !isNativeFloatingApp(pkg)
        if (isNativeFloatingApp(pkg)) {
            disableSystemFreeformForNoka()
        }
        val args = mutableListOf("/system/bin/am", "start")
        if (!useFreeform) args.add("-W")
        args.addAll(listOf("--user", "0", "--windowingMode", if (useFreeform) "5" else "1"))
        val uri = ConfigLimits.buildRobloxUri(placeId, jobId)
        if (uri.isNotEmpty()) {
            args.addAll(listOf("-a", "android.intent.action.VIEW", "-d", uri, "-p", pkg))
        } else {
            val comp = resolveLauncher(pkg)
            args.addAll(listOf("-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-n", comp))
        }
        RootShell.run(args, timeoutSec = 20)
    }

    override fun close(pkg: String) {
        if (isNativeFloatingApp(pkg) && running(pkg)) {
            val inText = inputDump()
            if (AndroidInspector.parseInputNokaWindows(inText, pkg)?.mainFrame != null) {
                tryTapNokaBarButton(pkg, NokaBarButton.CLOSE, focusFirst = true)
                Thread.sleep(250)
            }
        }
        if (running(pkg)) {
            RootShell.run(listOf("/system/bin/am", "force-stop", "--user", "0", pkg), check = false, timeoutSec = 10)
        }
    }

    override fun closeAll(pkgs: Collection<String>): Int {
        val allowed = pkgs.filter { ConfigLimits.isAllowedPackage(it) }
        if (allowed.isEmpty()) return 0
        val runningMap = try {
            runningStates(allowed)
        } catch (_: Exception) {
            allowed.associateWith { true }
        }
        val targets = allowed.filter { runningMap[it] == true }
        if (targets.isEmpty()) return 0
        val script = AndroidInspector.buildCloseAllScript(targets)
        if (script.isNotEmpty()) {
            RootShell.runRaw(script, check = false, timeoutSec = 12)
        }
        return targets.size
    }

    override fun focusPackage(pkg: String) {
        val placement = inspectPlacement(pkg) ?: return
        val res = runWindowHelper("focus", placement.taskId.toString())
        if (res.exitCode != 0) {
            val b = windowFrame(pkg)?.frame ?: placement.bounds
            if (b != null && b.right > b.left + 40 && b.bottom > b.top + 60) {
                val tx = (b.left + 20).coerceAtLeast(1)
                val ty = (b.top + 48).coerceAtMost(b.bottom - 10)
                RootShell.run(listOf("/system/bin/input", "tap", tx.toString(), ty.toString()), check = false, timeoutSec = 4)
            }
        }
    }

    private fun syncAppClonerWindowPrefs(
        pkg: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        stopFirst: Boolean,
        syncOriginal: Boolean = false,
    ): Boolean {
        val dataDir = "/data/data/$pkg"
        val prefsDir = "$dataDir/shared_prefs"
        val prefPath = "$prefsDir/${pkg}_preferences.xml"
        val markerCheck = RootShell.runRaw(
            "if [ -f ${RootShell.quote(prefPath)} ] || [ -f ${RootShell.quote("$dataDir/files/cloneSettings.json")} ]; then echo YES; fi",
            check = false,
            timeoutSec = 3,
        ).output
        if (!markerCheck.contains("YES")) return false

        val existing = RootShell.run(listOf("/system/bin/cat", prefPath), check = false, timeoutSec = 3).output
        val cur = AndroidInspector.parseAppClonerWindowBounds(existing)
        if (!syncOriginal && cur != null && cur.left == left && cur.top == top && cur.right == right && cur.bottom == bottom) {
            return false
        }

        if (stopFirst) {
            close(pkg)
            Thread.sleep(220)
        }
        val updated = AndroidInspector.upsertAppClonerWindowXml(existing, left, top, right, bottom, syncOriginal = syncOriginal)
        if (updated == existing) return false
        val tmpPath = "$prefsDir/.rejoin_win_tmp.xml"
        val qData = RootShell.quote(dataDir)
        val qPrefsDir = RootShell.quote(prefsDir)
        val qTmp = RootShell.quote(tmpPath)
        val qPref = RootShell.quote(prefPath)
        val cmd = buildString {
            appendLine("OWNER=\$(/system/bin/stat -c '%u:%g' $qData 2>/dev/null)")
            appendLine("/system/bin/mkdir -p $qPrefsDir")
            appendLine("if [ -n \"\$OWNER\" ]; then /system/bin/chown \"\$OWNER\" $qPrefsDir; fi")
            appendLine("/system/bin/chmod 771 $qPrefsDir")
            appendLine("cat <<'REJOIN_PREF_EOF' > $qTmp")
            append(updated.trimEnd()).appendLine()
            appendLine("REJOIN_PREF_EOF")
            appendLine("if [ -n \"\$OWNER\" ]; then /system/bin/chown \"\$OWNER\" $qTmp; fi")
            appendLine("/system/bin/chmod 660 $qTmp")
            appendLine("/system/bin/mv $qTmp $qPref")
            appendLine("/system/bin/restorecon $qPref 2>/dev/null || true")
        }
        RootShell.runRaw(cmd, check = false, timeoutSec = 5)
        return true
    }

    override fun resetAppClonerWindows(pkgs: Collection<String>) {
        for (pkg in pkgs) {
            try {
                syncAppClonerWindowPrefs(pkg, 256, 173, 1024, 583, stopFirst = false, syncOriginal = true)
            } catch (_: Exception) {
            }
        }
    }

    private fun resizeNativeFloating(
        pkg: String,
        safeBounds: RectBounds,
        launch: Boolean,
        placeId: String,
        jobId: String,
    ): Int {
        disableSystemFreeformForNoka()
        val titleBarH = nokaTitleBarHeightPx()
        val (barTop, _) = systemBarInsets()
        val (dispW, dispH) = displaySize()
        val minBarY = maxOf(barTop.coerceAtLeast(18) + 2, 20)
        val targetContent = AndroidInspector.nativeContentBoundsForCell(safeBounds, titleBarH)

        syncAppClonerWindowPrefs(
            pkg,
            targetContent.left,
            targetContent.top,
            targetContent.right,
            targetContent.bottom,
            stopFirst = false,
            syncOriginal = true,
        )

        var existing = inspectPlacement(pkg)
        val isRunning = running(pkg)
        if (existing != null && existing.freeform) {
            switchTaskWindowingMode(existing.taskId, 1)
            Thread.sleep(240)
            existing = inspectPlacement(pkg) ?: existing
        }

        if (!isRunning) {
            if (!launch) return existing?.taskId ?: 0
            open(pkg, freeform = false, placeId = placeId, jobId = jobId)
            val started = waitForTaskId(pkg)
            if (started.freeform) switchTaskWindowingMode(started.taskId, 1)
            if (resizeDiag == null) {
                resizeDiag = "Ô1 NokaNổi=[${targetContent.left},${targetContent.top}..${targetContent.right},${targetContent.bottom}]"
            }
            return started.taskId
        }

        if (launch) {
            open(pkg, freeform = false, placeId = placeId, jobId = jobId)
            Thread.sleep(200)
        }

        focusPackage(pkg)
        Thread.sleep(180)
        var ws = currentNokaWindowSet(pkg)
        var cur = ws?.mainFrame
        if (cur == null) {
            Thread.sleep(260)
            ws = currentNokaWindowSet(pkg)
            cur = ws?.mainFrame
        }
        if (cur == null) {
            if (resizeDiag == null) {
                resizeDiag = "Ô1 Đã lưu cấu hình Noka; chờ cửa sổ sẵn sàng"
            }
            return existing?.taskId ?: 1
        }

        fun dragTitleBar(dx: Int, dy: Int) {
            var remDx = dx
            var remDy = dy
            repeat(2) {
                if (abs(remDx) <= 10 && abs(remDy) <= 10) return
                val f = ws?.mainFrame ?: return
                val bl = AndroidInspector.computeNokaBarLayout(f, titleBarH, minBarY)
                val sx = bl.titleDragPoint.first.coerceIn(12, dispW - 12)
                val sy = ws?.titleBar?.let { tb ->
                    val safeTop = maxOf(tb.top, minBarY)
                    val safeBot = maxOf(f.top, safeTop + 12)
                    (safeTop + safeBot) / 2
                } ?: bl.titleDragPoint.second
                val clampedSy = sy.coerceIn(minBarY, dispH - 24)
                val ex = (sx + remDx).coerceIn(8, dispW - 8)
                val ey = (clampedSy + remDy).coerceIn(minBarY, dispH - 20)
                if (abs(ex - sx) <= 4 && abs(ey - clampedSy) <= 4) return
                swipeScreen(sx, clampedSy, ex, ey, durationMs = 280)
                Thread.sleep(200)
                ws = currentNokaWindowSet(pkg)
                val nf = ws?.mainFrame ?: return
                remDx -= (nf.left - f.left)
                remDy -= (nf.top - f.top)
            }
        }

        if (!AndroidInspector.boundsMatch(cur, targetContent, tolerance = 22)) {
            val isMaximized = (cur.right - cur.left >= dispW - 48) && (cur.bottom - cur.top >= dispH - barTop - titleBarH - 60)
            if (isMaximized) {
                tryTapNokaBarButton(pkg, NokaBarButton.MAXIMIZE_RESTORE, focusFirst = false)
                Thread.sleep(300)
                ws = currentNokaWindowSet(pkg)
                cur = ws?.mainFrame ?: cur
            }
        }

        if (!AndroidInspector.boundsMatch(cur, targetContent, tolerance = 22)) {
            val targetW = targetContent.right - targetContent.left
            val targetH = targetContent.bottom - targetContent.top
            if (cur.right > dispW - 10 && targetW < (cur.right - cur.left) - 24 && cur.left > 40) {
                dragTitleBar(-minOf(cur.left, 220), 0)
                cur = ws?.mainFrame ?: cur
            }
            if (cur.bottom > dispH - 10 && targetH < (cur.bottom - cur.top) - 24 && cur.top > minBarY + titleBarH + 24) {
                dragTitleBar(0, -minOf(cur.top - minBarY - titleBarH, 160))
                cur = ws?.mainFrame ?: cur
            }

            val curW = cur.right - cur.left
            if (abs(curW - targetW) > 18) {
                if (cur.right <= dispW - 8) {
                    val hx = ws?.rightBorder?.let { (it.left + it.right) / 2 } ?: (cur.right + 10)
                    val my = ((cur.top + cur.bottom) / 2).coerceIn(cur.top + 8, cur.bottom - 8)
                    val toX = (hx + (targetW - curW)).coerceIn(cur.left + 120, dispW - 4)
                    swipeScreen(hx.coerceIn(4, dispW - 4), my, toX, my, durationMs = 260)
                    Thread.sleep(190)
                    ws = currentNokaWindowSet(pkg)
                    cur = ws?.mainFrame ?: cur
                } else if (cur.left >= 14) {
                    val hx = ws?.leftBorder?.let { (it.left + it.right) / 2 } ?: (cur.left - 10)
                    val my = ((cur.top + cur.bottom) / 2).coerceIn(cur.top + 8, cur.bottom - 8)
                    val toX = (hx + (curW - targetW)).coerceIn(4, cur.right - 120)
                    swipeScreen(hx.coerceIn(4, dispW - 4), my, toX, my, durationMs = 260)
                    Thread.sleep(190)
                    ws = currentNokaWindowSet(pkg)
                    cur = ws?.mainFrame ?: cur
                }
            }

            val curH = cur.bottom - cur.top
            if (abs(curH - targetH) > 18 && cur.bottom <= dispH - 8) {
                val hy = ws?.bottomBorder?.let { (it.top + it.bottom) / 2 } ?: (cur.bottom + 10)
                val mx = ((cur.left + cur.right) / 2).coerceIn(cur.left + 20, cur.right - 20)
                val toY = (hy + (targetH - curH)).coerceIn(cur.top + 80, dispH - 4)
                swipeScreen(mx, hy.coerceIn(4, dispH - 4), mx, toY, durationMs = 260)
                Thread.sleep(190)
                ws = currentNokaWindowSet(pkg)
                cur = ws?.mainFrame ?: cur
            }

            dragTitleBar(targetContent.left - cur.left, targetContent.top - cur.top)
            ws = currentNokaWindowSet(pkg)
            cur = ws?.mainFrame ?: cur
        }

        if (resizeDiag == null) {
            resizeDiag = "Ô1 NokaNổi=[${cur.left},${cur.top}..${cur.right},${cur.bottom}]"
        }
        return existing?.taskId ?: 1
    }

    override fun resize(pkg: String, bounds: RectBounds, launch: Boolean, placeId: String, jobId: String): Int {
        val safeBounds = RectBounds(
            left = bounds.left.coerceAtLeast(0),
            top = bounds.top.coerceAtLeast(0),
            right = maxOf(bounds.right, bounds.left.coerceAtLeast(0) + 160),
            bottom = maxOf(bounds.bottom, bounds.top.coerceAtLeast(0) + 120),
        )

        if (isNativeFloatingApp(pkg)) {
            return resizeNativeFloating(pkg, safeBounds, launch, placeId, jobId)
        }

        ensureRuntimeFreeformFlags()
        if (Build.VERSION.SDK_INT >= 30) {
            RootShell.run(listOf("/system/bin/am", "compat", "enable", "FORCE_RESIZE_APP", pkg), check = false, timeoutSec = 3)
        }
        val targetW = safeBounds.right - safeBounds.left
        val targetH = safeBounds.bottom - safeBounds.top
        val prefsUpdated = syncAppClonerWindowPrefs(pkg, 0, 0, targetW, targetH, stopFirst = false)
        val existingPre = if (!prefsUpdated) inspectPlacement(pkg) else null
        if (existingPre?.bounds != null && (existingPre.bounds.left < 0 || existingPre.bounds.top < 0)) {
            close(pkg)
            Thread.sleep(250)
        }
        if (launch) open(pkg, freeform = true, placeId = placeId, jobId = jobId)

        var current = waitForTaskId(pkg)
        if (!launch && placementSatisfied(current, safeBounds, tolerance = 16)) {
            return current.taskId
        }
        val beforeRect = current.bounds

        if (!current.freeform) {
            switchTaskToFreeform(current.taskId)
            Thread.sleep(250)
            current = inspectPlacement(pkg) ?: current
            if (!current.freeform && launch) {
                // Existing fullscreen task refused to switch mode: relaunch cleanly into freeform stack.
                close(pkg)
                Thread.sleep(300)
                open(pkg, freeform = true, placeId = placeId, jobId = jobId)
                current = waitForTaskId(pkg)
            }
        }

        val trace = mutableListOf<String>()

        fun applyOnce(rect: RectBounds, initial: TaskPlacement): Pair<TaskPlacement, Boolean> {
            val taskId = initial.taskId
            val stackId = initial.stackId ?: 0
            val strategies: List<Pair<String, () -> ShellResult>> = buildList {
                add("helper" to {
                    runWindowHelper(
                        "resize", taskId.toString(),
                        rect.left.toString(), rect.top.toString(), rect.right.toString(), rect.bottom.toString(),
                        stackId.toString(),
                    )
                })
                add("am-task-space" to {
                    RootShell.run(
                        listOf("/system/bin/am", "task", "resize", taskId.toString(), rect.left.toString(), rect.top.toString(), rect.right.toString(), rect.bottom.toString()),
                        check = false, timeoutSec = 6,
                    )
                })
                add("am-task-comma" to {
                    RootShell.run(
                        listOf("/system/bin/am", "task", "resize", taskId.toString(), "${rect.left},${rect.top},${rect.right},${rect.bottom}"),
                        check = false, timeoutSec = 6,
                    )
                })
                add("cmd-task-space" to {
                    RootShell.run(
                        listOf("/system/bin/cmd", "activity", "task", "resize", taskId.toString(), rect.left.toString(), rect.top.toString(), rect.right.toString(), rect.bottom.toString()),
                        check = false, timeoutSec = 6,
                    )
                })
                if (stackId > 0) {
                    add("helper-stack" to {
                        runWindowHelper(
                            "stack-resize", stackId.toString(),
                            rect.left.toString(), rect.top.toString(), rect.right.toString(), rect.bottom.toString(),
                        )
                    })
                    add("am-stack-space" to {
                        RootShell.run(
                            listOf("/system/bin/am", "stack", "resize", stackId.toString(), rect.left.toString(), rect.top.toString(), rect.right.toString(), rect.bottom.toString()),
                            check = false, timeoutSec = 6,
                        )
                    })
                    add("am-stack-comma" to {
                        RootShell.run(
                            listOf("/system/bin/am", "stack", "resize", stackId.toString(), "${rect.left},${rect.top},${rect.right},${rect.bottom}"),
                            check = false, timeoutSec = 6,
                        )
                    })
                }
            }
            var latest = initial
            for ((name, step) in strategies) {
                val res = step()
                trace.add("$name(${res.exitCode}):${res.output.replace('\n', ' ').take(60)}")
                Thread.sleep(220)
                latest = inspectPlacement(pkg) ?: latest
                if (placementSatisfied(latest, rect, tolerance = 24)) {
                    return latest to true
                }
            }
            val r = latest.bounds
            val originMoved = latest.freeform && r != null && r != beforeRect &&
                abs(r.left - rect.left) <= 36 && abs(r.top - rect.top) <= 36
            return latest to originMoved
        }

        val (latest, ok) = applyOnce(safeBounds, current)
        if (!ok) {
            val afterRect = latest.bounds
            throw AgentException(
                "Không đổi được vị trí lưới cho $pkg (taskId=${current.taskId}, stack=${latest.stackId}, freeform=${latest.freeform}, " +
                    "đích=[${safeBounds.left},${safeBounds.top},${safeBounds.right},${safeBounds.bottom}], " +
                    "thực tế=${afterRect?.let { "[${it.left},${it.top},${it.right},${it.bottom}]" } ?: "null"}). " +
                    trace.joinToString(" | ").take(200),
            )
        }

        if (resizeDiag == null) {
            val winDump = windows()
            val wf = AndroidInspector.parseWindowFrame(winDump, pkg)
            val tb = latest.bounds?.let { "[${it.left},${it.top}..${it.right},${it.bottom}]" } ?: "null"
            val fb = wf?.frame?.let { "[${it.left},${it.top}..${it.right},${it.bottom}]" } ?: "null"
            val summary = AndroidInspector.summarizeWindowLines(winDump, pkg).take(120)
            resizeDiag = "Ô1 Task=$tb Win=$fb ($summary)"
        }
        return latest.taskId
    }

    override fun setFreeformFlags(enabled: Boolean, previousBackup: Map<String, String>?): Map<String, String> {
        cachedFreeformSupported = null
        val names = listOf("enable_freeform_support", "force_resizable_activities")
        if (enabled) {
            val backup = previousBackup ?: names.associateWith {
                RootShell.run(listOf("/system/bin/settings", "get", "global", it), check = false).output
            }
            for (name in names) {
                RootShell.run(listOf("/system/bin/settings", "put", "global", name, "1"))
            }
            systemFreeformCleared = false
            return backup
        }
        val restore = previousBackup
        if (restore != null) {
            for ((name, value) in restore) {
                if (value == "null" || value.isEmpty()) {
                    RootShell.run(listOf("/system/bin/settings", "delete", "global", name), check = false)
                } else {
                    RootShell.run(listOf("/system/bin/settings", "put", "global", name, value), check = false)
                }
            }
        } else {
            for (name in names) {
                RootShell.run(listOf("/system/bin/settings", "put", "global", name, "0"), check = false)
            }
        }
        flagsEnsured = false
        systemFreeformCleared = true
        return emptyMap()
    }

    override fun deviceInfo(): Pair<String, String> {
        cachedDeviceInfo?.let { return it }
        val model = RootShell.run(listOf("/system/bin/getprop", "ro.product.model"), check = false, timeoutSec = 5).output
        return ((model.ifEmpty { "Redfinger Device" }) to Build.VERSION.RELEASE).also { cachedDeviceInfo = it }
    }
}
