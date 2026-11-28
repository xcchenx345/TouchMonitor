package com.touchmonitor.net

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 与 PC 服务端通信。单连接，读写各一条线程，帧解码单独一条线程。
 */
class NetClient(private val listener: Listener) {

    interface Listener {
        /** 收到服务端 welcome（含显示器列表）后回调，此时才算真正连上。 */
        fun onConnected(welcome: JSONObject)
        fun onFrame(bitmap: Bitmap)
        fun onMessage(msg: JSONObject)
        /** "connecting" / "connected" / "disconnected" */
        fun onState(state: String)
        fun onError(message: String)
    }

    companion object {
        private const val TAG = "NetClient"
        private const val MAX_PAYLOAD = 12 * 1024 * 1024
    }

    private val running = AtomicBoolean(false)
    @Volatile private var socket: Socket? = null
    @Volatile private var output: DataOutputStream? = null
    private val writeQueue = ArrayBlockingQueue<ByteArray>(128)
    private val decoder = FrameDecoder()

    @Synchronized
    fun connect(host: String, port: Int, hello: JSONObject) {
        disconnectInternal()
        running.set(true)
        listener.onState("connecting")

        Thread({
            try {
                val s = Socket()
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(host, port), 4000)
                s.soTimeout = 20000
                if (!running.get()) {
                    s.close()
                    return@Thread
                }
                socket = s
                val out = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 1 shl 16))
                output = out
                startWriter(out)
                decoder.start()
                sendJson(hello)
                readLoop(DataInputStream(BufferedInputStream(s.getInputStream(), 1 shl 20)))
            } catch (e: Exception) {
                Log.w(TAG, "connect failed: ${e.message}")
                if (running.get()) {
                    listener.onError("连接失败：${e.message ?: e.javaClass.simpleName}")
                    closeSocket()
                    if (running.getAndSet(false)) listener.onState("disconnected")
                }
            }
        }, "net-connect").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun disconnect() {
        disconnectInternal()
        listener.onState("disconnected")
    }

    private fun disconnectInternal() {
        running.set(false)
        closeSocket()
        writeQueue.clear()
    }

    private fun closeSocket() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        output = null
    }

    fun isConnected(): Boolean = running.get() && socket?.isConnected == true && socket?.isClosed == false

    fun sendJson(obj: JSONObject) {
        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        val packet = ByteArray(5 + bytes.size)
        packet[0] = Protocol.TYPE_MSG
        writeInt(packet, 1, bytes.size)
        System.arraycopy(bytes, 0, packet, 5, bytes.size)
        enqueue(packet)
    }

    private fun enqueue(packet: ByteArray) {
        if (!running.get()) return
        while (!writeQueue.offer(packet)) {
            writeQueue.poll() // 背压：丢最旧的
        }
    }

    private fun startWriter(out: DataOutputStream) {
        Thread({
            try {
                while (running.get()) {
                    val p = writeQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    synchronized(out) {
                        out.write(p)
                        out.flush()
                    }
                }
            } catch (_: Exception) {
                // 读线程会负责上报断开
            }
        }, "net-write").apply {
            isDaemon = true
            start()
        }
    }

    private fun readLoop(input: DataInputStream) {
        val header = ByteArray(5)
        try {
            while (running.get()) {
                input.readFully(header)
                val type = header[0]
                val len = readInt(header, 1)
                if (len < 0 || len > MAX_PAYLOAD) throw IOException("非法帧长度 $len")
                val payload = ByteArray(len)
                input.readFully(payload)
                when (type) {
                    Protocol.TYPE_FRAME -> decoder.submit(payload)
                    Protocol.TYPE_MSG -> {
                        val msg = try {
                            JSONObject(String(payload, Charsets.UTF_8))
                        } catch (e: Exception) {
                            Log.w(TAG, "bad json: ${e.message}")
                            continue
                        }
                        handleMessage(msg)
                    }
                    else -> Log.w(TAG, "unknown frame type $type")
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.w(TAG, "read loop ended: ${e.message}")
                listener.onError("连接中断：${e.message ?: e.javaClass.simpleName}")
            }
        } finally {
            closeSocket()
            if (running.getAndSet(false)) listener.onState("disconnected")
        }
    }

    private fun handleMessage(msg: JSONObject) {
        when (msg.optString("t")) {
            "welcome" -> listener.onConnected(msg)
            else -> listener.onMessage(msg)
        }
    }

    /** 帧解码线程：只保留最新一帧，过期帧直接丢弃。 */
    private inner class FrameDecoder {
        private val queue = ArrayBlockingQueue<ByteArray>(1)
        @Volatile private var thread: Thread? = null

        fun start() {
            if (thread != null) return
            Thread({
                // 这个循环绝对不能因为一帧的异常而退出：
                // 解码线程一死，画面就冻在最后一帧，而输入走的是读线程，
                // 表现为「画面不动但鼠标还能点」，从客户端几乎察觉不到。
                while (running.get()) {
                    val data = try {
                        queue.poll(200, TimeUnit.MILLISECONDS)
                    } catch (e: InterruptedException) {
                        continue
                    } ?: continue
                    val bmp = try {
                        BitmapFactory.decodeByteArray(data, 0, data.size)
                    } catch (e: Throwable) {
                        Log.w(TAG, "decode failed: ${e.message}")
                        null
                    } ?: continue
                    try {
                        listener.onFrame(bmp)
                    } catch (e: Throwable) {
                        Log.w(TAG, "onFrame failed: ${e.message}")
                    } finally {
                        // StreamView.present 已同步拷贝像素，这里可以安全释放
                        try {
                            bmp.recycle()
                        } catch (_: Throwable) {
                        }
                    }
                }
                Log.w(TAG, "decode thread exited")
            }, "net-decode").apply {
                isDaemon = true
                start()
                thread = this
            }
        }

        fun submit(data: ByteArray) {
            queue.clear()
            queue.offer(data)
        }
    }

    private fun writeInt(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v ushr 24).toByte()
        buf[off + 1] = (v ushr 16).toByte()
        buf[off + 2] = (v ushr 8).toByte()
        buf[off + 3] = v.toByte()
    }

    private fun readInt(buf: ByteArray, off: Int): Int {
        return ((buf[off].toInt() and 0xff) shl 24) or
            ((buf[off + 1].toInt() and 0xff) shl 16) or
            ((buf[off + 2].toInt() and 0xff) shl 8) or
            (buf[off + 3].toInt() and 0xff)
    }
}
