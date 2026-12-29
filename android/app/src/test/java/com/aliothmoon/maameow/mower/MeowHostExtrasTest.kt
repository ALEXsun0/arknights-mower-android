package com.aliothmoon.maameow.mower

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeowHostExtrasTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun onlyClearAfterConfirmedExitAndTwoStableEmptySamples() {
        val guard = StaleFrameGuard()
        val cleared = mutableListOf<Long>()
        fun tick(frame: Long, seen: Boolean = false, gone: Boolean = true, empty: Boolean = true, display: Int = 4) {
            guard.observe(display, "game", frame, seen, gone, { empty }, { cleared.add(it) })
        }
        repeat(3) { tick(1) }
        tick(1, seen = true, gone = false)
        repeat(3) { tick(1, gone = false) }
        tick(1)
        tick(2)
        tick(2, empty = false)
        tick(2)
        assertTrue(cleared.isEmpty())
        repeat(4) { tick(2) }
        assertEquals(listOf(2L), cleared)
        tick(3, seen = true)
        tick(3)
        repeat(3) { tick(3, display = 6) }
        assertEquals(1, cleared.size)
    }

    @Test fun unknownOrOtherAppIsNotEmpty() {
        assertFalse(StaleFrameGuard.emptyDisplay("Permission denied", 4))
        assertFalse(StaleFrameGuard.emptyDisplay("Display #4\n  * Task{test}", 4))
        assertFalse(StaleFrameGuard.emptyDisplay("Display #4\n  * Hist #1: ActivityRecord{app}", 4))
        assertTrue(StaleFrameGuard.emptyDisplay("Display #0\n  * Task{app}\nDisplay #4\nDisplay #5\n  * Task{app}", 4))
    }

    @Test fun appOpsFailureUsesJournaledPlayersAndNeverRewritesExternalMode() {
        RecoveryJournal(files.newFolder()).use { log ->
            assertTrue(log.claim(1))
            val calls = mutableListOf<Boolean>()
            val players = PlayerMute(log, { 10123 }, { 9 }) { uid, mute ->
                assertEquals(10123, uid)
                assertTrue("game" in log.players())
                calls.add(mute)
            }
            var mode = "allow"
            val session = GameAudioSession({ mode }, { _, _ -> error("appops refused") }, log::saveAudio, players)
            repeat(2) { assertEquals("ignore", session.set("game", "ignore")) }
            mode = "deny"
            session.restoreAll()
            assertEquals(listOf(true, false), calls)
            assertTrue(log.players().isEmpty())
            assertTrue(log.audio().isEmpty())
        }
    }

    @Test fun failedPlayerRestoreCanRetryAfterProcessExit() {
        val dir = files.newFolder()
        RecoveryJournal(dir).use { log ->
            assertTrue(log.claim(1))
            val players = PlayerMute(log, { 10123 }, { 9 }) { _, mute -> check(mute) }
            players.mute("game")
            assertThrows(IllegalStateException::class.java) { players.restoreAll() }
        }
        RecoveryJournal(dir).use { log ->
            assertTrue(log.claim(2))
            var restored = false
            PlayerMute(log, { 10123 }, { 9 }) { _, mute -> restored = !mute }.recover { true }
            assertTrue(restored)
            assertTrue(log.players().isEmpty())
        }
    }

    @Test fun failedMuteAndRestoreDoNotClaimSuccessOnRetry() {
        RecoveryJournal(files.newFolder()).use { log ->
            assertTrue(log.claim(1))
            val players = PlayerMute(log, { 10123 }, { 9 }) { _, _ -> error("unsupported") }
            val session = GameAudioSession({ "allow" }, { _, _ -> error("appops refused") }, log::saveAudio, players)
            repeat(2) {
                assertThrows(IllegalStateException::class.java) { session.set("game", "ignore") }
                assertFalse(players.active("game"))
                assertTrue(players.pending("game"))
            }
        }
    }

    @Test fun neverRestoreAcrossBootOrReinstall() {
        RecoveryJournal(files.newFolder()).use { log ->
            assertTrue(log.claim(1))
            for ((boot, uid) in listOf(10 to 10123, 9 to 10999)) {
                log.savePlayers(mapOf("game" to (10123 to 9)))
                PlayerMute(log, { uid }, { boot }) { _, _ -> fail() }.recover { true }
                assertTrue(log.players().isEmpty())
            }
        }
    }

    @Test fun reportUsesOnlyExpectedProcessAndDebuggerAndDropsRawPaths() {
        val lines = listOf(
            "F/DEBUG   (  700): pid: 45, tid: 46, name: x  >>> mower:maa <<<",
            "F/DEBUG   (  700): signal 11 (SIGSEGV), code 1, fault addr 123456",
            "F/DEBUG   (  700): Abort message: sensitive",
            "F/DEBUG   (  701): #00 pc 1234 /private/other.so",
            "F/DEBUG   (  700):     #00 pc 0000ab12  /data/private/libMaaCore.so (sensitive)",
            "F/DEBUG   (  700): pid: 49, tid: 49, name: x  >>> other <<<",
            "F/DEBUG   (  700): #01 pc abcd /private/other.so")
        assertEquals("Native crash mower:maa pid=45 SIGSEGV\n#00 pc 0000ab12 libMaaCore.so",
            NativeCrashReport.parse(lines.asSequence(), 45, "mower:maa"))
        assertNull(NativeCrashReport.parse(lines.asSequence(), 45, "mower:background"))
        assertNull(NativeCrashReport.parse(lines.asSequence(), 49, "mower:maa"))
    }
}
