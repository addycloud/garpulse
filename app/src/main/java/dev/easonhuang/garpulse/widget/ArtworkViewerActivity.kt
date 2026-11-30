package dev.easonhuang.garpulse.widget

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.easonhuang.garpulse.R
import dev.easonhuang.garpulse.data.Artwork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.max

/**
 * Saves a painting into the media gallery. MediaStore handles scoped storage on every supported
 * API (28+), so no storage permission is needed: on 29+ the row is staged with IS_PENDING and
 * published once the JPEG is written; on 28 the row is inserted and filled in place.
 */
private fun saveToGallery(context: Context, bitmap: Bitmap, title: String): Boolean {
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date())
    val safe = title.replace(Regex("[^\\w\\- ]"), "").trim().take(40).ifBlank { "artwork" }
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "GarPulse_${safe}_$stamp.jpg")
        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/GarPulse")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
    }
    val resolver = context.contentResolver
    val uri = runCatching {
        resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
    }.getOrNull() ?: return false
    val written = runCatching {
        resolver.openOutputStream(uri)?.use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out) }
    }.getOrNull() ?: false
    if (!written) {
        runCatching { resolver.delete(uri, null, null) }
        return false
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val published = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
        runCatching { resolver.update(uri, published, null, null) }
    }
    return true
}

/**
 * Fullscreen viewer opened by tapping a painting on the home screen. The widget caption can only
 * hold one line, so the complete metadata is passed as a compact JSON extra and rendered here.
 */
class ArtworkViewerActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra(EXTRA_PATH)
        val artwork = Artwork.fromDetail(intent.getStringExtra(EXTRA_DETAIL))
        setContent {
            MaterialTheme {
                ArtworkViewerScreen(path, artwork, onClose = { finish() })
            }
        }
    }

    companion object {
        const val EXTRA_PATH = "artwork_path"
        const val EXTRA_DETAIL = "artwork_detail"

        /** Widget actions run from another process, so the launch needs NEW_TASK. */
        fun launchIntent(context: Context, path: String?, detail: String?): Intent =
            Intent(context, ArtworkViewerActivity::class.java).apply {
                putExtra(EXTRA_PATH, path)
                putExtra(EXTRA_DETAIL, detail)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
    }
}

@Composable
private fun ArtworkViewerScreen(path: String?, artwork: Artwork?, onClose: () -> Unit) {
    val context = LocalContext.current
    var bitmap by remember(path) { mutableStateOf<Bitmap?>(null) }
    var infoExpanded by remember { mutableStateOf(true) }
    var scale by remember { mutableStateOf(1f) }
    var offsetX by remember { mutableStateOf(0f) }
    var offsetY by remember { mutableStateOf(0f) }

    LaunchedEffect(path) {
        bitmap = withContext(Dispatchers.IO) {
            val metrics = context.resources.displayMetrics
            // The cached file is already capped at 2560px; ask for up to 2x the screen so a
            // zoomed-in painting stays crisp without holding a giant bitmap in memory.
            WidgetImageStore.load(path, maxDimension = max(metrics.widthPixels, metrics.heightPixels) * 2)
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        val image = bitmap
        if (image != null) {
            Image(
                bitmap = image.asImageBitmap(),
                contentDescription = artwork?.title,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        val area = size
                        detectTransformGestures { _, pan, zoom, _ ->
                            val next = (scale * zoom).coerceIn(1f, 5f)
                            scale = next
                            if (next <= 1.01f) {
                                offsetX = 0f
                                offsetY = 0f
                            } else {
                                val boundX = area.width.toFloat() * (next - 1f)
                                val boundY = area.height.toFloat() * (next - 1f)
                                offsetX = (offsetX + pan.x).coerceIn(-boundX, boundX)
                                offsetY = (offsetY + pan.y).coerceIn(-boundY, boundY)
                            }
                        }
                    }
                    .pointerInput(Unit) {
                        detectTapGestures(onDoubleTap = {
                            if (scale > 1.5f) {
                                scale = 1f
                                offsetX = 0f
                                offsetY = 0f
                            } else {
                                scale = 2.5f
                            }
                        })
                    }
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offsetX
                        translationY = offsetY
                    },
            )
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.art_viewer_loading),
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.art_viewer_close),
                    tint = Color.White,
                )
            }
            Spacer(Modifier.weight(1f))
            if (image != null) {
                IconButton(onClick = {
                    val current = image ?: return@IconButton
                    val title = artwork?.title.orEmpty()
                    // Gallery writes are small, but keep them off the main thread regardless.
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        val ok = saveToGallery(context, current, title)
                        withContext(kotlinx.coroutines.Dispatchers.Main) {
                            Toast.makeText(
                                context,
                                context.getString(
                                    if (ok) R.string.art_viewer_saved else R.string.art_viewer_save_failed,
                                ),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                }) {
                    Icon(
                        imageVector = Icons.Default.Save,
                        contentDescription = stringResource(R.string.art_viewer_save),
                        tint = Color.White,
                    )
                }
            }
            Text(
                text = stringResource(R.string.art_viewer_title),
                color = Color.White,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(end = 12.dp),
            )
        }

        if (artwork != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color(0xDD000000))
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        if (artwork.title.isNotBlank()) {
                            Text(
                                text = artwork.title,
                                color = Color.White,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val meta = listOfNotNull(
                            artwork.artist.takeIf { it.isNotBlank() },
                            artwork.year.takeIf { it.isNotBlank() },
                            artwork.sourceLabel.takeIf { it.isNotBlank() },
                        ).joinToString(" · ")
                        if (meta.isNotBlank()) {
                            Text(
                                text = meta,
                                color = Color(0xFFCCCCCC),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    TextButton(onClick = { infoExpanded = !infoExpanded }) {
                        Text(
                            text = stringResource(
                                if (infoExpanded) R.string.art_viewer_hide else R.string.art_viewer_more,
                            ),
                        )
                    }
                }
                if (infoExpanded) {
                    Spacer(Modifier.height(4.dp))
                    if (artwork.description.isNotBlank()) {
                        Text(
                            text = artwork.description,
                            color = Color(0xFFE8E8E8),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.art_viewer_no_description),
                            color = Color(0xFFAAAAAA),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (artwork.sourceUrl.isNotBlank()) {
                        TextButton(onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(artwork.sourceUrl))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        }) {
                            Text(stringResource(R.string.art_viewer_open_source))
                        }
                    }
                    Text(
                        text = stringResource(R.string.art_viewer_zoom_hint),
                        color = Color(0xFF999999),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}
