package dev.easonhuang.garpulse.widget

import android.content.Context
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.easonhuang.garpulse.data.ArtworkRepository
import dev.easonhuang.garpulse.data.ArtworkStore
import dev.easonhuang.garpulse.data.ArtworkSource
import java.util.concurrent.TimeUnit

/**
 * Refreshes painting images for widgets whose [WidgetConfig.artSource] is set. Each widget keeps
 * its own refresh interval; this worker is scheduled at the shortest interval in use and skips
 * instances that are not due yet. A failed fetch never fails the whole worker.
 */
class ArtworkRefreshWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        val force = inputData.getBoolean(KEY_FORCE, false)
        val repository = ArtworkRepository(context)
        val keepPaths = mutableSetOf<String>()

        WidgetCatalog.placed(context).forEach { placed ->
            val prefs = runCatching {
                getAppWidgetState(context, PreferencesGlanceStateDefinition, placed.glanceId)
            }.getOrNull() ?: return@forEach
            val config = WidgetConfigCodec.read(prefs, WidgetCatalog.defaultsFor(placed.provider))
            if (config.artSource == ArtworkSource.NONE) return@forEach

            config.artPath?.let(keepPaths::add)
            val now = System.currentTimeMillis()
            val due = force || now - config.artFetchedAt >= config.artRefreshMinutes * 60_000L
            if (!due) {
                // Keep the cached painting even while waiting for the next scheduled refresh.
                return@forEach
            }

            val result = repository.fetchLandscape(
                source = config.artSource,
                customUrl = config.artCustomUrl,
                apiKey = config.artApiKey,
            ) ?: return@forEach

            val (newPath, artwork) = result
            val caption = listOf(artwork.title, artwork.artist).filter { it.isNotBlank() }
                .joinToString(" · ").ifBlank { artwork.sourceLabel }
            val oldPath = config.artPath
            runCatching {
                updateAppWidgetState(context, PreferencesGlanceStateDefinition, placed.glanceId) { state ->
                    val mutable = state.toMutablePreferences()
                    mutable[WidgetPrefs.ART_PATH] = newPath
                    mutable[WidgetPrefs.ART_CAPTION] = caption
                    mutable[WidgetPrefs.ART_FETCHED_AT] = now
                    mutable[WidgetPrefs.ART_DETAIL] = artwork.toDetail()
                    mutable
                }
                val widget = WidgetCatalog.widgetFor(placed.provider)
                widget.update(context, placed.glanceId)
            }.onFailure {
                ArtworkStore.delete(newPath)
                return@forEach
            }
            keepPaths.add(newPath)
            if (oldPath != null && oldPath != newPath) ArtworkStore.delete(oldPath)
        }

        ArtworkStore.prune(context, keepPaths)
        return Result.success()
    }

    companion object {
        const val KEY_FORCE = "force"
    }
}

/** Schedules the shared artwork refresh worker based on the intervals actually in use. */
object ArtworkScheduler {
    private const val WORK_NAME = "garpulse_artwork_refresh"
    private const val NOW_WORK_NAME = "garpulse_artwork_refresh_now"
    private const val FIRST_WORK_NAME = "garpulse_artwork_first_fetch"

    /** Re-evaluates the shortest interval; safe to call on every app start and settings change. */
    suspend fun ensureScheduled(context: Context) {
        val intervals = WidgetCatalog.placed(context).mapNotNull { placed ->
            val prefs = runCatching {
                getAppWidgetState(context, PreferencesGlanceStateDefinition, placed.glanceId)
            }.getOrNull() ?: return@mapNotNull null
            val config = WidgetConfigCodec.read(prefs, WidgetCatalog.defaultsFor(placed.provider))
            config.artSource.takeIf { it != ArtworkSource.NONE }?.let {
                config.artRefreshMinutes.coerceIn(
                    WidgetConfig.MIN_ART_REFRESH_MINUTES,
                    WidgetConfig.MAX_ART_REFRESH_MINUTES,
                )
            }
        }
        val wm = WorkManager.getInstance(context)
        if (intervals.isEmpty()) {
            wm.cancelUniqueWork(WORK_NAME)
            return
        }
        val minutes = intervals.minOrNull()!!
        wm.enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<ArtworkRefreshWorker>(minutes.toLong(), TimeUnit.MINUTES)
                .build(),
        )
    }

    /**
     * One-shot backfill for widgets whose source is enabled but whose first painting never
     * arrived (e.g. configured before this feature fetched on save). KEEP deduplicates the
     * repeated calls Glance makes while animating.
     */
    fun ensureFirstFetch(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            FIRST_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<ArtworkRefreshWorker>().build(),
        )
    }

    /** Fetches a fresh painting immediately for every artwork widget, ignoring due time. */
    fun refreshNow(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            NOW_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<ArtworkRefreshWorker>()
                .setInputData(androidx.work.Data.Builder().putBoolean(ArtworkRefreshWorker.KEY_FORCE, true).build())
                .build(),
        )
    }
}
