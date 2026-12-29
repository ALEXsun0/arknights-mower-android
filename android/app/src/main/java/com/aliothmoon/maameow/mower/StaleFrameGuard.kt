package com.aliothmoon.maameow.mower

/** Only clear frames belonging to a game we have actually seen on this display. */
internal class StaleFrameGuard {
    private var owner: Pair<Int, String>? = null
    private var missingFrame = -1L

    fun observe(display: Int, pkg: String, frame: Long, onDisplay: Boolean, gone: Boolean,
                empty: () -> Boolean, clear: (Long) -> Boolean) {
        val target = display to pkg
        if (display <= 0 || owner != target || onDisplay || !gone || frame <= 0) {
            owner = if (display > 0 && onDisplay) target else if (owner == target) owner else null
            missingFrame = -1
            return
        }
        val confirmed = missingFrame == frame
        missingFrame = -1
        if (!empty()) return
        if (confirmed && clear(frame)) owner = null else missingFrame = frame
    }

    companion object {
        private val heading = Regex("^Display #(\\d+)\\b")
        fun emptyDisplay(dump: String, display: Int): Boolean {
            var found = false
            for (line in dump.lineSequence()) {
                val id = heading.find(line)?.groupValues?.get(1)?.toIntOrNull()
                if (id != null) {
                    if (found) break
                    found = id == display
                } else if (found && ("Task{" in line || "ActivityRecord{" in line || "Stack #" in line)) {
                    return false
                }
            }
            return found && display > 0
        }
    }
}
