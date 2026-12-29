package com.aliothmoon.maameow.mower

import android.app.Application
import android.app.job.JobScheduler
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.constant.TextInjectResult
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MeowAndroidTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun guardFollowsExistingDeadlineAndIsRemovedOnDisableOrStop() {
        val jobs = context.getSystemService(JobScheduler::class.java)
        val prefs = context.getSharedPreferences("runtime-wake", 0)
        prefs.edit().putBoolean("requested", true).apply()
        val settings = AndroidSystemSettings(context)
        fun enable(value: Boolean) {
            settings.save(settings.snapshot().apply { getJSONObject("settings").put("wake_guard", value) })
        }
        MowerWakeReceiver.schedule(context, 60)
        val due = prefs.getLong("due", 0)
        assertTrue(due > SystemClock.elapsedRealtime())
        assertNull(jobs.getPendingJob(MowerWakeReceiver.GUARD_ID))
        enable(true)
        assertEquals(due, jobs.getPendingJob(MowerWakeReceiver.GUARD_ID)!!.extras.getLong("due"))
        enable(false)
        assertNull(jobs.getPendingJob(MowerWakeReceiver.GUARD_ID))
        enable(true)
        MowerWakeReceiver.schedule(context, 120)
        assertTrue(jobs.getPendingJob(MowerWakeReceiver.GUARD_ID)!!.extras.getLong("due") > due)
        MowerWakeReceiver.cancel(context)
        assertNull(jobs.getPendingJob(MowerWakeReceiver.GUARD_ID))
        assertFalse(prefs.contains("due"))
    }

    @Test fun bootDropsOnlyDeadlinesFromThePreviousBoot() {
        val prefs = context.getSharedPreferences("runtime-wake", 0)
        prefs.edit().putBoolean("requested", true).apply()
        context.getSharedPreferences("android-system", 0).edit()
            .putBoolean("wake_guard", true).putBoolean("restart_on_boot", false).apply()
        val jobs = context.getSystemService(JobScheduler::class.java)
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 2)
        MowerWakeReceiver.schedule(context, 120)
        val receiver = MowerWakeReceiver()
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertTrue(prefs.contains("due"))
        assertNotNull(jobs.getPendingJob(MowerWakeReceiver.GUARD_ID))
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 3)
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(prefs.contains("due"))
        assertNull(jobs.getPendingJob(MowerWakeReceiver.GUARD_ID))
    }

    @Test fun vendorSettingsHaveAppDetailsFallback() {
        for (brand in listOf("Xiaomi", "vivo", "OPPO", "HONOR")) {
            assertTrue(VendorSettings.candidates(brand).isNotEmpty())
        }
        assertTrue(VendorSettings.candidates("other").isEmpty())
    }

    private val clipboard get() = context.getSystemService(ClipboardManager::class.java)
    private val calls = mutableListOf<String>()
    private fun remote(code: Int, duringPaste: () -> Unit = {}) =
        Proxy.newProxyInstance(RemoteService::class.java.classLoader, arrayOf(RemoteService::class.java)) { _, method, args ->
            check(method.name == "systemRpc")
            val request = JSONObject(args!![0] as String)
            val action = request.getString("action")
            calls.add(action)
            val result: Any = if (action == "manual_text") JSONObject().put("display", 7).put("code", code)
            else {
                assertEquals(7, request.getInt("display"))
                assertEquals("文字", clipboard.primaryClip!!.getItemAt(0).text.toString())
                duringPaste()
                true
            }
            JSONObject().put("ok", true).put("result", result).toString()
        } as RemoteService

    @Test fun failedOrIsolatedTextNeverTriggersPaste() {
        clipboard.setPrimaryClip(ClipData.newPlainText("old", "原文"))
        for (code in listOf(TextInjectResult.FAILED, TextInjectResult.PASTE_UNSUPPORTED)) {
            assertThrows(IllegalStateException::class.java) {
                runBlocking { ManualText.send(context, "文字", remote(code)) { true } }
            }
        }
        assertEquals(listOf("manual_text", "manual_text"), calls)
        assertEquals("原文", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test fun pasteRestoresClipboardUnlessUserCopiedNewText() = runBlocking {
        clipboard.setPrimaryClip(ClipData.newPlainText("old", "原文"))
        ManualText.send(context, "文字", remote(TextInjectResult.UNMAPPABLE)) { true }
        assertEquals("原文", clipboard.primaryClip!!.getItemAt(0).text.toString())
        val service = remote(TextInjectResult.UNMAPPABLE) {
            clipboard.setPrimaryClip(ClipData.newPlainText("user", "新内容"))
        }
        ManualText.send(context, "文字", service) { true }
        assertEquals("新内容", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }
}
