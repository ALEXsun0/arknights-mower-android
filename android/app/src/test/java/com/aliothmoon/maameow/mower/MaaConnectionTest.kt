package com.aliothmoon.maameow.mower

import com.aliothmoon.maameow.maa.AsstApiCallback
import com.aliothmoon.maameow.maa.MaaCoreLibrary
import com.sun.jna.Pointer
import java.lang.reflect.Proxy
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaaConnectionTest {
    private fun event(id: Int, ok: Boolean) =
        """{"what":"Connect","async_call_id":$id,"details":{"ret":$ok}}"""

    @Test fun matchesEarlyCompletionAndRejectsUnrelatedOrFailedCalls() {
        val early = MaaConnection()
        early.submit { early.accept(event(12, true)); early.accept(event(11, false)); 12 }
        assertTrue(early.await(12, 0))
        assertThrows(IllegalStateException::class.java) { early.await(11, 0) }
        val late = MaaConnection()
        late.submit { 13 }
        late.accept(event(12, true))
        late.accept("invalid")
        assertFalse(late.await(13, 0))
        late.accept(event(13, false))
        assertTrue(late.finished())
        assertThrows(IllegalStateException::class.java) { late.await(13, 0) }
    }

    @Test fun rpcOnlyAcceptsMatchingSuccessfulCallbackAndLiveConnection() {
        lateinit var callback: AsstApiCallback
        var connected = true
        val native = Proxy.newProxyInstance(MaaCoreLibrary::class.java.classLoader, arrayOf(MaaCoreLibrary::class.java)) { _, method, args ->
            when (method.name) {
                "AsstCreateEx" -> { callback = args!![0] as AsstApiCallback; Pointer(1) }
                "AsstSetInstanceOption" -> true
                "AsstAsyncConnect" -> {
                    assertEquals(0.toByte(), args!![4])
                    assertEquals(9, JSONObject(args[3] as String).getInt("display_id"))
                    callback.invoke(2, event(15, true), null)
                    15
                }
                "AsstConnected" -> connected
                "AsstStop" -> true
                else -> error("unexpected call ${method.name}")
            }
        } as MaaCoreLibrary
        val host = AndroidMaaCore()
        AndroidMaaCore::class.java.getDeclaredField("api").apply { isAccessible = true }.set(host, native)
        val prepare = JSONObject().put("method", "maa_prepare")
            .put("params", JSONObject().put("bridge_library", "test"))
        val result = JSONObject().put("method", "maa_connect_result")
            .put("params", JSONObject().put("id", 15).put("timeout_ms", 0))
        assertEquals(15, host.call(prepare, 9))
        assertEquals(false, host.call(result, 9))
        assertThrows(IllegalStateException::class.java) { host.call(prepare, 9) }
        callback.invoke(4, event(14, true), null)
        assertEquals(false, host.call(result, 9))
        callback.invoke(4, event(15, true), null)
        assertEquals(true, host.call(result, 9))
        connected = false
        assertThrows(IllegalStateException::class.java) { host.call(result, 9) }
    }

    @Test fun slowConnectionUsesOneBudgetAndStopsOnCancellation() {
        var now = 0L
        awaitMaaConnection({ true }, { now }) { ms, last -> assertFalse(last); now += ms; now >= 3800 }
        assertEquals(4500L, now)
        now = 0
        assertThrows(IllegalStateException::class.java) {
            awaitMaaConnection({ true }, { now }) { ms, last -> now += ms; assertEquals(now == 9500L, last); false }
        }
        assertEquals(9500L, now)
        var active = true
        assertThrows(IllegalStateException::class.java) {
            awaitMaaConnection({ active }, { now }) { _, _ -> active = false; true }
        }
    }
}
