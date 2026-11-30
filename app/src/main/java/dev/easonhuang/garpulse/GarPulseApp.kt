package dev.easonhuang.garpulse

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import dev.easonhuang.garpulse.data.DashboardPreferences
import dev.easonhuang.garpulse.data.ExportManager
import dev.easonhuang.garpulse.data.GarminMetricRepository
import dev.easonhuang.garpulse.data.GarminPersonalApi
import dev.easonhuang.garpulse.data.GoalsRepository
import dev.easonhuang.garpulse.data.HealthConnectManager
import dev.easonhuang.garpulse.data.LanguagePreferences
import dev.easonhuang.garpulse.data.MetricSourcePreferences
import dev.easonhuang.garpulse.data.NativeStepRepository
import dev.easonhuang.garpulse.data.NativeStepService
import dev.easonhuang.garpulse.data.UnitPreferences
import dev.easonhuang.garpulse.widget.ArtworkScheduler
import dev.easonhuang.garpulse.widget.WidgetUpdateScheduler

class GarPulseApp : Application() {
    val metricSource: MetricSourcePreferences by lazy { MetricSourcePreferences(this) }
    val garminApi: GarminPersonalApi by lazy { GarminPersonalApi(metricSource) }
    val garminMetrics: GarminMetricRepository by lazy { GarminMetricRepository(this, garminApi, metricSource) }
    val nativeSteps: NativeStepRepository by lazy { NativeStepRepository(this) }
    // Unified read facade: Health Connect, Garmin API and opt-in phone steps share one priority order.
    val healthConnect: HealthConnectManager by lazy {
        HealthConnectManager(
            this,
            sourcePrefs = metricSource,
            garmin = garminMetrics,
            native = nativeSteps,
        )
    }
    val goals: GoalsRepository by lazy { GoalsRepository(this) }
    val units: UnitPreferences by lazy { UnitPreferences(this) }
    val exporter: ExportManager by lazy { ExportManager(this, healthConnect, units) }
    val dashboardPrefs: DashboardPreferences by lazy { DashboardPreferences(this) }
    val language: LanguagePreferences by lazy { LanguagePreferences(this) }

    override fun onCreate() {
        super.onCreate()
        LanguagePreferences.applyAtStartup(this)
        WidgetUpdateScheduler.ensureScheduled(this)
        CoroutineScope(Dispatchers.Default).launch { ArtworkScheduler.ensureScheduled(this@GarPulseApp) }
        CoroutineScope(Dispatchers.IO).launch {
            if (metricSource.snapshot().nativeEnabled && nativeSteps.isReady()) {
                NativeStepService.start(this@GarPulseApp)
            }
        }
    }
}
