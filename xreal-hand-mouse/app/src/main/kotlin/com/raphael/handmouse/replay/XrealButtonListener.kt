package com.raphael.handmouse.replay

import android.util.Log
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * XREAL One Pro 제어 소켓(169.254.2.1:52999)에 연결해
 * 안경 물리 버튼 클릭 패킷을 백그라운드에서 감지하는 리스너.
 */
class XrealButtonListener(
    private val host: String = "169.254.2.1",
    private val port: Int = 52999,
    private val onPacketLogged: (String) -> Unit = {},
    private val onButtonTriggered: () -> Unit
) {
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var lastTriggerMs: Long = 0L

    fun start() {
        if (!running.compareAndSet(false, true)) return
        workerThread = Thread { listenLoop() }.apply {
            name = "XrealButtonListener"
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        workerThread?.interrupt()
        workerThread = null
    }

    private fun listenLoop() {
        val buffer = ByteArray(1024)
        while (running.get()) {
            var socket: Socket? = null
            try {
                socket = Socket()
                socket.connect(InetSocketAddress(host, port), 3000)
                Log.i(TAG, "XREAL 버튼 소켓 연결됨 ($host:$port)")
                onPacketLogged("안경 버튼 리스너 연결됨 ($host:$port)")

                val input: InputStream = socket.getInputStream()
                while (running.get()) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    val packet = buffer.copyOf(read)
                    val hex = packet.joinToString(" ") { "%02X".format(it) }
                    val text = runCatching { String(packet, Charsets.UTF_8).trim() }.getOrDefault("")
                    Log.d(TAG, "RX(${packet.size}): $hex | $text")
                    onPacketLogged("안경 소켓 RX: $text ($hex)")

                    if (isButtonEvent(text)) {
                        val now = System.currentTimeMillis()
                        if (now - lastTriggerMs > 2000L) {
                            lastTriggerMs = now
                            onButtonTriggered()
                        }
                    }
                }
            } catch (e: Exception) {
                try {
                    Thread.sleep(2500)
                } catch (_: InterruptedException) {
                    break
                }
            } finally {
                runCatching { socket?.close() }
            }
        }
    }

    private fun isButtonEvent(text: String): Boolean {
        return text.contains("button", ignoreCase = true) ||
            text.contains("key", ignoreCase = true) ||
            text.contains("click", ignoreCase = true) ||
            text.contains("press", ignoreCase = true)
    }

    companion object {
        private const val TAG = "XrealButtonListener"
    }
}
