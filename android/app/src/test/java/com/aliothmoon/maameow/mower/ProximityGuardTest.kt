package com.aliothmoon.maameow.mower

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProximityGuardTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun restoresEnabledOrAbsentSettingEvenIfWakeFails() {
        for (initial in listOf("1", "null")) {
            RecoveryJournal(files.newFolder()).use { journal ->
                assertTrue(journal.claim(10))
                var value = initial
                val guard = ProximityGuard(journal, { value }, { user, next ->
                    assertEquals(4, user)
                    assertEquals(4 to initial, journal.proximity())
                    value = next
                }, { fail(it) })
                assertThrows(IllegalStateException::class.java) {
                    guard.duringWake(true, 4) {
                        assertEquals("0", value)
                        error("wake failed")
                    }
                }
                assertEquals(initial, value)
                assertNull(journal.proximity())
            }
        }
    }

    @Test fun disabledUnknownAndUnjournaledSettingsStayUntouched() {
        RecoveryJournal(files.newFolder()).use { journal ->
            var writes = 0
            var reads = 0
            var value = "1"
            val guard = ProximityGuard(journal, { reads++; value }, { _, _ -> writes++ }, {})
            assertTrue(guard.duringWake(true, 0) { true })
            assertTrue(journal.claim(1))
            assertTrue(guard.duringWake(false, 0) { true })
            assertEquals(0, reads)
            for (setting in listOf("0", "unexpected")) {
                value = setting
                assertTrue(guard.duringWake(true, 0) { true })
            }
            assertEquals(0, writes)
        }
    }

    @Test fun failedRestoreSurvivesRestartAndOnlyNewOwnerRetries() {
        val folder = files.newFolder()
        var value = "1"
        RecoveryJournal(folder).use { journal ->
            assertTrue(journal.claim(80))
            val guard = ProximityGuard(journal, { value }, { _, next -> if (next == "0") value = next }, {})
            guard.duringWake(true, 2) { assertEquals("0", value) }
            assertEquals(2 to "1", journal.proximity())
        }
        RecoveryJournal(folder).use { journal ->
            assertTrue(journal.claim(81, previous = 80))
            val guard = ProximityGuard(journal, { value }, { _, next -> value = next }, { fail(it) })
            assertTrue(guard.recover())
            assertEquals("1", value)
            assertNull(journal.proximity())
            journal.saveProximity(2 to "null")
            assertTrue(guard.recover())
            assertEquals("1", value)
        }
    }
}
