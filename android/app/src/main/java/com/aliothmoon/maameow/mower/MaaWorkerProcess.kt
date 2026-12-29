package com.aliothmoon.maameow.mower

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Binder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import com.aliothmoon.maameow.bridge.NativeBridgeLib
import com.aliothmoon.maameow.root.RootUserService
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.IOException
import java.util.UUID
import kotlin.concurrent.thread
import org.json.JSONObject

/** The parent keeps the display. Only the child loads libMaaCore and its dependencies. */
internal interface MaaWorker : Closeable {
    val alive: Boolean
    fun exchange(request: JSONObject): JSONObject
}

internal object WorkerWire {
    const val LIMIT = 4 * 1024 * 1024

    fun send(output: DataOutputStream, json: JSONObject) {
        val bytes = json.toString().toByteArray()
        require(bytes.size in 1..LIMIT)
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }

    fun receive(input: DataInputStream): JSONObject {
        val size = input.readInt()
        if (size !in 1..LIMIT) throw IOException("MAA 进程消息长度异常")
        return JSONObject(String(ByteArray(size).also(input::readFully), Charsets.UTF_8))
    }
}

internal class MaaWorkerProcess private constructor(
    private val child: java.lang.Process,
    private val control: LocalSocket,
    private val frames: LocalSocket,
    private val pump: Thread,
    private val pid: Int,
    private val name: String,
) : MaaWorker {
    private val reader = DataInputStream(control.inputStream)
    private val writer = DataOutputStream(control.outputStream)
    override val alive get() = child.isAlive && pump.isAlive

    override fun exchange(request: JSONObject): JSONObject {
        WorkerWire.send(writer, request)
        return WorkerWire.receive(reader)
    }

    override fun close() {
        val unexpected = !alive
        terminate(child, control, frames)
        if (unexpected) NativeCrashReport.collect(pid, name)
        pump.join(1000)
        check(!pump.isAlive && !child.isAlive) { "MAA 旧进程尚未退出，已暂停重载" }
    }

    companion object {
        private fun terminate(child: java.lang.Process, vararg sockets: LocalSocket?) {
            sockets.filterNotNull().forEach {
                runCatching { it.shutdownInput() }
                runCatching { it.shutdownOutput() }
                runCatching { it.close() }
            }
            runCatching { child.outputStream.close() }
            if (child.isAlive) child.destroyForcibly()
            child.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        }

        private fun connect(child: java.lang.Process, address: String, nonce: String): LocalSocket {
            val deadline = SystemClock.elapsedRealtime() + 8000
            while (child.isAlive && SystemClock.elapsedRealtime() < deadline) {
                val socket = LocalSocket()
                try {
                    socket.connect(LocalSocketAddress(address))
                } catch (_: IOException) {
                    socket.close()
                    Thread.sleep(50)
                    continue
                }
                try {
                    socket.soTimeout = 3000
                    check(socket.peerCredentials.uid == Process.myUid())
                    check(DataInputStream(socket.inputStream).readUTF() == nonce)
                    socket.soTimeout = 0
                    return socket
                } catch (error: Throwable) {
                    socket.close()
                    throw error
                }
            }
            error("MAA 独立进程启动失败，请关闭独立进程选项并重启服务")
        }

        fun launch(context: Context, hash: String, display: Int): MaaWorkerProcess {
            check(display > 0 && Process.myUid() == 2000)
            val name = "${context.packageName}:maa"
            val child = ProcessBuilder("/system/bin/app_process", "/system/bin", "--nice-name=$name",
                MaaWorkerEntry::class.java.name, "--package=${context.packageName}",
                "--uid=${context.applicationInfo.uid}", "--debug-name=$name",
                "--class=${MaaWorkerEndpoint::class.java.name}", "--token=worker")
                .apply { environment()["CLASSPATH"] = context.applicationInfo.sourceDir }
                .redirectOutput(File("/dev/null")).redirectErrorStream(true).start()
            var control: LocalSocket? = null
            var frames: LocalSocket? = null
            try {
                val address = "mower-" + UUID.randomUUID()
                val nonce = UUID.randomUUID().toString()
                DataOutputStream(child.outputStream).apply {
                    writeUTF(address)
                    writeUTF(nonce)
                    writeInt(display)
                    writeUTF(hash)
                    flush()
                }
                control = connect(child, address, nonce)
                frames = connect(child, address, nonce)
                check(control.peerCredentials.pid == frames.peerCredentials.pid)
                val pump = thread(name = "maa-frame-host", isDaemon = true) {
                    try {
                        ParcelFileDescriptor.dup(frames.fileDescriptor).use {
                            NativeBridgeLib.serveMaaWorker(it.fd, display)
                        }
                    } finally {
                        runCatching { frames.shutdownOutput() }
                        runCatching { control.shutdownInput() }
                    }
                }
                return MaaWorkerProcess(child, control, frames, pump, control.peerCredentials.pid, name)
            } catch (failure: Throwable) {
                terminate(child, control, frames)
                throw failure
            }
        }
    }
}

/** Use the package class loader, including its native library search path, as the host does. */
object MaaWorkerEntry {
    @JvmStatic fun main(args: Array<String>) {
        Looper.prepareMainLooper()
        val endpoint = RootUserService.create(args)?.service() as? Runnable ?: return
        thread(name = "maa-rpc") {
            try { endpoint.run() } finally { Runtime.getRuntime().halt(1) }
        }
        Looper.loop()
    }
}

class MaaWorkerEndpoint(private val context: Context) : Binder(), Runnable {
    override fun run() {
        val lifeline = DataInputStream(FileInputStream(FileDescriptor.`in`))
        val address = lifeline.readUTF()
        val nonce = lifeline.readUTF()
        val display = lifeline.readInt()
        val hash = lifeline.readUTF()
        val parent = android.system.Os.getppid()
        check(parent > 1 && display > 0)
        thread(name = "maa-parent", isDaemon = true) {
            try { lifeline.read() } finally { Runtime.getRuntime().halt(0) }
        }
        val core = AndroidMaaCore()
        core.useInstalled(hash)
        val server = LocalServerSocket(address)
        fun accept(): LocalSocket = server.accept().also {
            check(it.peerCredentials.pid == parent && it.peerCredentials.uid == Process.myUid())
            DataOutputStream(it.outputStream).writeUTF(nonce)
        }
        val control = accept()
        val frames = accept()
        server.close()
        ParcelFileDescriptor.dup(frames.fileDescriptor).use {
            check(NativeBridgeLib.LOADED && NativeBridgeLib.attachMaaWorker(it.fd))
        }
        val input = DataInputStream(control.inputStream)
        val output = DataOutputStream(control.outputStream)
        while (true) {
            val request = WorkerWire.receive(input)
            val reply = try {
                if (request.getString("method") == "maa_prepare") {
                    request.getJSONObject("params").put("bridge_library",
                        File(context.applicationInfo.nativeLibraryDir, "libbridge.so").path)
                }
                JSONObject().put("ok", true).put("result", core.call(request, display))
            } catch (error: Exception) {
                JSONObject().put("ok", false).put("error", error.message)
            }
            WorkerWire.send(output, reply)
        }
    }
}
