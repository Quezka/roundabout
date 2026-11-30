package com.andrerinas.openheadunit.roundabout.dashcam

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.VideoView
import androidx.appcompat.widget.SwitchCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.main.settings.SettingsDrawables
import com.andrerinas.openheadunit.roundabout.system.RbUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

// dashcam clips: grid + player ; views (old roundabout = compose)
// rail strip = overscan => no rail padding here
class ClipsActivity : Activity() {
    private lateinit var ui: RbUi
    private lateinit var store: FileClipStore
    private lateinit var thumbs: ClipThumbs
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val decode = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private lateinit var root: FrameLayout
    private lateinit var listPage: LinearLayout
    private lateinit var grid: RecyclerView
    private lateinit var empty: TextView
    private lateinit var recButton: TextView
    private val adapter = ClipAdapter()
    private var filter = ClipFilter.ALL
    private var shown: List<Clip> = emptyList()
    private var filterPills: List<Pair<ClipFilter, TextView>> = emptyList()

    private var player: View? = null
    private var video: VideoView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = RbUi(this)
        store = FileClipStore(this)
        thumbs = ClipThumbs(this)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        listPage = buildList()
        root.addView(listPage, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        scope.launch { DashcamService.recording.collect { renderRec(it) } }
        scope.launch { DashcamService.events.collect { reload() } }
        askCamera()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onDestroy() {
        scope.cancel()
        decode.shutdownNow()
        main.removeCallbacksAndMessages(null)
        video?.stopPlayback()
        super.onDestroy()
    }

    @Deprecated("Activity back")
    override fun onBackPressed() {
        if (player != null) closePlayer() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    // camera = install-time @ 5.x ; runtime @ 6+
    private fun askCamera() {
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
    }

    // --- list ---

    private fun iconButton(icon: Int, label: Int, onClick: () -> Unit) = FrameLayout(this).apply {
        background = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.rb_rail_btn)
        isClickable = true
        contentDescription = getString(label)
        setOnClickListener { onClick() }
        addView(ImageView(context).apply {
            setImageResource(icon)
            setColorFilter(ui.color(R.color.rb_text))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(ui.dp(28f), ui.dp(28f), Gravity.CENTER))
    }

    private fun pill(label: CharSequence, onClick: () -> Unit) = ui.text(label, 17f, strong = true).apply {
        gravity = Gravity.CENTER
        setPadding(ui.dp(20f), 0, ui.dp(20f), 0)
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun buildList(): LinearLayout {
        val page = ui.vertical().apply { setPadding(ui.dp(24f), ui.dp(18f), ui.dp(24f), 0) }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(iconButton(R.drawable.rb_ic_back, R.string.back) { finish() }, LinearLayout.LayoutParams(ui.dp(64f), ui.dp(52f)))
        header.addView(ui.text(getString(R.string.rb_clips_title), 28f, strong = true).apply { setPadding(ui.dp(18f), 0, ui.dp(18f), 0) })
        val filters = listOf(ClipFilter.ALL to R.string.rb_clips_all, ClipFilter.SAVED to R.string.rb_clips_saved)
            .map { (f, label) -> f to pill(getString(label)) { filter = f; reload() } }
        filterPills = filters
        filters.forEach { (_, p) -> header.addView(p, LinearLayout.LayoutParams(-2, ui.dp(48f)).apply { rightMargin = ui.dp(8f) }) }
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        // auto record: plug in = car on -> rec ; unplug -> stop (rail service watches power)
        val auto = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ui.rounded(ui.color(R.color.rb_container_high), 24f)
            setPadding(ui.dp(18f), 0, ui.dp(12f), 0)
        }
        val sw = SwitchCompat(this).apply {
            isChecked = DashcamService.autoRecord(context)
            trackDrawable = SettingsDrawables.switchTrack(context, ui.palette)
            thumbDrawable = SettingsDrawables.switchThumb(context, ui.palette)
            background = null
            setOnCheckedChangeListener { _, on -> DashcamService.setAutoRecord(context, on) }
        }
        auto.addView(ui.text(getString(R.string.rb_dashcam_auto), 16f, strong = true))
        auto.addView(sw, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = ui.dp(10f) })
        auto.setOnClickListener { sw.toggle() }
        header.addView(auto, LinearLayout.LayoutParams(-2, ui.dp(52f)).apply { rightMargin = ui.dp(10f) })

        recButton = pill("") { DashcamService.toggle(this) }
        header.addView(recButton, LinearLayout.LayoutParams(-2, ui.dp(52f)))
        page.addView(header, LinearLayout.LayoutParams(-1, -2))
        page.addView(ui.note(getString(R.string.rb_dashcam_info)).apply { setPadding(0, ui.dp(10f), 0, ui.dp(10f)) })

        val body = FrameLayout(this)
        grid = RecyclerView(this).apply {
            clipToPadding = false
            setPadding(0, 0, 0, ui.dp(24f))
            adapter = this@ClipsActivity.adapter
        }
        body.addView(grid, FrameLayout.LayoutParams(-1, -1))
        empty = ui.text(getString(R.string.rb_clips_none), 22f, strong = true, muted = true).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        body.addView(empty, FrameLayout.LayoutParams(-1, -1))
        page.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        // adaptive columns ~ 240dp each
        grid.post {
            val span = (grid.width / ui.dp(240f)).coerceAtLeast(1)
            grid.layoutManager = GridLayoutManager(this, span)
        }
        grid.layoutManager = GridLayoutManager(this, 3)
        return page
    }

    private fun renderRec(on: Boolean) {
        recButton.text = getString(if (on) R.string.rb_dashcam_stop else R.string.rb_dashcam_start)
        recButton.background = ui.touchable(if (on) REC_RED else ui.color(R.color.rb_accent), 24f)
        recButton.setTextColor(if (on) Color.WHITE else ui.color(R.color.rb_on_accent))
        if (!on) main.postDelayed({ reload() }, 600)
    }

    private fun reload() {
        filterPills.forEach { (f, p) ->
            val sel = f == filter
            p.background = ui.touchable(if (sel) ui.color(R.color.rb_accent) else ui.color(R.color.rb_container_high), 24f)
            p.setTextColor(if (sel) ui.color(R.color.rb_on_accent) else ui.color(R.color.rb_text))
        }
        scope.launch {
            val all = withContext(Dispatchers.IO) { store.clips() + store.saved() }
            shown = filter.apply(all)
            adapter.notifyDataSetChanged()
            empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun whenText(c: Clip): String =
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(c.modified))

    private fun sizeText(c: Clip) = "%.0f MB".format(c.bytes / 1048576.0)

    private inner class Holder(val card: LinearLayout, val thumb: ImageView, val saved: TextView, val title: TextView, val sub: TextView) :
        RecyclerView.ViewHolder(card)

    private inner class ClipAdapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = shown.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val card = ui.vertical().apply {
                background = ui.touchable(ui.color(R.color.rb_card), 24f)
                isClickable = true
            }
            val box = AspectFrame(this@ClipsActivity).apply {
                background = GradientDrawable().apply {
                    setColor(ui.color(R.color.rb_container_highest))
                    cornerRadii = FloatArray(8) { if (it < 4) ui.dp(24f).toFloat() else 0f }
                }
                if (Build.VERSION.SDK_INT >= 21) clipToOutline = true
            }
            val thumb = ImageView(this@ClipsActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            box.addView(thumb, FrameLayout.LayoutParams(-1, -1))
            box.addView(FrameLayout(this@ClipsActivity).apply {
                background = ui.rounded(Color.argb(115, 0, 0, 0), 20f)
                addView(ImageView(context).apply { setImageResource(R.drawable.rb_ic_play); setColorFilter(Color.WHITE) },
                    FrameLayout.LayoutParams(ui.dp(28f), ui.dp(28f), Gravity.CENTER))
            }, FrameLayout.LayoutParams(ui.dp(56f), ui.dp(56f), Gravity.CENTER))
            val saved = ui.text(getString(R.string.rb_clips_saved), 14f, strong = true).apply {
                background = ui.rounded(ui.color(R.color.rb_accent), 10f)
                setTextColor(ui.color(R.color.rb_on_accent))
                setPadding(ui.dp(10f), ui.dp(3f), ui.dp(10f), ui.dp(3f))
            }
            box.addView(saved, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, ui.dp(10f), ui.dp(10f), 0) })
            card.addView(box, LinearLayout.LayoutParams(-1, -2))
            val title = ui.text("", 18f, strong = true)
            val sub = ui.text("", 15f, muted = true)
            card.addView(ui.vertical().apply {
                setPadding(ui.dp(16f), ui.dp(10f), ui.dp(16f), ui.dp(12f))
                addView(title)
                addView(sub)
            })
            card.layoutParams = RecyclerView.LayoutParams(-1, -2).apply { setMargins(ui.dp(6f), ui.dp(6f), ui.dp(6f), ui.dp(6f)) }
            return Holder(card, thumb, saved, title, sub)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val clip = shown[position]
            val path = store.path(clip)
            h.title.text = whenText(clip)
            h.sub.text = sizeText(clip)
            h.saved.visibility = if (clip.saved) View.VISIBLE else View.GONE
            h.card.setOnClickListener { openPlayer(clip) }
            h.thumb.setImageDrawable(null)
            h.thumb.tag = path
            val px = ui.dp(240f)
            // decode slow @ atom -> one worker ; drop if row reused
            decode.execute {
                val bmp: Bitmap? = thumbs.thumb(path, px)
                main.post { if (h.thumb.tag == path && bmp != null) h.thumb.setImageBitmap(bmp) }
            }
        }
    }

    // --- player ---

    private var playing: Clip? = null
    private var progress: SeekBar? = null
    private var playIcon: ImageView? = null
    private val tick = object : Runnable {
        override fun run() {
            val v = video ?: return
            if (v.duration > 0) progress?.progress = (v.currentPosition * 1000L / v.duration).toInt()
            if (v.isPlaying) main.postDelayed(this, 250)
        }
    }

    private fun openPlayer(clip: Clip) {
        closePlayer()
        playing = clip
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.BLACK)
            setPadding(ui.dp(16f), ui.dp(16f), ui.dp(16f), ui.dp(16f))
            isClickable = true
        }
        val stage = FrameLayout(this).apply { background = ui.rounded(Color.BLACK, 28f) }
        val v = VideoView(this)
        stage.addView(v, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        page.addView(stage, LinearLayout.LayoutParams(0, -1, 1f).apply { rightMargin = ui.dp(16f) })

        val side = ui.vertical().apply {
            background = ui.rounded(ui.color(R.color.rb_card), 28f)
            setPadding(ui.dp(20f), ui.dp(20f), ui.dp(20f), ui.dp(20f))
        }
        side.addView(iconButton(R.drawable.rb_ic_back, R.string.back) { closePlayer() }, LinearLayout.LayoutParams(ui.dp(64f), ui.dp(52f)))
        side.addView(ui.text(whenText(clip), 22f, strong = true).apply { setPadding(0, ui.dp(16f), 0, 0) })
        side.addView(ui.text(sizeText(clip), 15f, muted = true))
        side.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        val bar = SeekBar(this).apply {
            max = 1000
            if (Build.VERSION.SDK_INT >= 21) {
                progressTintList = android.content.res.ColorStateList.valueOf(ui.color(R.color.rb_accent))
                thumbTintList = android.content.res.ColorStateList.valueOf(ui.color(R.color.rb_accent))
            }
            minimumHeight = ui.dp(40f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    if (fromUser && v.duration > 0) v.seekTo((p.toLong() * v.duration / 1000).toInt())
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        progress = bar
        side.addView(bar, LinearLayout.LayoutParams(-1, -2))

        val i = shown.indexOfFirst { it.name == clip.name && it.saved == clip.saved }
        // list = newest first => prev = older (i + 1)
        val older = shown.getOrNull(i + 1)
        val newer = shown.getOrNull(i - 1)
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        controls.addView(iconButton(R.drawable.rb_ic_prev, R.string.rb_clips_older) { older?.let { openPlayer(it) } }.apply {
            alpha = if (older != null) 1f else 0.35f
        }, LinearLayout.LayoutParams(ui.dp(64f), ui.dp(60f)))
        controls.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val play = FrameLayout(this).apply {
            background = ui.touchable(ui.color(R.color.rb_accent), 26f)
            isClickable = true
            setOnClickListener {
                if (v.isPlaying) v.pause() else { v.start(); main.post(tick) }
                renderPlay(v.isPlaying)
            }
        }
        playIcon = ImageView(this).apply { setColorFilter(ui.color(R.color.rb_on_accent)) }
        play.addView(playIcon, FrameLayout.LayoutParams(ui.dp(30f), ui.dp(30f), Gravity.CENTER))
        controls.addView(play, LinearLayout.LayoutParams(ui.dp(96f), ui.dp(72f)))
        controls.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        controls.addView(iconButton(R.drawable.rb_ic_next, R.string.rb_clips_newer) { newer?.let { openPlayer(it) } }.apply {
            alpha = if (newer != null) 1f else 0.35f
        }, LinearLayout.LayoutParams(ui.dp(64f), ui.dp(60f)))
        side.addView(controls, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(8f) })

        val save = ui.button(getString(if (clip.saved) R.string.rb_clips_saved else R.string.rb_clips_save), primary = false) {
            if (!clip.saved && store.protect(clip)) {
                reloadThen { shown.firstOrNull { it.name == clip.name && it.saved }?.let { openPlayer(it) } }
            }
        }.apply { alpha = if (clip.saved) 0.5f else 1f }
        side.addView(save, LinearLayout.LayoutParams(-1, ui.dp(56f)).apply { topMargin = ui.dp(16f) })
        val delete = ui.button(getString(R.string.rb_clips_delete), primary = false) {
            ui.ask(getString(R.string.rb_clips_delete_confirm), null, getString(R.string.rb_clips_delete)) {
                store.delete(clip)
                closePlayer()
                reload()
            }
        }.apply { setTextColor(Color.rgb(0xFF, 0x6B, 0x6B)) }
        side.addView(delete, LinearLayout.LayoutParams(-1, ui.dp(56f)).apply { topMargin = ui.dp(10f) })
        page.addView(side, LinearLayout.LayoutParams(ui.dp(300f), -1))

        root.addView(page, FrameLayout.LayoutParams(-1, -1))
        listPage.visibility = View.GONE
        player = page
        video = v
        v.setVideoPath(store.path(clip))
        v.setOnPreparedListener { main.post(tick) }
        v.setOnCompletionListener { renderPlay(false); progress?.progress = 1000 }
        v.start()
        renderPlay(true)
    }

    private fun renderPlay(on: Boolean) {
        playIcon?.setImageResource(if (on) R.drawable.rb_ic_pause else R.drawable.rb_ic_play)
    }

    private fun reloadThen(then: () -> Unit) {
        scope.launch {
            val all = withContext(Dispatchers.IO) { store.clips() + store.saved() }
            shown = filter.apply(all)
            adapter.notifyDataSetChanged()
            empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
            then()
        }
    }

    private fun closePlayer() {
        main.removeCallbacks(tick)
        video?.stopPlayback()
        video = null
        player?.let { root.removeView(it) }
        player = null
        playing = null
        listPage.visibility = View.VISIBLE
    }

    // 16:9 box from width
    private class AspectFrame(context: android.content.Context) : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(w * 9 / 16, MeasureSpec.EXACTLY))
        }
    }

    companion object {
        val REC_RED = Color.rgb(0xE5, 0x39, 0x35)

        fun open(context: android.content.Context) {
            context.startActivity(android.content.Intent(context, ClipsActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
