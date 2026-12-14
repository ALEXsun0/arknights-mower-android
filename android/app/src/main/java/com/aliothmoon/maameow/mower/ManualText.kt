package com.aliothmoon.maameow.mower

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.constant.TextInjectResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 直接输入失败后不能用粘贴重放可能已送达的字符。 */
internal object ManualText {
    suspend fun send(context: Context, text: String, remote: RemoteService, active: () -> Boolean) {
        suspend fun call(request: JSONObject): JSONObject {
            check(active()) { "已退出手动操作" }
            val reply = withContext(Dispatchers.IO) { JSONObject(remote.systemRpc(request.toString())) }
            check(reply.optBoolean("ok")) { reply.optString("error", "输入失败") }
            return reply
        }
        val result = call(JSONObject().put("action", "manual_text").put("text", text)).getJSONObject("result")
        when (result.getInt("code")) {
            TextInjectResult.OK -> return
            TextInjectResult.PASTE_UNSUPPORTED -> error("当前虚拟屏使用独立剪贴板，无法粘贴文字")
            TextInjectResult.UNMAPPABLE -> check(active()) { "已退出手动操作" }
            else -> error("输入未完成，请核对游戏内文字")
        }
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val old = clipboard.primaryClip
        check(old != null || !clipboard.hasPrimaryClip()) { "无法保存原剪贴板内容" }
        val label = "mower-" + java.util.UUID.randomUUID()
        val temporary = ClipData.newPlainText(label, text)
        temporary.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        clipboard.setPrimaryClip(temporary)
        try {
            check(call(JSONObject().put("action", "manual_paste").put("display", result.getInt("display")))
                .getBoolean("result")) { "游戏未接受粘贴" }
            // 给游戏读取剪贴板的时间，离开预览时立即恢复。
            delay(450)
        } finally {
            val current = clipboard.primaryClip
            if (current?.description?.label == label && current.getItemAt(0).text?.toString() == text) {
                if (old != null) clipboard.setPrimaryClip(old)
                else if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
                else clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        }
    }
}
