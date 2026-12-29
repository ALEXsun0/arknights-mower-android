package com.aliothmoon.maameow.mower

import java.io.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaaWorkerSessionTest {
    private var now = 0L
    private val workers = mutableListOf<Fake>()
    private val cancellations = mutableListOf<Int>()
    private class Fake : MaaWorker {
        override var alive = true
        var stall = ""
        var running = false
        var ready = true
        var closeBlocked = false
        val calls = mutableListOf<String>()
        override fun exchange(request: JSONObject): JSONObject {
            val method = request.getString("method")
            calls.add(method)
            if (method == stall) Thread.sleep(10_000L)
            val result: Any = when (method) {
                "maa_prepare" -> 12
                "maa_connect_result" -> ready
                "maa_reset" -> 1
                "maa_running" -> running
                "maa_status" -> JSONObject().put("running", running)
                else -> true
            }
            return JSONObject().put("ok", true).put("result", result)
        }
        override fun close() { check(!closeBlocked); alive = false }
    }
    private val session = MaaWorkerSession({ Fake().also(workers::add) }, { cancellations.add(it) }, { now }) {
        if (it == "maa_start") 150L else 2_000L
    }
    private fun rpc(method: String, last: Boolean = false) = session.call(JSONObject()
        .put("method", method).put("params", JSONObject().put("last_wait", last)), 7, "current")

    @Test fun timeoutInterruptsQueueWithoutReplayingStartOrTouch() {
        rpc("maa_prepare")
        rpc("maa_connect_result")
        rpc("maa_reset")
        workers.single().stall = "maa_start"
        assertThrows(IllegalStateException::class.java) { rpc("maa_start") }
        assertEquals(listOf(7), cancellations)
        val lost = rpc("maa_status") as JSONObject
        assertTrue(lost.getBoolean("worker_lost"))
        assertEquals(1, lost.getInt("worker_failures"))
        assertEquals(1, workers.size)
        rpc("maa_prepare")
        rpc("maa_connect_result")
        for (method in listOf("maa_events", "maa_running", "maa_start", "maa_append")) {
            assertThrows(IllegalStateException::class.java) { rpc(method) }
        }
        assertEquals(listOf("maa_prepare", "maa_connect_result"), workers.last().calls)
        rpc("maa_reset")
        assertEquals(false, rpc("maa_running"))
        session.close()
    }

    @Test fun crashDoesNotReplaceAWorkerUntilThePreviousOneIsGone() {
        rpc("maa_prepare")
        val old = workers.single()
        old.alive = false
        old.closeBlocked = true
        assertThrows(IllegalStateException::class.java) { rpc("maa_prepare") }
        assertEquals(1, workers.size)
        old.closeBlocked = false
        rpc("maa_prepare")
        assertEquals(2, workers.size)
        session.close()
    }

    @Test fun normalLongRunHasNoDeadlineButRepeatedStopCannotExtendDeadline() {
        rpc("maa_prepare")
        rpc("maa_connect_result")
        rpc("maa_reset")
        workers.single().running = true
        now = 999_999
        assertEquals(true, rpc("maa_running"))
        rpc("maa_stop")
        now += 9000
        rpc("maa_stop")
        assertEquals(true, rpc("maa_running"))
        now += 1000
        assertThrows(IllegalStateException::class.java) { rpc("maa_status") }
        assertFalse(workers.single().alive)
    }

    @Test fun onlyFinalConnectWaitRetiresUnresponsiveWorker() {
        rpc("maa_prepare")
        workers.single().ready = false
        assertEquals(false, rpc("maa_connect_result"))
        assertTrue(workers.single().alive)
        assertThrows(IllegalStateException::class.java) { rpc("maa_connect_result", last = true) }
        assertFalse(workers.single().alive)
    }

    @Test fun cancelledConnectionDoesNotBlockAllFutureAttempts() {
        rpc("maa_prepare")
        assertThrows(IllegalStateException::class.java) { rpc("maa_reset") }
        now = MaaConnection.TIMEOUT_MS
        assertTrue((rpc("maa_status") as JSONObject).getBoolean("worker_lost"))
        assertFalse(workers.single().alive)
        rpc("maa_prepare")
        assertEquals(true, rpc("maa_connect_result"))
        assertEquals(2, workers.size)
        session.close()
    }

    @Test fun packetBoundariesSurvivePartialReadsAndRejectMalformedLength() {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        WorkerWire.send(out, JSONObject().put("stage", "绿票"))
        WorkerWire.send(out, JSONObject().put("id", 3))
        out.writeInt(WorkerWire.LIMIT + 1)
        val input = DataInputStream(object : FilterInputStream(ByteArrayInputStream(bytes.toByteArray())) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(1, len))
        })
        assertEquals("绿票", WorkerWire.receive(input).getString("stage"))
        assertEquals(3, WorkerWire.receive(input).getInt("id"))
        assertThrows(IOException::class.java) { WorkerWire.receive(input) }
    }
}
