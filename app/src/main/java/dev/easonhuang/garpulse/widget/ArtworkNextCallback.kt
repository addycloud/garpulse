package dev.easonhuang.garpulse.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.state.PreferencesGlanceStateDefinition
import dev.easonhuang.garpulse.data.ArtworkRepository
import dev.easonhuang.garpulse.data.ArtworkSource
import dev.easonhuang.garpulse.data.ArtworkStore

/** Tapping the painting caption swaps in the next random painting for that widget only. */
object ArtworkNextCallback : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val app = context.applicationContext
        val prefs = runCatching {
            getAppWidgetState(app, PreferencesGlanceStateDefinition, glanceId)
        }.getOrNull() ?: return
        val config = WidgetConfigCodec.read(prefs, WidgetConfig.DEFAULT)
        if (config.artSource == ArtworkSource.NONE) return

        val appWidgetId = runCatching { GlanceAppWidgetManager(app).getAppWidgetId(glanceId) }.getOrNull()
            ?: return
        val provider = AppWidgetManager.getInstance(app).getAppWidgetInfo(appWidgetId)?.provider
            ?: return
        val widget = WidgetCatalog.widgetFor(provider)

        val result = ArtworkRepository(app).fetchLandscape(
            source = config.artSource,
            customUrl = config.artCustomUrl,
            apiKey = config.artApiKey,
        ) ?: return
        val (newPath, artwork) = result
        val caption = listOf(artwork.title, artwork.artist).filter { it.isNotBlank() }
            .joinToString(" · ").ifBlank { artwork.sourceLabel }
        val oldPath = config.artPath

        runCatching {
            updateAppWidgetState(app, PreferencesGlanceStateDefinition, glanceId) { state ->
                val mutable = state.toMutablePreferences()
                mutable[WidgetPrefs.ART_PATH] = newPath
                mutable[WidgetPrefs.ART_CAPTION] = caption
                mutable[WidgetPrefs.ART_FETCHED_AT] = System.currentTimeMillis()
                mutable[WidgetPrefs.ART_DETAIL] = artwork.toDetail()
                mutable
            }
            widget.update(app, glanceId)
        }.onFailure {
            ArtworkStore.delete(newPath)
            return
        }
        if (oldPath != null && oldPath != newPath) ArtworkStore.delete(oldPath)
    }
}
