package com.andrerinas.openheadunit.roundabout.dashcam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.Settings
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Calendar

// loop recorder ; foreground <- else killed @ low ram
// port of old roundabout dashcam ; camera1 <- tablet hal = legacy
class DashcamService : Service() {
    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private lateinit var store: FileClipStore
    private val recorders = mutableMapOf<Lens, DashRecorder>()
    private var current: Lens? = null
    private var cabinWorks = true
    private var currentName: String? = null
    private var lastName: String? = null
    private var saveCurrent = false
    private var lastEvent = 0L
    private val sensors by lazy { getSystemService(SENSOR_SERVICE) as SensorManager }
    private val impact = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            if (ImpactDetector.isImpact(e.values[0], e.values[1], e.values[2])) markEvent()
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = FileClipStore(this)
        thread = HandlerThread("dashcam").apply { start() }
        // own looper -> recorder callbacks off main thread
        handler = Handler(thread.looper)
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
            else startForeground(NOTIFICATION_ID, notification())
        } catch (e: Exception) {
            AppLog.e("Dashcam: no foreground: ${e.message}")
            stopSelf()
            return
        }
        state.value = true
        handler.post { next() }
        // ~5 hz ; only while recording
        sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sensors.registerListener(impact, it, SensorManager.SENSOR_DELAY_NORMAL, handler)
        }
        instance = this
    }

    // keep prev clip now + current clip when it closes
    fun markEvent() {
        handler.post {
            val now = System.currentTimeMillis()
            if (now - lastEvent < ImpactDetector.COOLDOWN_MS) return@post
            lastEvent = now
            lastName?.let { n -> store.clips().firstOrNull { it.name == n }?.let(store::protect) }
            saveCurrent = true
            events.tryEmit(now)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) stopSelf()
        return START_NOT_STICKY
    }

    // one cam open at a time ; road -> cabin -> road ...
    private fun next() {
        current?.let { recorders[it]?.close() }
        recorders.clear()
        val finished = currentName
        if (finished != null) {
            if (saveCurrent) {
                store.clips().firstOrNull { it.name == finished }?.let(store::protect)
                saveCurrent = false
            }
            lastName = finished
        }
        prune()
        var lens = DashcamPolicy.nextLens(current, cabinWorks)
        var r: DashRecorder = CameraRecorder(store.dir, lens)
        if (!r.open()) {
            if (lens == Lens.CABIN) cabinWorks = false
            lens = Lens.ROAD
            r = CameraRecorder(store.dir, lens)
            if (!r.open()) { fail("camera open"); return }
        }
        val c = Calendar.getInstance()
        val name = DashcamPolicy.clipName(lens,
            c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH),
            c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND),
        )
        current = lens
        currentName = name
        recorders[lens] = r
        lenses.value = setOf(lens)
        if (!r.start(name, DashcamPolicy.durationMs(lens)) { handler.post { next() } }) {
            r.close()
            recorders.clear()
            if (lens == Lens.CABIN) { cabinWorks = false; handler.post { next() } } else fail("recorder start")
        }
    }

    private fun fail(what: String) {
        AppLog.e("Dashcam: $what failed")
        failures.tryEmit(what)
        stopSelf()
    }

    private fun prune() {
        DashcamPolicy.toDelete(store.clips(), store.freeBytes()).forEach(store::delete)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        sensors.unregisterListener(impact)
        if (::handler.isInitialized) {
            // close segment first ; then save if event pending
            handler.post {
                recorders.values.forEach { it.close() }
                recorders.clear()
                if (saveCurrent) currentName?.let { n -> store.clips().firstOrNull { it.name == n }?.let(store::protect) }
                thread.quitSafely()
            }
        }
        state.value = false
        lenses.value = emptySet()
        super.onDestroy()
    }

    private fun notification(): Notification {
        if (Build.VERSION.SDK_INT >= 26) {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.rb_dashcam), NotificationManager.IMPORTANCE_LOW))
        }
        val stop = PendingIntent.getService(this, 1, Intent(this, DashcamService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0))
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_sym_videocam_fill)
            .setContentTitle(getString(R.string.rb_dashcam_recording))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setContentIntent(stop)
            .build()
    }

    companion object {
        private const val CHANNEL = "dashcam"
        private const val NOTIFICATION_ID = 7107
        private const val ACTION_STOP = "stop"
        const val AUTO_KEY = "rb-dashcam-auto"
        private val state = MutableStateFlow(false)
        val recording: StateFlow<Boolean> get() = state
        @Volatile private var instance: DashcamService? = null
        val events = MutableSharedFlow<Long>(extraBufferCapacity = 4)
        val failures = MutableSharedFlow<String>(extraBufferCapacity = 4)
        // lenses actually recording
        val lenses = MutableStateFlow<Set<Lens>>(emptySet())

        // manual save ; false if not recording
        fun saveEvent(): Boolean = instance?.let { it.markEvent(); true } ?: false

        fun autoRecord(context: Context): Boolean =
            context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).getBoolean(AUTO_KEY, false)

        fun setAutoRecord(context: Context, on: Boolean) =
            context.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(AUTO_KEY, on).apply()

        fun start(context: Context) {
            try {
                val i = Intent(context, DashcamService::class.java)
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
            } catch (e: Exception) { AppLog.e("Dashcam: start: ${e.message}") }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, DashcamService::class.java))
        }

        fun toggle(context: Context) = if (state.value) stop(context) else start(context)
    }
}
