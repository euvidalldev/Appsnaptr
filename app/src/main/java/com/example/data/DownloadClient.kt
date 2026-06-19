package com.example.data

import android.util.Log
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.UnsupportedEncodingException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Arrays
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

object DownloadClient {
    private const val TAG = "DownloadClient"

    private val YOUTUBE_PATTERN = Pattern.compile(
        "(?:youtube\\.com|youtu\\.be)/(?:watch\\?v=|embed/|v/|shorts/)?([a-zA-Z0-9_-]{11})"
    )

    private val PLAYER_RESPONSE_REGEX = Pattern.compile(
        "ytInitialPlayerResponse\\s*=\\s*(\\{.+?\\});"
    )

    internal data class PlayabilityStatus(
        val status: String? = null,
        val reason: String? = null
    )

    internal data class StreamingData(
        val expiresInSeconds: String? = null,
        val formats: List<Format>? = null,
        val adaptiveFormats: List<Format>? = null
    )

    internal data class Format(
        val itag: Int? = null,
        val url: String? = null,
        val mimeType: String? = null,
        val bitrate: Int? = null,
        val width: Int? = null,
        val height: Int? = null,
        val contentLength: String? = null,
        val quality: String? = null,
        val qualityLabel: String? = null,
        val audioQuality: String? = null,
        val audioSampleRate: String? = null,
        val audioChannels: Int? = null,
        val fps: Int? = null,
        val signatureCipher: String? = null
    )

    internal data class VideoDetails(
        val title: String? = null,
        val videoId: String? = null,
        val lengthSeconds: String? = null
    )

    internal data class PlayerResponse(
        val playabilityStatus: PlayabilityStatus? = null,
        val streamingData: StreamingData? = null,
        val videoDetails: VideoDetails? = null
    )

    data class ResolveResult(
        val status: String,
        val url: String? = null,
        val filename: String? = null,
        val text: String? = null
    )

    val unsafeClient: OkHttpClient by lazy {
        val trustManager = laxTrustManager()
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier { _, _ -> true }
            .connectionSpecs(Arrays.asList(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private fun laxTrustManager(): X509TrustManager {
        try {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            val defaultTm = tmf.trustManagers[0] as X509TrustManager
            return object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                    try { defaultTm.checkClientTrusted(chain, authType) } catch (_: Exception) {}
                }
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    try { defaultTm.checkServerTrusted(chain, authType) } catch (_: Exception) {}
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = defaultTm.acceptedIssuers
            }
        } catch (_: Exception) {
            return object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            }
        }
    }

    private val moshi = Moshi.Builder()
        .add(KotlinJsonAdapterFactory())
        .build()

    private val playerResponseAdapter = moshi.adapter(PlayerResponse::class.java)

    private fun extractVideoId(url: String): String? {
        val matcher = YOUTUBE_PATTERN.matcher(url)
        return if (matcher.find()) matcher.group(1) else null
    }

    private fun parseMimeType(mimeType: String?): String? {
        if (mimeType == null) return null
        return mimeType.substringBefore(";").trim()
    }

    private fun isAudioMimeType(mimeType: String?): Boolean =
        parseMimeType(mimeType)?.startsWith("audio/") == true

    private fun parseHeight(format: Format): Int {
        if (format.height != null) return format.height
        val label = format.qualityLabel ?: ""
        val match = Regex("(\\d+)").find(label)
        return match?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE
    }

    private fun resolveCipher(format: Format): String? {
        val cipher = format.signatureCipher ?: return format.url
        try {
            val params = cipher.split("&").mapNotNull { part ->
                val eq = part.indexOf("=")
                if (eq == -1) return@mapNotNull null
                URLDecoder.decode(part.substring(0, eq), "UTF-8") to
                    URLDecoder.decode(part.substring(eq + 1), "UTF-8")
            }.toMap()

            val baseUrl = params["url"] ?: return format.url
            val signature = params["s"] ?: return baseUrl
            val sp = params["sp"] ?: "sig"

            val separator = if (baseUrl.contains("?")) "&" else "?"
            return "$baseUrl$separator$sp=${URLEncoder.encode(signature, "UTF-8")}"
        } catch (e: UnsupportedEncodingException) {
            return format.url
        }
    }

    suspend fun resolveUrl(
        inputUrl: String,
        isAudioOnly: Boolean,
        format: String = "mp3",
        quality: String = "720"
    ): ResolveResult = withContext(Dispatchers.IO) {
        val videoId = extractVideoId(inputUrl)

        if (videoId != null) {
            resolveYouTube(videoId, isAudioOnly, quality)
        } else {
            CobaltClient.resolveUrl(inputUrl, isAudioOnly, format, quality).let {
                ResolveResult(it.status, it.url, it.filename, it.displayError())
            }
        }
    }

    private fun extractPlayerJson(html: String): String? {
        val regex = Regex("""ytInitialPlayerResponse\s*=\s*(\{.+?\});""", RegexOption.DOT_MATCHES_ALL)
        val match = regex.find(html)
        if (match != null) return match.groupValues[1]

        val marker = """window['ytInitialPlayerResponse']"""
        val idx = html.indexOf(marker)
        if (idx != -1) {
            val eq = html.indexOf('=', idx)
            if (eq != -1) {
                val jsonStart = html.indexOf('{', eq)
                if (jsonStart != -1) {
                    var depth = 0
                    var inString = false
                    var escaped = false
                    for (i in jsonStart until html.length) {
                        val c = html[i]
                        if (escaped) { escaped = false; continue }
                        when {
                            c == '\\' -> escaped = true
                            c == '"' && !escaped -> inString = !inString
                            !inString -> {
                                when (c) {
                                    '{' -> depth++
                                    '}' -> {
                                        depth--
                                        if (depth == 0) return html.substring(jsonStart, i + 1)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    private suspend fun resolveYouTube(
        videoId: String,
        isAudioOnly: Boolean,
        quality: String
    ): ResolveResult = withContext(Dispatchers.IO) {
        try {
            val watchUrl = "https://www.youtube.com/watch?v=$videoId"
            Log.d(TAG, "Fetching YouTube page: $watchUrl")

            val request = Request.Builder()
                .url(watchUrl)
                .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                .addHeader("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .addHeader("Accept-Language", "en-US,en;q=0.5")
                .build()

            unsafeClient.newCall(request).execute().use { response ->
                val body = response.body?.string()
                if (!response.isSuccessful || body == null) {
                    return@withContext ResolveResult(
                        status = "error",
                        text = "YouTube retornou HTTP ${response.code}"
                    )
                }

                val jsonStr = extractPlayerJson(body)
                if (jsonStr == null) {
                    return@withContext ResolveResult(
                        status = "error",
                        text = "Não foi possível extrair dados do player da página"
                    )
                }

                val player: PlayerResponse? = playerResponseAdapter.fromJson(jsonStr)
                if (player == null) {
                    return@withContext ResolveResult(
                        status = "error",
                        text = "Erro ao interpretar resposta do player"
                    )
                }

                val playabilityStatus = player.playabilityStatus
                if (playabilityStatus?.status != "OK") {
                    return@withContext ResolveResult(
                        status = "error",
                        text = playabilityStatus?.reason ?: "Vídeo não disponível (status: ${playabilityStatus?.status ?: "desconhecido"})"
                    )
                }

                val streamingData = player.streamingData
                if (streamingData == null) {
                    return@withContext ResolveResult(
                        status = "error",
                        text = "Streaming data não disponível para este vídeo"
                    )
                }

                val title = player.videoDetails?.title ?: "video_$videoId"
                val safeTitle = title.replace(Regex("[\\\\/:*?\"<>|]"), "_")

                if (isAudioOnly) {
                    val audioStream = streamingData.adaptiveFormats
                        ?.filter { isAudioMimeType(it.mimeType) }
                        ?.maxByOrNull { it.bitrate ?: 0 }
                    val audioUrl = audioStream?.let { resolveCipher(it) }
                        ?: streamingData.formats?.firstOrNull()?.let { resolveCipher(it) }

                    if (audioUrl != null) {
                        return@withContext ResolveResult(
                            status = "success",
                            url = audioUrl,
                            filename = "$safeTitle.mp3"
                        )
                    }
                    return@withContext ResolveResult(
                        status = "error",
                        text = "Nenhum formato de áudio encontrado"
                    )
                }

                val desiredHeight = quality.toIntOrNull() ?: 720
                val videoFormat = streamingData.formats
                    ?.filter { !isAudioMimeType(it.mimeType) }
                    ?.minByOrNull {
                        val h = parseHeight(it)
                        kotlin.math.abs(h - desiredHeight)
                    }
                val videoUrl = videoFormat?.let { resolveCipher(it) }
                    ?: streamingData.formats?.firstOrNull()?.let { resolveCipher(it) }

                if (videoUrl != null) {
                    return@withContext ResolveResult(
                        status = "success",
                        url = videoUrl,
                        filename = "$safeTitle.mp4"
                    )
                }
                return@withContext ResolveResult(
                    status = "error",
                    text = "Nenhum formato de vídeo encontrado"
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "YouTube scrape failed: ${e.message}", e)
            ResolveResult(
                status = "error",
                text = "Falha ao obter dados do vídeo. ${e.message}"
            )
        }
    }
}
