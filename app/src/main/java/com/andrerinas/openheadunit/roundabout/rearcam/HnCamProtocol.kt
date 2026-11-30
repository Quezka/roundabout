package com.andrerinas.openheadunit.roundabout.rearcam

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// mrt / hn wifi cam protocol <- read from vendor app (com.ihunuo.hmsp.wificamera 1.1.1, `hnmjpeg` lib)
// cam = own ap, ip `192.168.1.1` ; tcp `5252` = control ; udp -> our port `5555` = mjpeg frames
// pure => unit tested
object HnCamProtocol {
    const val CAMERA_IP = "192.168.1.1"
    const val TCP_PORT = 5252
    const val UDP_PORT = 5555
    val SSID_PREFIXES = listOf("MRT-WifiCamera_", "Casoda-WifiCamera_")

    fun isCameraSsid(ssid: String?): Boolean {
        val s = ssid?.removePrefix("\"")?.removeSuffix("\"") ?: return false
        return SSID_PREFIXES.any { s.startsWith(it) && s.length > it.length }
    }

    val HEARTBEAT = bytes(14, 1, 0xAF, 0xE0)
    // cam rotates image 180 | back
    val ROTATE_ON = bytes(11, 0xB4, 0xC0, 0xB0)
    val ROTATE_OFF = bytes(11, 1, 0xC0, 0xB0)

    // same order as vendor app on connect
    fun hello(now: Date = Date(), random: ByteArray): List<ByteArray> = listOf(
        bytes(9, 1, 0xC0, 0x90),
        ("TIME " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now)).toByteArray(),
        bytes(5, 1, 0xC0, 0x50),
        bytes(15, 1, 0xAF, 0xF0),
        bytes(13, 1, 0xD0, 0xD0),
        auth(random),
        bytes(27, 1, 0xC0, 0xB1),
        bytes(37, 0, 0xC0, 0x52),
    )

    // app checks cam: 10 random bytes encrypted ; cam answers plain ones
    fun auth(random: ByteArray): ByteArray {
        require(random.size == 10)
        return bytes(20, 1, 0xC0, 0x41) + encrypt(random)
    }

    // heartbeat reply = 14 1 af e0
    fun isHeartbeatReply(b: ByteArray, len: Int): Boolean =
        len >= 4 && (b[0].toInt() and 255) == 14 && (b[1].toInt() and 255) == 1 &&
            (b[2].toInt() and 255) == 0xAF && (b[3].toInt() and 255) == 0xE0

    private const val KEY1: Byte = -118
    private const val KEY2: Byte = 60

    fun encrypt(src: ByteArray): ByteArray {
        val out = ByteArray(src.size)
        val last = src.size - 1
        out[last] = src[last]
        for (i in last - 1 downTo 0) {
            val n = out[i + 1].toInt()
            out[i] = ((((src[i].toInt() xor n) + n) xor KEY1.toInt()) + KEY2).toByte()
        }
        return out
    }

    fun decrypt(src: ByteArray): ByteArray {
        val out = ByteArray(src.size)
        val last = src.size - 1
        out[last] = src[last]
        for (i in last - 1 downTo 0) {
            val n = src[i + 1].toInt()
            out[i] = ((((src[i] - KEY2) xor KEY1.toInt()) - n) xor n).toByte()
        }
        return out
    }

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
}

// udp video packet: [0]=3 ; [2]=frame id ; [3]=index ; [4]=count ; jpeg part from byte 9
// parts in order -> whole jpeg ; gap -> frame dropped
class FrameAssembler(capacity: Int = 500_000) {
    private val buf = ByteArray(capacity)
    private var length = 0
    private var frame = -1
    private var next = 0
    private var valid = false

    // ret = jpeg length in [frame] when complete, else -1
    fun add(p: ByteArray, len: Int): Int {
        if (len < 10 || p[0].toInt() != 3) return -1
        val id = p[2].toInt() and 255
        val index = p[3].toInt() and 255
        val count = p[4].toInt() and 255
        val part = len - 9
        if (index == 0) {
            frame = id
            length = 0
            next = 0
            valid = true
        }
        if (!valid || id != frame || index != next || length + part > buf.size) {
            valid = false
            return -1
        }
        System.arraycopy(p, 9, buf, length, part)
        length += part
        next = index + 1
        if (next == count) {
            valid = false
            return length
        }
        return -1
    }

    val frameBytes: ByteArray get() = buf
}
