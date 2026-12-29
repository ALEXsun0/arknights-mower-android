package com.aliothmoon.maameow.mower

import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import com.aliothmoon.maameow.third.FakeContext

/** AppOps failed. Own only the selected game UID, and only for this boot. */
internal class PlayerMute(
    private val journal: RecoveryJournal,
    private val uid: (String) -> Int,
    private val boot: () -> Int,
    private val detach: (Int) -> Unit = {},
    private val volume: (Int, Boolean) -> Unit,
) {
    private val engaged = mutableSetOf<String>()
    private val saved = mutableMapOf<String, Pair<Int, Int>>()
    fun pending(pkg: String) = pkg in saved
    fun active(pkg: String) = pkg in engaged

    fun mute(pkg: String) {
        val id = uid(pkg)
        val epoch = boot()
        require(id in 10000..99999 && epoch >= 0)
        if (pending(pkg)) restore(pkg)
        val record = id to epoch
        journal.savePlayers(saved + (pkg to record))
        saved[pkg] = record
        try {
            volume(id, true)
            engaged.add(pkg)
        } catch (error: Exception) {
            runCatching { restore(pkg) }
            throw error
        }
    }

    fun restore(pkg: String) {
        val (id, epoch) = saved[pkg] ?: return
        engaged.remove(pkg)
        if (boot() == epoch && uid(pkg) == id) volume(id, false) else detach(id)
        journal.savePlayers(saved - pkg)
        saved.remove(pkg)
    }

    fun recover(allowed: (String) -> Boolean) {
        saved.putAll(journal.players().filterKeys(allowed))
        restoreAll()
    }

    fun restoreAll() {
        var failed: Exception? = null
        for (pkg in saved.keys.toList()) {
            try { restore(pkg) } catch (e: Exception) { failed = e }
        }
        failed?.let { throw it }
    }
}

/** Use the shell's playback view. Never modify the shared music stream. */
@Suppress("PrivateApi", "SoonBlockedPrivateApi")
internal class PlayerVolume {
    private val manager by lazy { FakeContext.get().getSystemService(AudioManager::class.java) }
    private val config = AudioPlaybackConfiguration::class.java
    private val player by lazy { config.getDeclaredMethod("getIPlayer").apply { isAccessible = true } }
    private val client by lazy {
        runCatching { config.getDeclaredMethod("getClientUid").apply { isAccessible = true } }.getOrNull()
    }
    private val uidField by lazy { config.getDeclaredField("mClientUid").apply { isAccessible = true } }
    private val muted = mutableSetOf<Int>()
    private val callback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            synchronized(this@PlayerVolume) {
                if (muted.isNotEmpty()) runCatching { applyTo(configs, muted, 0f) }
                    .onFailure { android.util.Log.w("Mower", "未能静音新建的游戏播放器", it) }
            }
        }
    }

    private fun applyTo(configs: List<AudioPlaybackConfiguration>, targets: Set<Int>, level: Float) {
        var failed = false
        for (item in configs) {
            val id = client?.invoke(item) as? Int ?: uidField.getInt(item)
            if (id !in targets) continue
            runCatching {
                val instance = checkNotNull(player.invoke(item))
                instance.javaClass.getMethod("setVolume", Float::class.javaPrimitiveType).invoke(instance, level)
            }.onFailure { failed = true }
        }
        check(!failed) { "系统拒绝调整游戏播放器音量" }
    }

    @Synchronized fun detach(id: Int) {
        if (muted.remove(id) && muted.isEmpty()) {
            runCatching { manager.unregisterAudioPlaybackCallback(callback) }
        }
    }

    @Synchronized fun set(id: Int, mute: Boolean) {
        checkNotNull(player)
        if (client == null) checkNotNull(uidField)
        if (mute) {
            if (muted.isEmpty()) manager.registerAudioPlaybackCallback(callback, Handler(Looper.getMainLooper()))
            muted.add(id)
        } else detach(id)
        applyTo(manager.activePlaybackConfigurations, setOf(id), if (mute) 0f else 1f)
    }
}
