package com.example.data

import android.util.Log
import com.example.BuildConfig
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import okhttp3.ConnectionSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Arrays
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

object CobaltClient {
    private const val TAG = "CobaltClient"

    private val DEFAULT_ENDPOINTS = listOf(
        "https://api.cobalt.tools",
        "https://cobalt.api.ryder.rip"
    )

    private val ENDPOINTS: List<String> by lazy {
        val customUrl = try { BuildConfig.COBALT_INSTANCE_URL } catch (_: Exception) { "" }
        if (customUrl.startsWith("http://") || customUrl.startsWith("https://")) {
            Log.d(TAG, "Using custom instance URL: $customUrl")
            listOf(customUrl)
        } else {
            DEFAULT_ENDPOINTS
        }
    }

    private val API_KEY: String by lazy {
        try {
            BuildConfig.COBALT_API_KEY
        } catch (_: Exception) { "" }
    }

    private val client: OkHttpClient by lazy {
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

    private val responseAdapter = moshi.adapter(CobaltResponse::class.java)

    @JsonClass(generateAdapter = false)
    data class CobaltError(
        val code: String? = null,
        val context: Map<String, Any>? = null
    )

    @JsonClass(generateAdapter = false)
    data class CobaltResponse(
        val status: String,
        val url: String? = null,
        val filename: String? = null,
        val text: String? = null,
        val error: CobaltError? = null
    ) {
        fun displayError(): String {
            error?.let {
                val code = it.code ?: ""
                return when {
                    code.contains("turnstile") -> "Servidor requer autenticação (Turnstile). Configure uma instância própria em .env (COBALT_INSTANCE_URL)."
                    code.contains("api-key") -> "Chave de API inválida. Verifique COBALT_API_KEY no .env."
                    code.contains("ratelimit") -> "Limite de requisições excedido. Aguarde."
                    code.contains("auth") -> "Servidor requer autenticação. Configure uma instância própria em .env (COBALT_INSTANCE_URL)."
                    code.contains("invalid") -> "URL inválida ou não suportada."
                    code.contains("timeout") -> "Tempo limite excedido."
                    else -> "Erro do servidor: $code"
                }
            }
            return text ?: "Erro desconhecido ao processar link."
        }
    }

    suspend fun resolveUrl(
        inputUrl: String,
        isAudioOnly: Boolean,
        format: String = "mp3",
        quality: String = "720"
    ): CobaltResponse = withContext(Dispatchers.IO) {
        val requestBodyMap = mutableMapOf(
            "url" to inputUrl,
            "downloadMode" to (if (isAudioOnly) "audio" else "auto"),
            "audioFormat" to format,
            "filenameStyle" to "basic"
        )
        if (!isAudioOnly) {
            requestBodyMap["videoQuality"] = quality
        }

        val requestJson = moshi.adapter(Map::class.java).toJson(requestBodyMap)
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val body = requestJson.toRequestBody(mediaType)

        var lastException: Exception? = null

        for (endpoint in ENDPOINTS) {
            try {
                Log.d(TAG, "Attempting to resolve URL on: $endpoint")
                val requestBuilder = Request.Builder()
                    .url(endpoint)
                    .post(body)
                    .addHeader("Accept", "application/json")
                    .addHeader("Content-Type", "application/json")

                if (API_KEY.isNotBlank()) {
                    requestBuilder.addHeader("Authorization", "Api-Key $API_KEY")
                }

                client.newCall(requestBuilder.build()).execute().use { response ->
                    val responseBodyString = response.body?.string()
                    Log.d(TAG, "Cobalt Response Code: ${response.code}, Body: $responseBodyString")

                    if (response.isSuccessful && responseBodyString != null) {
                        val resolved = responseAdapter.fromJson(responseBodyString)
                        if (resolved != null) {
                            if (resolved.status == "error") {
                                Log.e(TAG, "Cobalt returned error: ${resolved.displayError()}")
                                return@withContext resolved
                            }
                            if (resolved.url != null) {
                                return@withContext resolved
                            }
                        }
                    } else if (response.code == 400 || response.code == 422) {
                        if (responseBodyString != null) {
                            val resolved = responseAdapter.fromJson(responseBodyString)
                            if (resolved != null) return@withContext resolved
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Filed resolving with $endpoint: ${e.message}", e)
                lastException = e
            }
        }

        return@withContext CobaltResponse(
            status = "error",
            text = "Nenhum servidor Cobalt disponível. Configure sua própria instância em .env (COBALT_INSTANCE_URL). Erro: ${lastException?.localizedMessage ?: "Conexão perdida"}"
        )
    }
}
