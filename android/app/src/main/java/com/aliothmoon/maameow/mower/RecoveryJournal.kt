package com.aliothmoon.maameow.mower

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONObject

/** 后台进程持锁到退出。旧进程的恢复请求不得改动新进程接管的屏幕和声音。 */
internal class RecoveryJournal(private val dir: File) : AutoCloseable {
    private var lease: FileLock? = null
    private val owner = File(dir, "owner")
    private val saved = File(dir, "audio.json")

    fun claim(pid: Int, previous: Int? = null): Boolean {
        check(dir.isDirectory || dir.mkdirs())
        val channel = RandomAccessFile(File(dir, "lease"), "rw").channel
        try {
            val lock = channel.tryLock() ?: return false
            if (previous != null && (!owner.exists() || owner.readText().toIntOrNull() != previous)) return false
            store(owner, pid.toString())
            lease = lock
            return true
        } finally {
            if (lease == null) channel.close()
        }
    }

    private fun store(file: File, value: String) {
        val temp = File.createTempFile("saved", ".tmp", dir)
        try {
            temp.outputStream().use { it.write(value.toByteArray()); it.fd.sync() }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    fun saveAudio(modes: Map<String, String>) {
        check(lease?.isValid == true)
        store(saved, JSONObject(modes).toString())
    }

    fun audio(): Map<String, String> {
        if (!saved.isFile) return emptyMap()
        val data = JSONObject(saved.readText())
        return data.keys().asSequence().associateWith { data.getString(it) }
            .filterValues { it in setOf("allow", "deny", "foreground") }
    }

    override fun close() { lease?.channel()?.close() }
}

/** 启动器仅在子进程异常退出时调用一次，不发布 Binder，不启动游戏或任务。 */
object RecoveryRunner {
    internal var previousOwner: Int? = null
        private set

    @JvmStatic fun main(args: Array<String>) {
        previousOwner = args.singleOrNull()?.toIntOrNull() ?: return
        kotlin.concurrent.thread(isDaemon = true, name = "recovery-deadline") {
            Thread.sleep(15_000)
            Runtime.getRuntime().halt(1)
        }
        android.os.Looper.prepareMainLooper()
        runCatching { BackgroundGameService() }
            .onFailure { android.util.Log.w("Mower", "后台恢复已跳过或失败", it) }
        Runtime.getRuntime().halt(1)
    }
}
