package com.aliothmoon.maameow.third.wrappers

import android.app.Application
import android.os.IBinder
import android.os.IInterface
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33, 34], application = Application::class)
class DisplayWakeLockTest {
    private val calls = mutableListOf<Pair<String, List<Any?>>>()
    private fun power(deny: Boolean = false): PowerManager {
        val api = Class.forName("android.os.IPowerManager")
        val service = Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { _, method, args ->
            calls += method.name to args.toList()
            if (deny && method.name == "acquireWakeLock") throw SecurityException("denied")
            null
        }
        return PowerManager::class.java.getDeclaredConstructor(IInterface::class.java)
            .apply { isAccessible = true }.newInstance(service)
    }

    @Suppress("DEPRECATION")
    @Test fun lockTargetsOnlyGameDisplayAndReleasesTheSameToken() {
        val lock = power().acquireDisplayWakeLock(21)
        val (method, args) = calls.single()
        assertEquals("acquireWakeLock", method)
        assertTrue(args[0] is IBinder)
        assertEquals(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK, args[1])
        assertEquals("com.android.shell", args[3])
        assertEquals(21, args[6])
        assertNull(args[7])
        lock.close()
        assertEquals("releaseWakeLock", calls.last().first)
        assertSame(args[0], calls.last().second[0])
        assertEquals(0, calls.last().second[1])
    }

    @Test fun invalidAndPhysicalDisplaysNeverReachPowerService() {
        val power = power()
        for (id in listOf(-1, 0)) {
            assertThrows(IllegalArgumentException::class.java) { power.acquireDisplayWakeLock(id) }
        }
        assertTrue(calls.isEmpty())
    }

    @Test fun failedBinderReplyRequestsReleaseBeforeReportingFailure() {
        val power = power(deny = true)
        assertTrue(runCatching { power.acquireDisplayWakeLock(21) }.isFailure)
        assertEquals(listOf("acquireWakeLock", "releaseWakeLock"), calls.map { it.first })
        assertSame(calls.first().second[0], calls.last().second[0])
    }
}
