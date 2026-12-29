package com.aliothmoon.maameow.mower

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Read debuggerd's crash buffer after exit. Do not replace ART's signal handlers. */
internal object NativeCrashReport {
    private val pending = AtomicReference<String>()
    private val debug = Regex("""^F/DEBUG\s*\(\s*(\d+)\):\s*(.*)$""")
    private val header = Regex("""pid:\s*(\d+),.*>>>\s*(\S+)\s*<<<.*""")
    private val signal = Regex("""signal (\d+) \((SIG[A-Z0-9]+)\).*""")
    private val frame = Regex("""(#\d+)\s+pc\s+([0-9a-fA-F]{1,16})\s+(\S+).*""")
    private val library = Regex("""[a-zA-Z0-9_.+-]{1,128}""")

    fun parse(lines: Sequence<String>, pid: Int, process: String): String? {
        var writer: String? = null
        var cause = ""
        val stack = ArrayList<String>()
        for (line in lines) {
            val (source, body) = debug.matchEntire(line)?.destructured ?: continue
            if (body.startsWith("pid:") || body.startsWith("*** ***")) {
                val identity = header.matchEntire(body)
                if (identity?.groupValues?.get(1)?.toIntOrNull() == pid && identity.groupValues[2] == process) {
                    writer = source
                    cause = ""
                    stack.clear()
                } else if (writer == source) writer = null
                continue
            }
            if (writer != source) continue
            signal.matchEntire(body)?.let { cause = it.groupValues[2] }
            if (stack.size >= 48) continue
            val (number, pc, path) = frame.matchEntire(body)?.destructured ?: continue
            val module = path.substringAfterLast('/').takeIf { library.matches(it) } ?: "unknown"
            stack.add("$number pc $pc $module")
        }
        if (stack.isEmpty()) return null
        return "Native crash $process pid=$pid $cause\n" + stack.joinToString("\n")
    }

    fun take(): String? = pending.getAndSet(null)

    fun collect(pid: Int, process: String) {
        if (pid <= 0) return
        thread(name = "maa-crash-report", isDaemon = true) {
            runCatching {
                val child = ProcessBuilder("/system/bin/logcat", "-b", "crash", "-d", "-t", "512",
                    "-v", "brief", "DEBUG:F", "*:S").start()
                try {
                    val reader = thread(isDaemon = true, name = "maa-crash-reader") {
                        runCatching {
                            child.inputStream.bufferedReader().useLines {
                                parse(it.take(1024), pid, process)?.let(pending::set)
                            }
                        }
                    }
                    if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly()
                    reader.join(500)
                } finally {
                    if (child.isAlive) child.destroyForcibly()
                    child.inputStream.close()
                    child.errorStream.close()
                    child.outputStream.close()
                }
            }.onFailure { android.util.Log.w("Mower", "系统未提供原生崩溃记录") }
        }
    }
}
