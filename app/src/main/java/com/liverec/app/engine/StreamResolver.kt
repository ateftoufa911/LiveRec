package com.liverec.app.engine

import android.content.Context
import android.net.Uri
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

object StreamResolver {

    data class ResolvedStream(
        val title: String,
        val videoUrl: String,
        val audioUrl: String?,
        val headers: Map<String, String>
    )

    suspend fun resolveLiveStream(
        context: Context,
        rawUrl: String,
        maxHeight: Int
    ): ResolvedStream = withContext(Dispatchers.IO) {
        EngineManager.ensureInitialized(context)
        val url = normalizeUrl(rawUrl)

        if (isDirectStreamProtocolOrExt(url)) {
            val host = Uri.parse(url).host?.removePrefix("www.") ?: "stream"
            return@withContext ResolvedStream(
                title = host,
                videoUrl = url,
                audioUrl = null,
                headers = emptyMap()
            )
        }

        // Résolution via yt-dlp pour YouTube Live, Twitch, TikTok Live, Kick, pages web, etc.
        val request = YoutubeDLRequest(url).apply {
            addOption("--no-playlist")
            addOption("--dump-single-json")
            addOption("--no-warnings")
            if (maxHeight > 0) {
                addOption("-f", "bv*[height<=$maxHeight]+ba/b[height<=$maxHeight]/bv*+ba/b")
            } else {
                addOption("-f", "bv*+ba/b")
            }
        }

        val response = YoutubeDL.getInstance().execute(request)
        val rawOut = response.out.trim()
        val jsonStart = rawOut.indexOf('{')
        if (jsonStart < 0) {
            throw IllegalStateException("Impossible d'extraire le flux du live.")
        }

        val root = JSONObject(rawOut.substring(jsonStart))
        val title = root.optString("title")
            .ifBlank { root.optString("uploader") }
            .ifBlank { Uri.parse(url).host ?: "LiveStream" }

        val headers = LinkedHashMap<String, String>()
        root.optJSONObject("http_headers")?.let { hdrObj ->
            val keys = hdrObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = hdrObj.optString(k)
                if (v.isNotBlank()) headers[k] = v
            }
        }

        val reqFormats = root.optJSONArray("requested_formats")
        if (reqFormats != null && reqFormats.length() >= 2) {
            val vUrl = reqFormats.optJSONObject(0)?.optString("url").orEmpty()
            val aUrl = reqFormats.optJSONObject(1)?.optString("url").orEmpty()
            if (vUrl.isNotBlank() && aUrl.isNotBlank()) {
                return@withContext ResolvedStream(
                    title = title,
                    videoUrl = vUrl,
                    audioUrl = aUrl,
                    headers = headers
                )
            }
        }

        val directUrl = root.optString("manifest_url")
            .ifBlank { root.optString("url") }
            .ifBlank {
                throw IllegalStateException("Aucune URL de flux vidéo trouvée dans la réponse yt-dlp.")
            }

        ResolvedStream(
            title = title,
            videoUrl = directUrl,
            audioUrl = null,
            headers = headers
        )
    }

    private fun isDirectStreamProtocolOrExt(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.startsWith("rtmp://") ||
            lower.startsWith("rtmps://") ||
            lower.startsWith("rtsp://") ||
            lower.startsWith("srt://") ||
            lower.startsWith("udp://")
        ) {
            return true
        }
        val path = lower.substringBefore('?')
        return path.endsWith(".m3u8") ||
            path.endsWith(".mpd") ||
            path.endsWith(".flv") ||
            path.endsWith(".ts")
    }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.contains("://")) trimmed else "https://$trimmed"
    }
}
