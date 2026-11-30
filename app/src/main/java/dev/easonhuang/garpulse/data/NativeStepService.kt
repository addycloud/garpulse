package dev.easonhuang.garpulse.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.easonhuang.garpulse.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the phone's hardware step counter registered while the "phone sensors" source is on.
 * Android only counts steps while a listener is registered, so a short-lived Worker would miss
 * steps; a health-type foreground service is the supported way to keep it active all day.
 */
class NativeStepService : Service(), SensorEventListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var repository: NativeStepRepository
    private var sensorManager: SensorManager? = null
    private var sensor: Sensor? = null
    private var handlerThread: HandlerThread? = null
    private var lastWriteAt = 0L

    override fun onCreate() {
        super.onCreate()
        repository = NativeStepRepository(this)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!repository.isReady()) {
            stopSelf()
            return START_NOT_STICKY
        }
        startAsForeground()
        registerListener()
        return START_STICKY
    }

    private fun startAsForeground() {
        val openApp = packageManager.getLaunchIntentForPackage(packageName)?.let { intent ->
            PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_steps)
            .setContentTitle(getString(R.string.native_step_notification_title))
            .setContentText(getString(R.string.native_step_notification_text))
            .setOngoing(true)
            .setContentIntent(openApp)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun registerListener() {
        if (sensor != null) return
        sensor = repository.stepSensor
        val sm = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        sensorManager = sm
        val sensor = this.sensor ?: return
        val thread = HandlerThread("GarPulseNativeSteps").also { it.start() }
        handlerThread = thread
        sm?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL, Handler(thread.looper))
    }

    override fun onSensorChanged(event: SensorEvent?) {
        val value = event?.values?.firstOrNull() ?: return
        val now = System.currentTimeMillis()
        // The counter itself is low power; the expensive part is the DataStore write. The sensor
        // already batches updates, so a short throttle keeps the notification source cheap.
        if (now - lastWriteAt < WRITE_THROTTLE_MS) return
        lastWriteAt = now
        val total = value.toLong()
        scope.launch { repository.onSample(total, now) }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onDestroy() {
        sensorManager?.unregisterListener(this)
        handlerThread?.quitSafely()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.native_step_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            )
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val CHANNEL_ID = "garpulse_native_steps"
        private const val NOTIFICATION_ID = 2407
        private const val WRITE_THROTTLE_MS = 5_000L

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, NativeStepService::class.java))
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, NativeStepService::class.java)) }
        }
    }
}
