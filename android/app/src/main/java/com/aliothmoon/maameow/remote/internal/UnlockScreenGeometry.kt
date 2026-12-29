package com.aliothmoon.maameow.remote.internal

/** Called under the parser lock; never sample the app orientation before a real contact. */
internal class RecordingScreenGeometry {
    var screen: ScreenGeometry? = null
        private set
    var changed = false
        private set

    fun onStrokeStart(current: ScreenGeometry) {
        if (screen == null) screen = current
        else if (screen != current) changed = true
    }
}

/** Give keyguard time to appear, then require a stable size and rotation within a bounded wait. */
internal fun awaitStableScreenGeometry(
    read: () -> ScreenGeometry,
    now: () -> Long,
    sleep: (Long) -> Unit,
    settleMs: Long = 800L,
): ScreenGeometry? {
    sleep(settleMs)
    val deadline = now() + 2_200L
    var candidate = read()
    var since = now()
    while (now() < deadline) {
        sleep(100L)
        val current = read()
        val at = now()
        if (at >= deadline) return null
        if (current != candidate) {
            candidate = current
            since = at
        } else if (at - since >= 400L) {
            return current
        }
    }
    return null
}
