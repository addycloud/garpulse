package dev.easonhuang.garpulse.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.easonhuang.garpulse.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlin.math.max
import kotlin.random.Random

/** A museum or custom endpoint that can supply a random public-domain painting. */
enum class ArtworkSource(val key: String) {
    NONE("none"),
    CHICAGO("chicago"),
    MET("met"),
    CLEVELAND("cleveland"),
    HARVARD("harvard"),
    SMITHSONIAN("smithsonian"),
    CUSTOM("custom"),
    ;

    /** Needs a key the user supplies. Kept here so the editor can show the field conditionally. */
    val needsKey: Boolean get() = this == HARVARD || this == SMITHSONIAN

    companion object {
        fun fromKey(key: String?): ArtworkSource =
            entries.firstOrNull { it.key == key } ?: NONE
    }
}

/**
 * How a painting is fitted into a widget whose aspect ratio differs from the artwork.
 * CROP fills the tile and slices off the excess, FIT shows the whole painting against the
 * widget background, BLUR layers the complete painting over a heavily down-sampled copy of
 * itself so no letterbox margin is empty.
 */
enum class ArtworkFitMode(val key: String) {
    CROP("crop"),
    FIT("fit"),
    BLUR("blur"),
    ;

    companion object {
        fun fromKey(key: String?): ArtworkFitMode =
            entries.firstOrNull { it.key == key } ?: BLUR
    }
}

/** One resolved artwork, with everything the widget and the fullscreen viewer need. */
data class Artwork(
    val title: String,
    val artist: String,
    val imageUrl: String,
    /** Short source name for the caption, e.g. "The Met". */
    val sourceLabel: String,
    /** Display year or period, when the source exposes one. */
    val year: String = "",
    /** Short curatorial description, when the source exposes one. */
    val description: String = "",
    /** Link to the museum's own object page, when available. */
    val sourceUrl: String = "",
) {
    /**
     * Compact JSON stored alongside the widget so the fullscreen viewer keeps the full metadata
     * even though the widget caption only shows a condensed line.
     */
    fun toDetail(): String = runCatching {
        JSONObject().apply {
            put("t", title)
            put("a", artist)
            put("i", imageUrl)
            put("s", sourceLabel)
            put("y", year)
            put("d", description)
            put("u", sourceUrl)
        }.toString()
    }.getOrDefault("")

    companion object {
        fun fromDetail(raw: String?): Artwork? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val o = JSONObject(raw)
                Artwork(
                    title = o.optString("t"),
                    artist = o.optString("a"),
                    imageUrl = o.optString("i"),
                    sourceLabel = o.optString("s"),
                    year = o.optString("y"),
                    description = o.optString("d"),
                    sourceUrl = o.optString("u"),
                )
            }.getOrNull()
        }
    }
}

/** Stable store for artwork images. Separate from user pictures so one never deletes the other. */
object ArtworkStore {
    private const val DIR = "artwork_images"
    // Some museum endpoints hand out 20-50MB "print" originals. Downscale on ingest so every
    // cached painting is roughly the same size; widgets only ever need a few hundred pixels.
    private const val MAX_STORED_EDGE = 2560

    private fun directory(context: Context): File =
        File(context.applicationContext.filesDir, DIR).apply { if (!exists()) mkdirs() }

    /**
     * Downloads [url] into private storage; returns the internal path or null on failure.
     * Extra [headers] matter for sources behind a bot check: Chicago's IIIF server, like its API,
     * rejects requests without AIC-User-Agent, so the caller passes the same header it used for
     * metadata. A non-success status throws [ArtworkHttpException] so the editor can show the
     * precise reason instead of a generic "image download failed".
     */
    fun download(context: Context, url: String, headers: Map<String, String> = emptyMap()): String? {
        val connection = ArtworkHttp.open(url, "GET")
        try {
            headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
            connection.setRequestProperty("Accept", "image/*")
            connection.setRequestProperty("User-Agent", "GarPulse/1.2 (public-domain artwork)")
            val code = runCatching { connection.responseCode }.getOrDefault(-1)
            if (code < 0 || code >= 400) {
                val snippet = runCatching {
                    connection.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.readText()?.take(180)
                }.getOrNull().orEmpty()
                throw ArtworkHttpException(code, runCatching { URL(url).host }.getOrDefault(url), snippet)
            }
            val stream = runCatching { connection.inputStream }.getOrNull() ?: return null
            val target = File(directory(context), "art_${UUID.randomUUID()}.jpg")
            stream.use { input ->
                FileOutputStream(target).use { out ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        total += read
                        // Guard against an endpoint returning something huge or an HTML page.
                        if (total > 24 * 1024 * 1024) return null
                    }
                }
            }
            // A valid image must decode to real bounds; otherwise delete and fail.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(target.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                runCatching { target.delete() }
                return null
            }
            // Decode with a sample size so even a huge original stays memory-safe, then rewrite
            // the cache file at a uniform resolution and quality.
            val sample = max(1, max(bounds.outWidth, bounds.outHeight) / MAX_STORED_EDGE)
            if (sample > 1) {
                val decoded = BitmapFactory.decodeFile(
                    target.absolutePath,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                )
                if (decoded == null) {
                    runCatching { target.delete() }
                    return null
                }
                val written = runCatching {
                    FileOutputStream(target).use { out ->
                        decoded.compress(Bitmap.CompressFormat.JPEG, 88, out)
                    }
                }.isSuccess
                if (!written) {
                    runCatching { target.delete() }
                    return null
                }
            }
            return target.absolutePath
        } finally {
            ArtworkHttp.release(connection)
        }
    }

    /** Removes one cached artwork; safe on a missing file. */
    fun delete(path: String?) {
        if (path.isNullOrBlank()) return
        runCatching { File(path).takeIf { it.exists() }?.delete() }
    }

    /**
     * Deletes artwork files no longer referenced by any placed widget. Called after a refresh
     * sweep so a daily-changing widget does not grow the app's private storage forever.
     */
    fun prune(context: Context, keep: Set<String>) {
        runCatching {
            directory(context).listFiles()?.forEach { file ->
                if (file.absolutePath !in keep) file.delete()
            }
        }
    }
}

/** An HTTP response the caller can explain to the user, instead of a generic failure. */
internal class ArtworkHttpException(
    val code: Int,
    val host: String,
    val body: String,
) : IOException("HTTP $code from $host")

/** Minimal HTTP helpers, mirroring [GarminPersonalApi]'s platform-only stack. */
internal object ArtworkHttp {
    // Live connections are tracked so a user pressing "stop" can abort a request that is blocked
    // in read(), instead of waiting out the 20s socket timeout.
    private val active = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<HttpURLConnection, Boolean>(),
    )

    fun open(url: String, method: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            active.add(this)
        }

    internal fun release(connection: HttpURLConnection) {
        active.remove(connection)
        runCatching { connection.disconnect() }
    }

    /** Forcefully disconnects every in-flight artwork request. Safe to call from the UI thread. */
    fun cancelAll() {
        active.toList().forEach { runCatching { it.disconnect() } }
        active.clear()
    }

    fun getText(url: String, headers: Map<String, String> = emptyMap()): String {
        val connection = open(url, "GET")
        try {
            headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
            connection.setRequestProperty("User-Agent", "GarPulse/1.2 (public-domain artwork)")
            connection.setRequestProperty("Accept", "application/json, text/plain, */*")
            val code = runCatching { connection.responseCode }.getOrDefault(-1)
            if (code < 0 || code >= 400) {
                val snippet = runCatching {
                    connection.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.readText()?.take(180)
                }.getOrNull().orEmpty()
                throw ArtworkHttpException(code, runCatching { URL(url).host }.getOrDefault(url), snippet)
            }
            val stream = connection.inputStream
            return stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } finally {
            release(connection)
        }
    }

    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")
}

/**
 * Fetches random public-domain paintings from museum Open Access APIs. No API key is required
 * for the three primary sources; Harvard and Smithsonian use a key the user supplies. All
 * network work runs on [Dispatchers.IO] and every failure is returned, never thrown, so one bad
 * source cannot break a widget refresh.
 */
class ArtworkRepository(private val context: Context) {

    /**
     * Localized reason for the most recent failure. The editor reads this to show a precise
     * message (e.g. "HTTP 403 / Cloudflare") instead of a generic "could not fetch".
     */
    @Volatile
    var lastError: String? = null
        private set

    /** Resolves one random artwork for [source], or null when the source cannot be reached. */
    suspend fun fetch(
        source: ArtworkSource,
        customUrl: String = "",
        apiKey: String = "",
    ): Artwork? = withContext(Dispatchers.IO) {
        lastError = null
        val outcome = runCatching {
            when (source) {
                ArtworkSource.NONE -> null
                ArtworkSource.CHICAGO -> fromChicago()
                ArtworkSource.MET -> fromMet()
                ArtworkSource.CLEVELAND -> fromCleveland()
                ArtworkSource.HARVARD -> fromHarvard(apiKey)
                ArtworkSource.SMITHSONIAN -> fromSmithsonian(apiKey)
                ArtworkSource.CUSTOM -> fromCustom(customUrl)
            }
        }
        val artwork = outcome.getOrNull()
        val error = outcome.exceptionOrNull()
        when {
            error is kotlinx.coroutines.CancellationException -> Unit
            error != null -> lastError = describeError(error, source)
            artwork == null -> lastError = describeEmpty(source)
        }
        // runCatching swallows CancellationException; rethrow it so a "stop" actually ends
        // the retry loop instead of being treated as one more failed source.
        ensureActive()
        artwork
    }

    /**
     * Resolves a source, downloads its image, and prefers a landscape composition. If every
     * attempt returns a portrait, the last portrait is kept as a fallback instead of leaving the
     * widget blank — the renderer fits the whole painting with a blurred backdrop in that case.
     * Returns the local path plus resolved metadata, or null when nothing could be fetched.
     */
    suspend fun fetchLandscape(
        source: ArtworkSource,
        customUrl: String = "",
        apiKey: String = "",
        attempts: Int = 4,
    ): Pair<String, Artwork>? = withContext(Dispatchers.IO) {
        var portraitFallback: Pair<String, Artwork>? = null
        repeat(attempts) {
            ensureActive()
            val artwork = fetch(source, customUrl, apiKey) ?: return@repeat
            ensureActive()
            // The IIIF host is behind the same bot check as the metadata API for Chicago, so the
            // header has to travel with the image request too; other sources need no extra fields.
            val imageHeaders = if (source == ArtworkSource.CHICAGO) {
                mapOf("AIC-User-Agent" to "GarPulse (public-domain artwork)")
            } else emptyMap()
            val path = runCatching { ArtworkStore.download(context, artwork.imageUrl, imageHeaders) }
                .getOrElse { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    lastError = describeError(e, source)
                    null
                }
            if (path == null) {
                if (lastError == null) {
                    lastError = context.getString(R.string.art_error_image, artwork.sourceLabel)
                }
                return@repeat
            }
            ensureActive()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth >= bounds.outHeight) {
                portraitFallback?.first?.let { old -> ArtworkStore.delete(old) }
                return@withContext path to artwork
            }
            // Retain only the newest portrait; earlier ones are discarded so a long run of
            // portrait-only results cannot pile up cached files.
            portraitFallback?.first?.let { old -> ArtworkStore.delete(old) }
            portraitFallback = path to artwork
        }
        portraitFallback
    }

    // ---- Chicago Art Institute (no key) -------------------------------------------------
    // Search returns image ids; IIIF serves any width, so request a landscape-friendly 1686px.
    private fun fromChicago(): Artwork? {
        val url = "https://api.artic.edu/api/v1/artworks/search" +
            "?q=${ArtworkHttp.encode("painting")}" +
            "&query[term][is_public_domain]=true" +
            "&fields=id,title,artist_display,date_display,image_id" +
            "&limit=100"
        val body = ArtworkHttp.getText(url, mapOf("AIC-User-Agent" to "GarPulse (public-domain artwork)"))
        val data = JSONObject(body).optJSONArray("data") ?: return null
        val candidates = (0 until data.length()).mapNotNull { i ->
            data.optJSONObject(i)?.takeIf { it.optString("image_id", "").isNotBlank() }
        }
        val item = candidates.randomOrNull() ?: return null
        return Artwork(
            title = clean(item.optString("title")),
            artist = clean(item.optString("artist_display").split('\n').firstOrNull().orEmpty()),
            imageUrl = "https://www.artic.edu/iiif/2/${item.optString("image_id")}/full/1686,/0/default.jpg",
            sourceLabel = "Art Institute",
            year = clean(item.optString("date_display")),
            sourceUrl = "https://www.artic.edu/artworks/${item.optInt("id")}".takeIf { item.optInt("id") > 0 }.orEmpty(),
        )
    }

    // ---- The Met (no key) ----------------------------------------------------------------
    // Search gives object ids; the detail endpoint gives the primary image and metadata.
    private fun fromMet(): Artwork? {
        // v1/search was retired on 2026-10-01; v1.1 is Elastic-backed and paginated.
        val search = "https://collectionapi.metmuseum.org/public/collection/v1.1/search" +
            "?hasImages=true&isHighlight=true&q=${ArtworkHttp.encode("painting")}&limit=50"
        val ids = JSONObject(ArtworkHttp.getText(search)).optJSONArray("objectIDs") ?: return null
        val list = (0 until ids.length()).mapNotNull { ids.optInt(it, 0).takeIf { n -> n > 0 } }
        val id = list.randomOrNull() ?: return null
        val detail = JSONObject(
            ArtworkHttp.getText("https://collectionapi.metmuseum.org/public/collection/v1/objects/$id"),
        )
        val image = detail.optString("primaryImage", "")
        if (image.isBlank()) return null
        return Artwork(
            title = clean(detail.optString("title")),
            artist = clean(detail.optString("artistDisplayName")),
            imageUrl = image,
            sourceLabel = "The Met",
            year = clean(detail.optString("objectDate")),
            sourceUrl = detail.optString("objectURL", ""),
        )
    }

    // ---- Cleveland (no key) --------------------------------------------------------------
    // A random skip over the CC0 painting subset resolves in a single request.
    private fun fromCleveland(): Artwork? {
        val count = JSONObject(
            ArtworkHttp.getText("https://openaccess-api.clevelandart.org/api/artworks/?has_image=1&cc0=1&type=Painting&limit=1"),
        ).optJSONObject("info")?.optInt("total", 0) ?: 0
        if (count <= 1) return null
        val skip = Random.nextInt(count)
        val body = ArtworkHttp.getText(
            "https://openaccess-api.clevelandart.org/api/artworks/" +
                "?has_image=1&cc0=1&type=Painting&limit=1&skip=$skip",
        )
        val item = JSONObject(body).optJSONArray("data")?.optJSONObject(0) ?: return null
        val images = item.optJSONObject("images")
        val imageUrl = images?.optJSONObject("print")?.optString("url", "").takeUnless { it.isNullOrBlank() }
            ?: images?.optJSONObject("web")?.optString("url", "").orEmpty()
        if (imageUrl.isBlank()) return null
        return Artwork(
            title = clean(item.optString("title")),
            artist = clean(item.optJSONArray("creators")?.let { creators ->
                (0 until creators.length()).joinToString(", ") { i ->
                    creators.optJSONObject(i)?.optString("description", "").orEmpty()
                }
            }.orEmpty()),
            imageUrl = imageUrl,
            sourceLabel = "Cleveland",
            year = clean(item.optString("creation_date")),
            description = clean(item.optString("description"), 500),
            sourceUrl = item.optString("url", ""),
        )
    }

    // ---- Harvard (free key) --------------------------------------------------------------
    private fun fromHarvard(apiKey: String): Artwork? {
        if (apiKey.isBlank()) return null
        val body = ArtworkHttp.getText(
            "https://api.harvardartmuseums.org/object" +
                "?apikey=${ArtworkHttp.encode(apiKey)}" +
                "&classification=Paintings&hasimage=1&sort=random&size=1",
        )
        val record = JSONObject(body).optJSONArray("records")?.optJSONObject(0) ?: return null
        val imageUrl = record.optString("primaryimageurl", "")
        if (imageUrl.isBlank()) return null
        return Artwork(
            title = clean(record.optString("title")),
            artist = clean(record.optJSONArray("people")?.let { people ->
                (0 until people.length()).joinToString(", ") { i ->
                    people.optJSONObject(i)?.optString("displayName", "").orEmpty()
                }
            }.orEmpty()),
            imageUrl = imageUrl,
            sourceLabel = "Harvard",
            year = clean(record.optString("date")),
            description = clean(record.optString("description"), 500),
        )
    }

    // ---- Smithsonian (free api.data.gov key) ---------------------------------------------
    private fun fromSmithsonian(apiKey: String): Artwork? {
        if (apiKey.isBlank()) return null
        val search = "https://api.si.edu/openaccess/api/v1.0/search" +
            "?api_key=${ArtworkHttp.encode(apiKey)}" +
            "&q=${ArtworkHttp.encode("painting")}" +
            "&rows=50"
        val rows = JSONObject(ArtworkHttp.getText(search))
            .optJSONObject("response")?.optJSONObject("rows") ?: return null
        val keys = (0 until rows.length()).mapNotNull { rows.names()?.optString(it) }
        val content = keys.randomOrNull()?.let { rows.optJSONObject(it) } ?: return null
        val images = content.optJSONArray("content")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i) }
        }.orEmpty()
        val imageUrl = images.firstOrNull {
            it.optString("type", "").equals("image", ignoreCase = true) &&
                it.optString("url", "").isNotBlank()
        }?.optString("url", "").orEmpty()
        if (imageUrl.isBlank()) return null
        return Artwork(
            title = clean(content.optString("title")),
            artist = clean(content.optString("creator")),
            imageUrl = imageUrl,
            sourceLabel = "Smithsonian",
            year = firstString(content, "date", "year").orEmpty(),
            description = firstString(content, "description", "desc").orEmpty(),
        )
    }

    // ---- Custom endpoint ------------------------------------------------------------------
    // Accepts either a direct image URL or a JSON response. For JSON, the first string found
    // under the common image/url keys is used; title/artist are read the same way.
    private fun fromCustom(rawUrl: String): Artwork? {
        val url = rawUrl.trim()
        if (url.isBlank()) return null
        val body = ArtworkHttp.getText(url)
        val trimmed = body.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val obj = if (trimmed.startsWith("{")) JSONObject(trimmed)
            else JSONObject().put("items", JSONArray(trimmed))
            val imageUrl = firstString(obj, "imageUrl", "image_url", "url", "image", "primaryImage")
                ?: firstString(obj.optJSONArray("data"), "imageUrl", "image_url", "url", "image")
                ?: return null
            return Artwork(
                title = firstString(obj, "title", "name").orEmpty(),
                artist = firstString(obj, "artist", "artistDisplayName", "author").orEmpty(),
                imageUrl = imageUrl,
                sourceLabel = "Custom",
                year = firstString(obj, "year", "date").orEmpty(),
                description = firstString(obj, "description", "desc").orEmpty(),
                sourceUrl = firstString(obj, "sourceUrl", "source_url").orEmpty(),
            )
        }
        return Artwork(title = "", artist = "", imageUrl = url, sourceLabel = "Custom")
    }

    private fun firstString(value: Any?, vararg keys: String): String? {
        val obj = when (value) {
            is JSONObject -> value
            is JSONArray -> (0 until value.length()).firstOrNull { value.optJSONObject(it) != null }
                ?.let { value.optJSONObject(it) } ?: return null
            else -> return null
        }
        return keys.firstNotNullOfOrNull { key ->
            obj.optString(key, "").takeIf { it.isNotBlank() }
        }
    }

    private fun clean(raw: String, limit: Int = 160): String =
        raw.replace(Regex("<[^>]*>"), "").replace(Regex("\\s+"), " ").trim().take(limit)

    private fun sourceLabel(source: ArtworkSource): String = context.getString(
        when (source) {
            ArtworkSource.NONE -> R.string.art_source_none
            ArtworkSource.CHICAGO -> R.string.art_source_chicago
            ArtworkSource.MET -> R.string.art_source_met
            ArtworkSource.CLEVELAND -> R.string.art_source_cleveland
            ArtworkSource.HARVARD -> R.string.art_source_harvard
            ArtworkSource.SMITHSONIAN -> R.string.art_source_smithsonian
            ArtworkSource.CUSTOM -> R.string.art_source_custom
        },
    )

    /** Turns a low-level failure into a short, localized reason for the editor. */
    private fun describeError(error: Throwable, source: ArtworkSource): String {
        val label = sourceLabel(source)
        return when (error) {
            is ArtworkHttpException -> when {
                error.code == 403 && (
                    error.body.contains("cloudflare", ignoreCase = true) ||
                        error.body.contains("just a moment", ignoreCase = true)
                    ) -> context.getString(R.string.art_error_cloudflare, label)
                error.code == 403 || error.code == 401 ->
                    context.getString(R.string.art_error_auth, label, error.code)
                error.code == 410 -> context.getString(R.string.art_error_retired, label)
                error.code < 0 -> context.getString(R.string.art_error_network, label)
                else -> context.getString(R.string.art_error_http, label, error.code)
            }
            is JSONException -> context.getString(R.string.art_error_format, label)
            is SocketTimeoutException, is UnknownHostException, is IOException ->
                context.getString(R.string.art_error_network, label)
            else -> context.getString(R.string.art_error_unknown, label, error.message.orEmpty())
        }
    }

    /** Explains a successful HTTP call that yielded no usable painting. */
    private fun describeEmpty(source: ArtworkSource): String = when (source) {
        ArtworkSource.HARVARD, ArtworkSource.SMITHSONIAN -> context.getString(R.string.art_error_no_key)
        ArtworkSource.CUSTOM -> context.getString(R.string.art_error_custom)
        else -> context.getString(R.string.art_error_empty, sourceLabel(source))
    }
}
