package com.aliothmoon.maameow.remote.internal

import org.junit.Assert.*
import org.junit.Test

class DisplayKeepAliveTargetsTest {
    private val events = mutableListOf<String>()
    private fun targets(sdk: Int = 33) = DisplayKeepAliveTargets(sdk, { id ->
        events += "lock:$id"
        AutoCloseable { events += "release:$id" }
    }, { throw it })

    @Test fun closingPhysicalScreenSaverKeepsVirtualActivity() {
        val targets = targets()
        targets.virtual(21, independent = true)
        assertEquals(listOf(21), targets.snapshot())
        assertTrue(events.isEmpty())
        targets.physical(0)
        assertEquals(listOf(0, 21), targets.snapshot())
        targets.physical(-1)
        assertEquals(listOf(21), targets.snapshot())
        assertEquals(listOf("lock:21", "release:21"), events)
    }

    @Test fun stoppingVirtualDisplayDoesNotLosePhysicalScreenRecovery() {
        val targets = targets()
        targets.physical(0)
        assertTrue(events.isEmpty())
        targets.virtual(21, independent = true)
        targets.virtual(-1, independent = false)
        assertEquals(listOf(0), targets.snapshot())
        targets.clear()
        assertTrue(targets.snapshot().isEmpty())
        assertEquals(listOf("lock:21", "release:21"), events)
    }

    @Test fun oldApiCannotKeepMainScreenAwakeForVirtualDisplay() {
        for (sdk in 27..30) {
            val targets = targets(sdk)
            targets.virtual(21, independent = false)
            assertTrue(targets.snapshot().isEmpty())
            targets.physical(0)
            assertEquals(listOf(0), targets.snapshot())
        }
        assertTrue(events.isEmpty())
    }

    @Test fun sharedGroupReceivesActivityAndLockOnlyDuringFakeScreen() {
        for (sdk in listOf(31, 32, 33, 34, 36)) {
            events.clear()
            val targets = targets(sdk)
            targets.virtual(21, independent = false)
            assertTrue(targets.snapshot().isEmpty())
            targets.physical(0)
            assertEquals(listOf(0, 21), targets.snapshot())
            targets.physical(-1)
            assertTrue(targets.snapshot().isEmpty())
            assertEquals(listOf("lock:21", "release:21"), events)
        }
    }

    @Test fun displayReplacementTransfersLockAndShutdownReleasesItOnce() {
        val targets = targets()
        targets.physical(0)
        targets.virtual(21, independent = true)
        targets.virtual(21, independent = true)
        targets.physical(0)
        targets.virtual(22, independent = true)
        assertEquals(listOf(0, 22), targets.snapshot())
        assertEquals(listOf("lock:21", "release:21", "lock:22"), events)
        targets.clear()
        targets.clear()
        assertTrue(targets.snapshot().isEmpty())
        assertEquals(listOf("lock:21", "release:21", "lock:22", "release:22"), events)
    }

    @Test fun lockSpansPanelOffAndIdleUntilRestorationSucceeds() {
        val targets = targets(34)
        targets.virtual(21, independent = true)
        var restore = false
        val session = FakeScreenPowerSession({ true }, { error("already awake") },
            { targets.physical(if (it) 0 else -1) },
            { on -> events += "panel:$on"; !on || restore })
        assertTrue(session.setScreenOn(false))
        assertEquals(21, targets.lockedDisplay)
        assertEquals(listOf(0, 21), targets.snapshot())
        assertFalse(session.setScreenOn(true))
        assertEquals(listOf("lock:21", "panel:false", "panel:true"), events)
        restore = true
        assertTrue(session.setScreenOn(true))
        assertEquals(-1, targets.lockedDisplay)
        assertEquals(listOf("lock:21", "panel:false", "panel:true", "panel:true", "release:21"), events)
    }

    @Test fun sharedGroupReleasesAfterTransientFailureWithoutAnotherActivityTick() {
        var closes = 0
        val targets = DisplayKeepAliveTargets(34, {
            AutoCloseable { check(++closes > 1) { "transient failure" } }
        }, { events += it.message!! })
        targets.virtual(21, independent = false)
        targets.physical(0)
        targets.physical(-1)
        assertTrue(targets.snapshot().isEmpty())
        assertEquals(-1, targets.lockedDisplay)
        assertEquals(2, closes)
        assertEquals(listOf("transient failure"), events)
    }

    @Test fun failedReleaseKeepsTheTokenForCleanup() {
        var fail = true
        val targets = DisplayKeepAliveTargets(34, { id ->
            AutoCloseable {
                check(!fail) { "release failed" }
                events += "release:$id"
            }
        }, { events += it.message!! })
        targets.virtual(21, independent = true)
        targets.physical(0)
        targets.physical(-1)
        assertEquals(21, targets.lockedDisplay)
        fail = false
        targets.clear()
        assertEquals(-1, targets.lockedDisplay)
        assertEquals(listOf("release failed", "release failed", "release:21"), events)
    }

    @Test fun deniedLockPreservesActivityAndCanBeAcquiredOnNextSession() {
        var denied = true
        val targets = DisplayKeepAliveTargets(34, { id ->
            if (denied) throw SecurityException("denied")
            events += "lock:$id"
            AutoCloseable { events += "release:$id" }
        }, { events += it.message!! })
        targets.virtual(21, independent = false)
        targets.physical(0)
        assertEquals(listOf(0, 21), targets.snapshot())
        assertEquals(listOf("denied"), events)
        assertEquals(-1, targets.lockedDisplay)
        targets.physical(-1)
        denied = false
        targets.physical(0)
        targets.clear()
        assertEquals(listOf("denied", "lock:21", "release:21"), events)
    }

    @Test fun checkOnlyIndependentDisplaysDuringFakeScreen() {
        for (sdk in listOf(33, 34, 36)) {
            val targets = targets(sdk)
            fun tick() = targets.checkSleep({ error("unexpected check") }, { error("unexpected wake") })
            targets.virtual(21, true)
            tick()
            targets.physical(0)
            if (sdk < 34) tick()
            targets.virtual(21, false)
            tick()
            targets.virtual(-1, false)
            tick()
            targets.clear()
            tick()
        }
    }

    @Test fun sleepChecksReuseEveryThirdTickAndIgnoreUnchangedOrUnknownState() {
        val targets = targets(36)
        targets.physical(0)
        targets.virtual(21, true)
        var checks = 0
        val slept = mutableListOf<Int>()
        fun tick(state: Boolean?) = targets.checkSleep({ checks++; state }, { slept.add(it) })
        tick(false)
        tick(true)
        tick(true)
        assertEquals(1, checks)
        repeat(3) { tick(null) }
        repeat(3) { tick(false) }
        assertEquals(listOf(21), slept)
        repeat(3) { tick(true) }
        tick(false)
        targets.virtual(22, true)
        tick(false)
        targets.physical(-1)
        repeat(4) { tick(false) }
        assertEquals(listOf(21, 21, 22), slept)
    }
}
