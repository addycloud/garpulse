package dev.easonhuang.garpulse.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import androidx.core.content.ContextCompat
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.easonhuang.garpulse.R
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val Context.nativeStepDataStore by preferencesDataStore(name = "garpulse_native_steps")

/** Today's phone-step total with the sensor state it was derived from. */
data class NativeStepReading(
    val steps: Long,
    val day: LocalDate,
    val totalSinceReboot: Long,
    val updatedAtMillis: Long,
)

/**
 * Turns the phone's cumulative step counter into a per-day value that can sit next to Health
 * Connect and Garmin as an independent, opt-in source. Only steps are exposed: the phone cannot
 * natively measure heart rate, sleep stages or body composition.
 *
 * The counter resets on reboot and only counts while a listener is registered (the companion
 * [NativeStepService] keeps it registered). Crossing midnight re-anchors on the last sample so
 * yesterday's steps never leak into today. History starts on the day the source is enabled.
 */
class NativeStepRepository(private val context: Context) {

    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val dayFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("EEE", Locale.getDefault())

    private val lastTotalKey = longPreferencesKey("last_total")
    private val lastAtKey = longPreferencesKey("last_at")
    private val anchorKey = longPreferencesKey("day_anchor")
    private val dayKey = stringPreferencesKey("day")
    private val historyKey = stringPreferencesKey("history")

    private val sensorManager: SensorManager? =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    /** The hardware counter, or null on devices without one. */
    val stepSensor: Sensor? get() = sensorManager?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)

    fun sensorAvailable(): Boolean = stepSensor != null

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) ==
            PackageManager.PERMISSION_GRANTED

    fun isReady(): Boolean = sensorAvailable() && hasPermission()

    /**
     * Called by the foreground service whenever the sensor reports a new cumulative value.
     * A first-ever sample anchors at that value (no invented steps since boot); a lower value
     * means the phone rebooted and counting restarts from zero; a new local day re-anchors on
     * the last value from the previous day.
     */
    suspend fun onSample(totalSinceReboot: Long, atMillis: Long = System.currentTimeMillis()) {
        if (totalSinceReboot < 0L) return
        val day = java.time.Instant.ofEpochMilli(atMillis).atZone(zone).toLocalDate()
        val previous = context.nativeStepDataStore.data.first()
        val lastTotal = previous[lastTotalKey]
        val storedDay = previous[dayKey]?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val anchor = when {
            lastTotal == null -> totalSinceReboot
            totalSinceReboot < lastTotal -> 0L
            storedDay != null && storedDay != day -> lastTotal
            else -> previous[anchorKey] ?: 0L
        }
        val todaySteps = (totalSinceReboot - anchor).coerceAtLeast(0L)
        val history = readHistory(previous[historyKey].orEmpty()).apply { put(day.toString(), todaySteps) }
        context.nativeStepDataStore.edit { prefs ->
            prefs[lastTotalKey] = totalSinceReboot
            prefs[lastAtKey] = atMillis
            prefs[anchorKey] = anchor
            prefs[dayKey] = day.toString()
            prefs[historyKey] = history.toList().sortedBy { it.first }
                .takeLast(HISTORY_DAYS)
                .joinToString(",") { "${it.first}:${it.second}" }
        }
    }

    /** Latest stored reading. A stale store from yesterday reports zero until the next sample. */
    suspend fun reading(): NativeStepReading? {
        val prefs = context.nativeStepDataStore.data.first()
        val lastTotal = prefs[lastTotalKey] ?: return null
        val storedDay = runCatching { LocalDate.parse(prefs[dayKey].orEmpty()) }.getOrNull() ?: return null
        val today = LocalDate.now(zone)
        val anchor = prefs[anchorKey] ?: 0L
        val steps = if (storedDay == today) (lastTotal - anchor).coerceAtLeast(0L) else 0L
        return NativeStepReading(steps, today, lastTotal, prefs[lastAtKey] ?: 0L)
    }

    suspend fun summary(system: UnitSystem = UnitSystem.METRIC): MetricSummary? {
        val current = reading() ?: return null
        return MetricSummary(
            metric = Metric.STEPS,
            value = Metric.STEPS.formatValue(current.steps.toFloat(), system),
            caption = context.getString(R.string.native_step_source_caption),
            hasData = current.steps > 0L,
            granted = true,
            system = system,
            source = ValueSource.NATIVE_PHONE,
        )
    }

    /** Daily history since the source was enabled, newest day last. */
    suspend fun series(days: Int, system: UnitSystem = UnitSystem.METRIC): List<SeriesPoint> {
        val prefs = context.nativeStepDataStore.data.first()
        val history = readHistory(prefs[historyKey].orEmpty())
        val today = LocalDate.now(zone)
        val current = reading()
        if (current != null) history[today.toString()] = current.steps
        val points = (0 until days).mapNotNull { i ->
            val date = today.minusDays((days - 1 - i).toLong())
            val value = history[date.toString()]?.toFloat() ?: return@mapNotNull null
            SeriesPoint(
                date.atStartOfDay(zone).toInstant(),
                Metric.STEPS.fromBase(value, system),
                dayFormatter.format(date),
            )
        }
        return points
    }

    suspend fun detail(system: UnitSystem = UnitSystem.METRIC): MetricDetail? {
        val points = series(14, system)
        if (points.isEmpty()) return null
        fun fmt(value: Float) = context.getString(
            R.string.value_with_unit,
            Metric.STEPS.formatValue(value, system),
            Metric.STEPS.unit(context, system),
        )
        val values = points.map { it.value }
        return MetricDetail(
            metric = Metric.STEPS,
            headline = Metric.STEPS.formatValue(values.last(), system),
            caption = context.getString(R.string.native_step_source_caption),
            points = points,
            stats = listOf(
                context.getString(R.string.stat_daily_avg) to fmt(values.average().toFloat()),
                context.getString(R.string.stat_best_day) to fmt(values.max()),
                context.getString(R.string.stat_14day_total) to fmt(values.sum()),
            ),
            recent = points.takeLast(20).reversed().map { RecordRow(fmt(it.value), it.label) },
            system = system,
            source = ValueSource.NATIVE_PHONE,
        )
    }

    suspend fun reset() {
        context.nativeStepDataStore.edit { it.clear() }
    }

    suspend fun diagnosticDump(): String {
        val prefs = context.nativeStepDataStore.data.first()
        return buildString {
            appendLine("nativeSensorAvailable=${sensorAvailable()}")
            appendLine("nativePermission=${hasPermission()}")
            appendLine("nativeLastTotal=${prefs[lastTotalKey]}")
            appendLine("nativeAnchor=${prefs[anchorKey]}")
            appendLine("nativeDay=${prefs[dayKey].orEmpty()}")
            appendLine("nativeHistory=${prefs[historyKey].orEmpty()}")
        }
    }

    private fun readHistory(raw: String): MutableMap<String, Long> {
        if (raw.isBlank()) return mutableMapOf()
        return raw.split(',').mapNotNull { entry ->
            val parts = entry.split(':')
            if (parts.size != 2) return@mapNotNull null
            val day = runCatching { LocalDate.parse(parts[0]) }.getOrNull() ?: return@mapNotNull null
            val steps = parts[1].toLongOrNull() ?: return@mapNotNull null
            day.toString() to steps
        }.toMap().toMutableMap()
    }

    companion object {
        private const val HISTORY_DAYS = 14
    }
}
