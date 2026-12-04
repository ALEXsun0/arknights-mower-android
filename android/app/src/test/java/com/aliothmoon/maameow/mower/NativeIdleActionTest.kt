package com.aliothmoon.maameow.mower

import android.app.Application
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class NativeIdleActionTest {
    private lateinit var server: HttpServer
    @Volatile private var generation = "after-import"
    @Volatile private var profilesStatus = 200
    @Volatile private var settings = JSONObject().put("return_home_when_idle", true)
    @Volatile private var writes = 0

    @Before fun startService() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val (status, body) = when {
                exchange.requestHeaders.getFirst("token") != "test" -> 401 to ""
                exchange.requestURI.path == "/config-profiles" ->
                    profilesStatus to JSONObject().put("generation", generation).toString()
                exchange.requestURI.path != "/conf" -> 404 to ""
                exchange.requestMethod == "GET" -> 200 to settings.toString()
                else -> {
                    val submitted = exchange.requestHeaders.getFirst("X-Mower-Config-Generation")
                    writes++
                    if (submitted != (if (profilesStatus == 404) null else generation)) {
                        409 to """{"code":"configuration_changed"}"""
                    } else {
                        settings = exchange.requestBody.bufferedReader().use { JSONObject(it.readText()) }
                        200 to "New config saved!"
                    }
                }
            }
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        MowerService.url = "http://127.0.0.1:${server.address.port}/?token=test"
    }

    @After fun stopService() {
        MowerService.url = null
        server.stop(0)
    }

    @Test fun importedSettingsCanBeChangedAndReadBack() {
        var displayed = NativeRuntimeClient.idleAction()
        assertEquals("home", displayed.value)
        for (action in listOf("exit", "idle", "home")) {
            NativeRuntimeClient.saveIdleAction(action, displayed.generation)
            displayed = NativeRuntimeClient.idleAction()
            assertEquals(action, displayed.value)
            assertEquals(action == "exit", settings.getBoolean("exit_game_when_idle"))
            assertEquals(action == "home", settings.getBoolean("return_home_when_idle"))
            assertFalse(settings.getBoolean("close_simulator_when_idle"))
        }
    }

    @Test fun restoreAfterReadRequiresANewSelection() {
        val displayed = NativeRuntimeClient.idleAction()
        generation = "second-import"
        val failure = assertThrows(IllegalStateException::class.java) {
            NativeRuntimeClient.saveIdleAction("exit", displayed.generation)
        }
        assertTrue(failure.message.orEmpty().contains("当前配置已切换"))
        assertEquals(1, writes)
        val refreshed = NativeRuntimeClient.idleAction()
        assertEquals("home", refreshed.value)
        NativeRuntimeClient.saveIdleAction("exit", refreshed.generation)
        assertEquals("exit", NativeRuntimeClient.idleAction().value)
    }

    @Test fun coreWithoutProfilesAcceptsLegacySave() {
        profilesStatus = 404
        val displayed = NativeRuntimeClient.idleAction()
        assertNull(displayed.generation)
        NativeRuntimeClient.saveIdleAction("idle", displayed.generation)
        assertEquals("idle", NativeRuntimeClient.idleAction().value)
    }

    @Test fun unreadableGenerationDoesNotEnableLegacySave() {
        profilesStatus = 503
        assertThrows(IllegalStateException::class.java) { NativeRuntimeClient.idleAction() }
        profilesStatus = 200
        generation = ""
        assertThrows(IllegalStateException::class.java) { NativeRuntimeClient.idleAction() }
        assertEquals(0, writes)
    }
}
