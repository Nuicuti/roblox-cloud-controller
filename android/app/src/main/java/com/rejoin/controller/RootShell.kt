package com.rejoin.controller

import android.os.Process
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

data class ShellResult(val exitCode: Int, val output: String, val timedOut: Boolean = false)

object RootShell {
    private val ERROR_RE = Regex("""(?m)^(Error:|Exception |java\.|SecurityException)""")
    private const val MAX_OUTPUT_CHARS = 262_144

    private class PersistentSession(
        val proc: Process,
        val writer: BufferedWriter,
        val lines: LinkedBlockingQueue<String>,
    ) {
        val eofToken: String = "__REJOIN_PIPE_EOF_${UUID.randomUUID()}__"
        private val reader: Thread = Thread({
            try {
                proc.inputStream.bufferedReader().useLines { seq ->
                    for (line in seq) {
                        lines.offer(line)
                    }
                }
            } catch (_: Exception) {
            } finally {
                lines.offer(eofToken)
            }
        }, "RejoinRootShellReader").apply {
            isDaemon = true
            start()
        }

        fun destroy() {
            try {
                writer.close()
            } catch (_: Exception) {
            }
            try {
                proc.destroyForcibly()
            } catch (_: Exception) {
            }
            reader.interrupt()
        }
    }

    private val sessionLock = Any()
    private var persistentSession: PersistentSession? = null
    @Volatile
    private var persistentRetryAfterMs: Long = 0L

    fun quote(arg: String): String = "'" + arg.replace("'", "'\\''") + "'"

    fun joinArgs(args: List<String>): String = args.joinToString(" ") { quote(it) }

    internal fun buildSessionScript(shellCommand: String, marker: String): String {
        val body = shellCommand.trim().ifEmpty { ":" }
        return buildString {
            append("__rc=0\n(\n")
            append(body)
            append("\n) </dev/null || __rc=$?\necho \"\"\necho ")
            append(quote("$marker:"))
            append("\"\$__rc\"\n")
        }
    }

    internal fun parseSentinelLine(line: String, marker: String): Int? {
        val prefix = "$marker:"
        if (!line.startsWith(prefix)) return null
        return line.substring(prefix.length).trim().toIntOrNull()
    }

    fun run(args: List<String>, check: Boolean = true, timeoutSec: Long = 15): ShellResult {
        return runRaw(joinArgs(args), check = check, timeoutSec = timeoutSec)
    }

    fun shutdown() {
        synchronized(sessionLock) {
            destroySessionLocked()
        }
    }

    private fun destroySessionLocked() {
        val old = persistentSession
        persistentSession = null
        old?.destroy()
    }

    private fun ensureSessionLocked(): PersistentSession? {
        val existing = persistentSession
        if (existing != null && existing.proc.isAlive) {
            return existing
        }
        destroySessionLocked()
        return try {
            val proc = ProcessBuilder("su")
                .redirectErrorStream(true)
                .start()
            val writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
            val session = PersistentSession(proc, writer, LinkedBlockingQueue())
            val probe = execInSessionLocked(session, "/system/bin/id -u", timeoutSec = 3)
            if (probe != null && !probe.timedOut && probe.exitCode == 0 && probe.output.lines().any { it.trim() == "0" }) {
                persistentSession = session
                session
            } else {
                session.destroy()
                persistentRetryAfterMs = System.currentTimeMillis() + 60_000L
                null
            }
        } catch (_: Exception) {
            persistentRetryAfterMs = System.currentTimeMillis() + 60_000L
            null
        }
    }

    private fun execInSessionLocked(session: PersistentSession, shellCommand: String, timeoutSec: Long): ShellResult? {
        val marker = "__REJOIN_EOF_${UUID.randomUUID().toString().replace("-", "").take(12)}__"
        val script = buildSessionScript(shellCommand, marker)
        session.lines.clear()
        try {
            session.writer.write(script)
            session.writer.flush()
        } catch (_: Exception) {
            return null
        }

        val buffer = StringBuilder()
        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec.coerceAtLeast(1L))
        while (true) {
            val remainingNs = deadlineNs - System.nanoTime()
            if (remainingNs <= 0L) {
                return ShellResult(-1, buffer.toString().trim(), timedOut = true)
            }
            val line = try {
                session.lines.poll(remainingNs, TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return ShellResult(-1, buffer.toString().trim(), timedOut = true)
            }
            if (line == null) {
                return ShellResult(-1, buffer.toString().trim(), timedOut = true)
            }
            if (line == session.eofToken) {
                return null
            }
            val exitCode = parseSentinelLine(line, marker)
            if (exitCode != null) {
                return ShellResult(exitCode, buffer.toString().trim(), timedOut = false)
            }
            if (buffer.length < MAX_OUTPUT_CHARS) {
                buffer.append(line).append('\n')
            }
        }
    }

    private fun runInSessionLocked(shellCommand: String, timeoutSec: Long): ShellResult? {
        val session = ensureSessionLocked() ?: return null
        val res = execInSessionLocked(session, shellCommand, timeoutSec)
        if (res == null || res.timedOut) {
            destroySessionLocked()
            if (res == null) {
                // Respawn once if the previous shell exited cleanly (e.g. ROM su closed).
                val fresh = ensureSessionLocked() ?: return null
                val retry = execInSessionLocked(fresh, shellCommand, timeoutSec)
                if (retry == null || retry.timedOut) {
                    destroySessionLocked()
                }
                return retry
            }
        }
        return res
    }

    fun runRaw(shellCommand: String, check: Boolean = true, timeoutSec: Long = 15): ShellResult {
        val cmd = shellCommand.trim().ifEmpty { ":" }
        val nowMs = System.currentTimeMillis()
        if (nowMs >= persistentRetryAfterMs) {
            val sessionRes = synchronized(sessionLock) {
                runInSessionLocked(cmd, timeoutSec)
            }
            if (sessionRes != null) {
                if (sessionRes.timedOut) {
                    if (check) throw AgentException("Lệnh root quá thời gian chờ (${timeoutSec}s).")
                    return sessionRes
                }
                val failed = sessionRes.exitCode != 0 || ERROR_RE.containsMatchIn(sessionRes.output)
                if (failed && check) {
                    throw AgentException(sessionRes.output.take(500).ifEmpty { "Lệnh Android không thành công." })
                }
                return sessionRes
            }
        }
        return runOneShot(cmd, check = check, timeoutSec = timeoutSec)
    }

    private fun runOneShot(shellCommand: String, check: Boolean = true, timeoutSec: Long = 15): ShellResult {
        val proc = ProcessBuilder("su", "-c", shellCommand)
            .redirectErrorStream(true)
            .start()
        val buffer = StringBuilder()
        val reader = Thread {
            try {
                proc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (buffer.length < MAX_OUTPUT_CHARS) {
                            buffer.append(line).append('\n')
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        reader.isDaemon = true
        reader.start()

        val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            reader.join(300)
            if (check) throw AgentException("Lệnh root quá thời gian chờ (${timeoutSec}s).")
            return ShellResult(-1, buffer.toString().trim(), timedOut = true)
        }
        reader.join(500)
        val out = buffer.toString().trim()
        val code = proc.exitValue()
        val failed = code != 0 || ERROR_RE.containsMatchIn(out)
        if (failed && check) {
            throw AgentException(out.take(500).ifEmpty { "Lệnh Android không thành công." })
        }
        return ShellResult(code, out, timedOut = false)
    }

    fun hasRoot(): Boolean {
        return try {
            val res = run(listOf("/system/bin/id", "-u"), check = false, timeoutSec = 5)
            res.exitCode == 0 && res.output.trim() == "0"
        } catch (_: Exception) {
            false
        }
    }

    fun hardenRuntime(packageName: String) {
        val pid = Process.myPid()
        val qPkg = quote(packageName)
        val script = listOf(
            "echo -1000 > /proc/$pid/oom_score_adj 2>/dev/null || true",
            "/system/bin/dumpsys deviceidle whitelist +$qPkg >/dev/null 2>&1 || true",
            "/system/bin/cmd appops set $qPkg RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true",
            "/system/bin/cmd appops set $qPkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true",
            "/system/bin/cmd appops set $qPkg START_FOREGROUND allow >/dev/null 2>&1 || true",
            "/system/bin/am set-standby-bucket $qPkg active >/dev/null 2>&1 || true",
            "/system/bin/settings put global settings_enable_monitor_phantom_procs false >/dev/null 2>&1 || true",
        ).joinToString("\n")
        try {
            runRaw(script, check = false, timeoutSec = 8)
        } catch (_: Exception) {
        }
        ensureAccessibilityEnabled(packageName)
    }

    fun ensureAccessibilityEnabled(packageName: String) {
        try {
            val accService = "$packageName/${RejoinAccessibilityService::class.java.name}"
            val currentAcc = run(
                listOf("/system/bin/settings", "get", "secure", "enabled_accessibility_services"),
                check = false,
                timeoutSec = 4,
            ).output.trim()
            val entries = currentAcc
                .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
                ?.split(':')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toMutableList()
                ?: mutableListOf()
            val updateCmds = mutableListOf<String>()
            if (accService !in entries) {
                entries.add(accService)
                updateCmds.add(joinArgs(listOf("/system/bin/settings", "put", "secure", "enabled_accessibility_services", entries.joinToString(":"))))
            }
            updateCmds.add("/system/bin/settings put secure accessibility_enabled 1")
            runRaw(updateCmds.joinToString("; "), check = false, timeoutSec = 4)
        } catch (_: Exception) {
        }
    }
}
