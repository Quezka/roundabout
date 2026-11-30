package com.andrerinas.openheadunit.roundabout.rearcam

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.roundabout.system.RbUi
import com.andrerinas.openheadunit.utils.Settings

// rear view, opened from the rail (or a 2-finger gesture in android auto)
// full screen video + guide lines ; joins the camera wifi by itself
class RearCamActivity : Activity() {
    private lateinit var ui: RbUi
    private lateinit var wifi: RearCamWifi
    private lateinit var video: VideoView
    private lateinit var status: TextView
    private var client: RearCamClient? = null
    private val prefs by lazy { getSharedPreferences(Settings.PREFS_NAME, MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ui = RbUi(this)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        video = VideoView(this).apply {
            mirror = prefs.getBoolean(MIRROR_KEY, false)
            guides = prefs.getBoolean(GUIDES_KEY, true)
        }
        root.addView(video, FrameLayout.LayoutParams(-1, -1))
        status = ui.text("", 24f, strong = true).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setShadowLayer(8f, 0f, 0f, Color.BLACK)
        }
        root.addView(status, FrameLayout.LayoutParams(-1, -1))

        // controls: right column ; big targets for driving
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        col.addView(button(R.drawable.ic_close_white, R.string.rb_rearcam_close) { finish() })
        col.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        col.addView(toggle(R.string.rb_rearcam_guides) {
            video.guides = !video.guides
            prefs.edit().putBoolean(GUIDES_KEY, video.guides).apply()
        })
        col.addView(toggle(R.string.rb_rearcam_mirror) {
            video.mirror = !video.mirror
            prefs.edit().putBoolean(MIRROR_KEY, video.mirror).apply()
        })
        col.addView(toggle(R.string.rb_rearcam_flip) {
            val on = !prefs.getBoolean(ROTATE_KEY, false)
            prefs.edit().putBoolean(ROTATE_KEY, on).apply()
            client?.setRotate(on)
        })
        root.addView(col, FrameLayout.LayoutParams(ui.dp(120f), -1, Gravity.END).apply { setMargins(0, ui.dp(16f), ui.dp(16f), ui.dp(16f)) })
        setContentView(root)

        wifi = RearCamWifi(this) { s -> runOnUiThread { onWifi(s) } }
    }

    override fun onStart() {
        super.onStart()
        wifi.start()
    }

    override fun onStop() {
        stopClient()
        wifi.stop()
        super.onStop()
    }

    private fun onWifi(s: RearCamWifi.State) {
        when (s) {
            RearCamWifi.State.CONNECTED -> { setStatus(R.string.rb_rearcam_waiting); startClient() }
            RearCamWifi.State.SEARCHING -> { stopClient(); setStatus(R.string.rb_rearcam_searching) }
            RearCamWifi.State.CONNECTING -> setStatus(R.string.rb_rearcam_connecting)
            RearCamWifi.State.NO_WIFI -> setStatus(R.string.rb_rearcam_no_wifi)
            RearCamWifi.State.NEED_PASSWORD -> {
                setStatus(R.string.rb_rearcam_connecting)
                ui.password(getString(R.string.rb_rearcam_password, wifi.pendingSsid ?: "")) { wifi.usePassword(it) }
            }
        }
    }

    private fun setStatus(id: Int) {
        status.text = getString(id)
        status.visibility = View.VISIBLE
    }

    private fun startClient() {
        if (client != null) return
        client = RearCamClient(
            socketFactory = { wifi.socketFactory() },
            onFrame = { video.post(it) },
            onLive = { live -> runOnUiThread { if (live) status.visibility = View.GONE else if (client != null) setStatus(R.string.rb_rearcam_waiting) } },
        ).also {
            it.rotated = prefs.getBoolean(ROTATE_KEY, false)
            it.start()
        }
    }

    private fun stopClient() {
        client?.stop()
        client = null
    }

    private fun button(icon: Int, label: Int, onClick: () -> Unit) = FrameLayout(this).apply {
        background = ui.touchable(Color.argb(170, 0x1B, 0x1D, 0x21), 26f)
        isClickable = true
        contentDescription = getString(label)
        setOnClickListener { onClick() }
        addView(ImageView(context).apply { setImageResource(icon); setColorFilter(Color.WHITE) },
            FrameLayout.LayoutParams(ui.dp(32f), ui.dp(32f), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(ui.dp(96f), ui.dp(72f))
    }

    private fun toggle(label: Int, onClick: () -> Unit) = ui.text(getString(label), 16f, strong = true).apply {
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        background = ui.touchable(Color.argb(170, 0x1B, 0x1D, 0x21), 24f)
        isClickable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(ui.dp(120f), ui.dp(56f)).apply { topMargin = ui.dp(10f) }
    }

    // draws newest frame (fit, centred) + optional mirror + guide lines
    private class VideoView(context: Context) : View(context) {
        @Volatile private var frame: Bitmap? = null
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        private val m = Matrix()
        private val dst = RectF()
        var mirror = false
            set(v) { field = v; invalidate() }
        var guides = true
            set(v) { field = v; invalidate() }

        fun post(b: Bitmap) {
            frame = b
            postInvalidate()
        }

        override fun onDraw(c: Canvas) {
            val b = frame ?: return
            val scale = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
            val w = b.width * scale
            val h = b.height * scale
            dst.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
            m.reset()
            m.setScale(scale, scale)
            m.postTranslate(dst.left, dst.top)
            if (mirror) m.postScale(-1f, 1f, width / 2f, height / 2f)
            c.drawBitmap(b, m, paint)
            if (guides) drawGuides(c)
        }

        // 3 distance bands: red near, yellow mid, green far ; trapezoid towards horizon
        private fun drawGuides(c: Canvas) {
            val cx = dst.centerX()
            val bottom = dst.bottom
            val hw = dst.width() * 0.36f
            val bands = listOf(
                Triple(0.00f, 0.18f, Color.rgb(0xE5, 0x39, 0x35)),
                Triple(0.18f, 0.36f, Color.rgb(0xFF, 0xC1, 0x07)),
                Triple(0.36f, 0.54f, Color.rgb(0x4C, 0xAF, 0x50)),
            )
            line.strokeWidth = dst.width() / 180f
            for ((from, to, color) in bands) {
                line.color = color
                val y1 = bottom - dst.height() * from
                val y2 = bottom - dst.height() * to
                val w1 = hw * (1f - from * 0.9f)
                val w2 = hw * (1f - to * 0.9f)
                c.drawLine(cx - w1, y1, cx - w2, y2, line)
                c.drawLine(cx + w1, y1, cx + w2, y2, line)
                c.drawLine(cx - w2, y2, cx - w2 + w2 * 0.25f, y2, line)
                c.drawLine(cx + w2, y2, cx + w2 - w2 * 0.25f, y2, line)
            }
        }
    }

    companion object {
        private const val MIRROR_KEY = "rb-rearcam-mirror"
        private const val GUIDES_KEY = "rb-rearcam-guides"
        private const val ROTATE_KEY = "rb-rearcam-rotate"

        fun open(context: Context) {
            context.startActivity(Intent(context, RearCamActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
    }
}
