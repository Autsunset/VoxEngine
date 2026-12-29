package com.voxengine.reader

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.Strictness
import com.voxengine.data.AttributionSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

internal class AttributionFailure(message: String, val stopBatch: Boolean = false) : Exception(message)

internal object AttributionClient {
    private val gson = GsonBuilder().setStrictness(Strictness.STRICT).create()
    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(90, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .build()
    }

    fun endpoint(base: String): String? {
        val url = base.trim().toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query != null || url.fragment != null) return null
        val root = url.toString().trimEnd('/')
        return when {
            root.endsWith("/chat/completions") -> root
            url.encodedPath == "/" -> "$root/v1/chat/completions"
            else -> "$root/chat/completions"
        }
    }

    suspend fun assign(
        config: AttributionSettings,
        key: String,
        prompt: AttributionPrompt,
        http: OkHttpClient = client,
    ): Map<Int, AiSpeaker> {
        val url = endpoint(config.baseUrl) ?: throw AttributionFailure("请检查 HTTPS 接口地址", stopBatch = true)
        if (key.isBlank() || key.any { it.code !in 33..126 }) {
            throw AttributionFailure("请检查 AI API Key", stopBatch = true)
        }
        val body = gson.toJson(mapOf(
            "model" to config.model,
            "stream" to false,
            "messages" to listOf(
                mapOf("role" to "system", "content" to AttributionPrompt.instructions),
                mapOf("role" to "user", "content" to prompt.content),
            ),
        ))
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer $key")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        return retryOnce(prompt) { post(http.newCall(request)) }
    }

    internal suspend fun retryOnce(prompt: AttributionPrompt, send: suspend () -> String): Map<Int, AiSpeaker> {
        for (attempt in 0..1) {
            try {
                val reply = gson.fromJson(send(), JsonObject::class.java)
                val content = reply.getAsJsonArray("choices")[0].asJsonObject
                    .getAsJsonObject("message").getAsJsonPrimitive("content")
                require(content.isString)
                return AttributionJson.parse(content.asString, prompt.turns, prompt.candidates, prompt.groups)
            } catch (e: CancellationException) {
                throw e
            } catch (e: AttributionFailure) {
                throw e
            } catch (e: Exception) {
                if (attempt == 1) throw AttributionFailure(
                    if (e is IOException) "网络、超时或服务限流" else "AI 返回格式无效"
                )
                delay(1000)
            }
        }
        error("Unreachable")
    }

    private suspend fun post(call: Call): String = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use {
                        if (it.code == 429 || it.code in 500..599) throw IOException()
                        if (!it.isSuccessful) throw AttributionFailure("接口返回 HTTP ${it.code}，请检查配置", stopBatch = true)
                        val body = it.body ?: throw IOException()
                        if (body.source().request(2_000_001)) throw AttributionFailure("AI 响应过长")
                        body.string()
                    }
                }
                continuation.resumeWith(result)
            }
        })
    }
}
