package com.voxengine.engine.mimo

import android.util.Base64
import android.util.Log
import com.google.gson.Gson
import com.voxengine.engine.mimo.model.TTSResponse
import com.voxengine.util.LogManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

class MiMoTTSClient(
    private var baseUrl: String = "https://api.xiaomimimo.com",
    private var apiKey: String = "",
    private var userAgent: String = "openclaw/unknown"
) {
    private val gson = Gson()
    private var client = buildClient(userAgent)

    private fun buildClient(ua: String) = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request().newBuilder()
                .header("User-Agent", ua)
                .build()
            chain.proceed(request)
        }
        .build()

    fun updateConfig(baseUrl: String, apiKey: String, userAgent: String? = null) {
        this.baseUrl = baseUrl.trimEnd('/')
        this.apiKey = apiKey
        if (userAgent != null && userAgent != this.userAgent) {
            this.userAgent = userAgent
            this.client = buildClient(userAgent)
        }
    }

    suspend fun synthesize(
        text: String,
        voice: String,
        model: String = MODEL_PRESET,
        style: String? = null,
        optimizeTextPreview: Boolean = false,
        temperature: Float? = null,
        context: String? = null
    ): SynthesisResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val request = MiMoRequestFactory.build(
            text = text,
            voice = voice,
            model = model,
            style = style,
            optimizeTextPreview = optimizeTextPreview,
            temperature = temperature,
            context = context
        )

        val json = gson.toJson(request)
        val styleInfo = style?.takeIf { it != "无" }?.let { " style=$it" }.orEmpty()
        Log.d(TAG, "Request model=$model voice=$voice textLength=${text.length}$styleInfo")
        LogManager.appendLog("D", TAG, "Request model=$model voice=$voice textLength=${text.length}$styleInfo")

        val httpRequest = Request.Builder()
            .url("$baseUrl/v1/chat/completions")
            .addHeader("api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(json.toRequestBody("application/json".toMediaType()))
            .build()

        val ttsResponse = requestAudio(client.newCall(httpRequest))
        val audioBase64 = ttsResponse.choices.firstOrNull()?.message?.audio?.data
            ?: throw Exception("No audio data in response")

        val audioBytes = Base64.decode(audioBase64, Base64.DEFAULT)
        val elapsed = System.currentTimeMillis() - startTime

        SynthesisResult(
            audioData = audioBytes,
            format = "wav",
            elapsedMs = elapsed
        )
    }

    private suspend fun requestAudio(call: Call): TTSResponse = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching { response.use(::parseAudio) })
            }
        })
    }

    private fun parseAudio(response: Response): TTSResponse {
        val responseBody = response.body ?: throw Exception("Empty response")
        if (!response.isSuccessful) {
            val message = "API error ${response.code}: ${responseBody.string()}"
            // 429 限流与 5xx 服务端错误是瞬时的，抛 IOException 让 RetryPolicy 退避重试；
            // 其余 4xx（鉴权/参数错误）不可重试，抛普通异常避免空转。
            if (response.code == 429 || response.code in 500..599) throw IOException(message)
            throw Exception(message)
        }
        // 成功分支流式解析：响应 JSON 内嵌 base64 音频，先 string() 会平白多一份完整拷贝
        return gson.fromJson(responseBody.charStream(), TTSResponse::class.java)
            ?: throw Exception("Empty response")
    }

    data class SynthesisResult(
        val audioData: ByteArray,
        val format: String,
        val elapsedMs: Long
    )

    data class VoiceInfo(
        val id: String,
        val name: String,
        val description: String,
        val model: String
    )

    companion object {
        private const val TAG = "MiMoTTSClient"
        const val MODEL_PRESET = "mimo-v2.5-tts"
        const val MODEL_CLONE = "mimo-v2.5-tts-voiceclone"
        const val MODEL_DESIGN = "mimo-v2.5-tts-voicedesign"

        val PRESET_VOICES = listOf(
            VoiceInfo("冰糖", "冰糖", "甜美可爱女声", MODEL_PRESET),
            VoiceInfo("茉莉", "茉莉", "温柔知性女声", MODEL_PRESET),
            VoiceInfo("苏打", "苏打", "活力阳光男声", MODEL_PRESET),
            VoiceInfo("白桦", "白桦", "沉稳磁性男声", MODEL_PRESET),
            VoiceInfo("Mia", "Mia", "英文女声", MODEL_PRESET),
            VoiceInfo("Chloe", "Chloe", "英文女声", MODEL_PRESET),
            VoiceInfo("Milo", "Milo", "英文男声", MODEL_PRESET),
            VoiceInfo("Dean", "Dean", "英文男声", MODEL_PRESET)
        )

        /**
         * 预设音色的性别/年龄段元数据（按 name 索引）。预设音色不入库，故用静态目录补元数据，
         * 供分组展示与分角色路由使用。MiMo 上线新预设时这里补一条即可，缺失则视为"未分类"。
         * 值为 [com.voxengine.engine.VoiceGender] / [com.voxengine.engine.VoiceAgeGroup] 常量。
         */
        val PRESET_VOICE_META: Map<String, Pair<String, String>> = mapOf(
            "冰糖" to (com.voxengine.engine.VoiceGender.FEMALE to com.voxengine.engine.VoiceAgeGroup.YOUNG),
            "茉莉" to (com.voxengine.engine.VoiceGender.FEMALE to com.voxengine.engine.VoiceAgeGroup.MIDDLE),
            "苏打" to (com.voxengine.engine.VoiceGender.MALE to com.voxengine.engine.VoiceAgeGroup.YOUNG),
            "白桦" to (com.voxengine.engine.VoiceGender.MALE to com.voxengine.engine.VoiceAgeGroup.MIDDLE),
            "Mia" to (com.voxengine.engine.VoiceGender.FEMALE to com.voxengine.engine.VoiceAgeGroup.YOUNG),
            "Chloe" to (com.voxengine.engine.VoiceGender.FEMALE to com.voxengine.engine.VoiceAgeGroup.YOUNG),
            "Milo" to (com.voxengine.engine.VoiceGender.MALE to com.voxengine.engine.VoiceAgeGroup.YOUNG),
            "Dean" to (com.voxengine.engine.VoiceGender.MALE to com.voxengine.engine.VoiceAgeGroup.MIDDLE)
        )
    }
}
