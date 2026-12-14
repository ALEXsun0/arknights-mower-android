package com.aliothmoon.maameow.mower

import com.aliothmoon.maameow.remote.internal.wakeIndependentDisplay
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeowRecoveryTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun staleRecoveryDoesNotUndoNewSession() {
        val folder = files.newFolder()
        var mode = "deny"
        val pkg = "com.hypergryph.arknights"
        RecoveryJournal(folder).use { first ->
            assertTrue(first.claim(10))
            val session = GameAudioSession({ mode }, { _, value -> mode = value }, first::saveAudio)
            session.set(pkg, "ignore")
            assertEquals("ignore", mode)
            assertEquals(mapOf(pkg to "deny"), first.audio())
        }
        RecoveryJournal(folder).use { next ->
            assertTrue(next.claim(11, previous = 10))
            GameAudioSession({ mode }, { _, value -> mode = value }, next::saveAudio).recover(next.audio())
            assertEquals("deny", mode)
            assertTrue(next.audio().isEmpty())
        }
        RecoveryJournal(folder).use { assertFalse(it.claim(12, previous = 10)) }
    }

    @Test fun externalAudioChangeIsPreserved() {
        val session = GameAudioSession({ "foreground" }, { _, _ -> fail("unexpected write") })
        session.recover(mapOf("game" to "allow"))
    }

    @Test fun sleepingIndependentDisplayOnlyUsesTargetedWakeOnSupportedVersions() {
        for (state in listOf(null, true)) assertTrue(wakeIndependentDisplay(36, state) { error("awake") })
        assertFalse(wakeIndependentDisplay(35, false) { error("cannot target this display") })
        assertTrue(wakeIndependentDisplay(36, false) { true })
        assertFalse(wakeIndependentDisplay(36, false) { false })
    }

    @Test fun staleOrCancelledWakeCannotRestartService() {
        assertFalse(acceptWake(false, 20, 20, 20))
        assertFalse(acceptWake(true, 0, 0, 30))
        assertFalse(acceptWake(true, 30, 20, 30))
        assertFalse(acceptWake(true, 30, 30, 29))
        assertTrue(acceptWake(true, 30, 30, 31))
    }

    @Test fun exitReasonsDistinguishMemoryCrashAndForceStop() {
        assertTrue(GameExitDiagnostics.explain(3, 0).contains("内存"))
        assertTrue(GameExitDiagnostics.explain(5, 0).contains("崩溃"))
        assertTrue(GameExitDiagnostics.explain(10, 0).contains("强制停止"))
        assertTrue(GameExitDiagnostics.explain(2, 9).contains("可能"))
        assertTrue(GameExitDiagnostics.explain(99, 0).contains("99"))
    }
}
