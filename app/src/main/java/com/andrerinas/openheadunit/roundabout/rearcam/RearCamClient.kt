package com.andrerinas.openheadunit.roundabout.rearcam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.andrerinas.openheadunit.utils.AppLog
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Random
import javax.net.SocketFactory

// live view: tcp control + heartbeat ; udp mjpeg -> bitmaps
// 3 bitmaps rotate (inBitmap) <- no gc churn @ atom ; view draws the newest one
class RearCamClient(
    private val socketFactory: () -> SocketFactory,
    private val onFrame: (Bitmap) -> Unit,
    private val onLive: (Boolean) -> Unit,
) {
    @Volatile private var running = false
    private var tcpThread: Thread? = null
    private var udpThread: Thread? = null
    @Volatile private var tcp: Socket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var udp: DatagramSocket? = null
    @Volatile private var lastFrame = 0L
    @Volatile var rotated = false

    fun start() {
        if (running) return
        running = true
        udpThread = Thread({ udpLoop() }, "rearcam-udp").apply { start() }
        tcpThread = Thread({ tcpLoop() }, "rearcam-tcp").apply { start() }
    }

    fun stop() {
        running = false
        try { tcp?.close() } catch (e: Exception) { }
        try { udp?.close() } catch (e: Exception) { }
        tcpThread?.interrupt()
        tcpThread = null
        udpThread = null
    }

    fun setRotate(on: Boolean) {
        rotated = on
        send(if (on) HnCamProtocol.ROTATE_ON else HnCamProtocol.ROTATE_OFF)
    }

    private fun send(b: ByteArray) {
        val o = out ?: return
        Thread {
            try { synchronized(o) { o.write(b); o.flush() } } catch (e: Exception) { }
        }.start()
    }

    // reconnect loop ; heartbeat 1/s ; no reply 8 s -> new socket (vendor app does same)
    private fun tcpLoop() {
        val random = Random()
        while (running) {
            try {
                val s = socketFactory().createSocket()
                s.connect(InetSocketAddress(HnCamProtocol.CAMERA_IP, HnCamProtocol.TCP_PORT), 3000)
                s.soTimeout = 1000
                tcp = s
                val o = s.getOutputStream()
                out = o
                val key = ByteArray(10).also { random.nextBytes(it) }
                for (b in HnCamProtocol.hello(random = key)) {
                    synchronized(o) { o.write(b); o.flush() }
                    Thread.sleep(50)
                }
                if (rotated) synchronized(o) { o.write(HnCamProtocol.ROTATE_ON); o.flush() }
                AppLog.i("RearCam: control connected")
                var lastReply = System.currentTimeMillis()
                var lastBeat = 0L
                val inp = s.getInputStream()
                val rx = ByteArray(64)
                while (running && System.currentTimeMillis() - lastReply < 8000) {
                    val now = System.currentTimeMillis()
                    if (now - lastBeat >= 1000) {
                        synchronized(o) { o.write(HnCamProtocol.HEARTBEAT); o.flush() }
                        lastBeat = now
                    }
                    val n = try { inp.read(rx) } catch (e: java.net.SocketTimeoutException) { 0 }
                    if (n < 0) break
                    if (n > 0) lastReply = System.currentTimeMillis()
                }
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                AppLog.w("RearCam: control: ${e.message}")
            } finally {
                try { tcp?.close() } catch (e: Exception) { }
                tcp = null
                out = null
            }
            if (running) try { Thread.sleep(1000) } catch (e: InterruptedException) { return }
        }
    }

    private fun udpLoop() {
        val asm = FrameAssembler()
        val pool = arrayOfNulls<Bitmap>(3)
        var slot = 0
        val opts = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val pkt = DatagramPacket(ByteArray(65536), 65536)
        // live = frame < 2 s old ; checked by a light watcher
        val watcher = Thread({
            var was = false
            while (running) {
                val live = System.currentTimeMillis() - lastFrame < 2000
                if (live != was) { was = live; onLive(live) }
                try { Thread.sleep(500) } catch (e: InterruptedException) { break }
            }
        }, "rearcam-live").apply { start() }
        while (running) {
            try {
                val s = DatagramSocket(null).apply {
                    reuseAddress = true
                    receiveBufferSize = 512 * 1024
                    bind(InetSocketAddress(HnCamProtocol.UDP_PORT))
                    soTimeout = 1000
                }
                udp = s
                while (running) {
                    try { s.receive(pkt) } catch (e: java.net.SocketTimeoutException) { continue }
                    val len = asm.add(pkt.data, pkt.length)
                    if (len <= 0) continue
                    // inBitmap needs same size < 4.4 ; size change -> fresh bitmap
                    opts.inBitmap = pool[slot]
                    val bmp = try {
                        BitmapFactory.decodeByteArray(asm.frameBytes, 0, len, opts)
                    } catch (e: IllegalArgumentException) {
                        opts.inBitmap = null
                        BitmapFactory.decodeByteArray(asm.frameBytes, 0, len, opts)
                    } ?: continue
                    pool[slot] = bmp
                    slot = (slot + 1) % pool.size
                    lastFrame = System.currentTimeMillis()
                    onFrame(bmp)
                }
            } catch (e: Exception) {
                if (running) AppLog.w("RearCam: video: ${e.message}")
            } finally {
                try { udp?.close() } catch (e: Exception) { }
                udp = null
            }
            if (running) try { Thread.sleep(500) } catch (e: InterruptedException) { break }
        }
        watcher.interrupt()
        onLive(false)
    }
}
