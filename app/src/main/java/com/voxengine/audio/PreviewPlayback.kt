package com.voxengine.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Static tracks can still report PLAYING after the last sample. Ignore paused time. */
internal suspend fun awaitPreviewEnd(
    frames: Int,
    position: () -> Int,
    state: () -> Int,
) {
    var last = 0
    var idleMs = 0
    while (true) {
        val head = position()
        if (head >= frames) return
        when (state()) {
            AudioTrack.PLAYSTATE_STOPPED -> return
            AudioTrack.PLAYSTATE_PAUSED -> idleMs = 0
            else -> {
                idleMs = if (head > last) 0 else idleMs + 50
                check(idleMs < 5000) { "试听播放无响应" }
            }
        }
        last = head
        delay(50)
    }
}

internal suspend fun playPreview(
    wavData: ByteArray,
    speed: Float = 1f,
    paused: () -> Boolean = { false },
) = withContext(Dispatchers.IO) {
    val wav = AudioUtils.parseWav(wavData)
    val channelConfig = when (wav.channelCount) {
        1 -> AudioFormat.CHANNEL_OUT_MONO
        2 -> AudioFormat.CHANNEL_OUT_STEREO
        else -> error("不支持的 WAV 声道数: ${wav.channelCount}")
    }
    val encoding = when (wav.bitsPerSample) {
        8 -> AudioFormat.ENCODING_PCM_8BIT
        16 -> AudioFormat.ENCODING_PCM_16BIT
        else -> error("不支持的 WAV 位深: ${wav.bitsPerSample}")
    }
    val bytesPerFrame = wav.channelCount * wav.bitsPerSample / 8
    val pcm = wav.pcmData
    require(pcm.isNotEmpty() && pcm.size % bytesPerFrame == 0) { "试听音频为空或不完整" }
    val track = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        .setAudioFormat(
            AudioFormat.Builder()
                .setSampleRate(wav.sampleRate)
                .setChannelMask(channelConfig)
                .setEncoding(encoding)
                .build()
        )
        .setBufferSizeInBytes(pcm.size)
        .setTransferMode(AudioTrack.MODE_STATIC)
        .build()
    try {
        check(track.write(pcm, 0, pcm.size) == pcm.size) { "试听音频写入失败" }
        currentCoroutineContext().ensureActive()
        if (speed > 0f && speed != 1f) {
            runCatching { track.playbackParams = track.playbackParams.setSpeed(speed) }
        }
        track.play()
        awaitPreviewEnd(pcm.size / bytesPerFrame, track::getPlaybackHeadPosition) {
            val state = track.playState
            val pause = paused()
            if (state == AudioTrack.PLAYSTATE_PLAYING && pause) track.pause()
            if (state == AudioTrack.PLAYSTATE_PAUSED && !pause) track.play()
            track.playState
        }
    } finally {
        runCatching { track.stop() }
        track.release()
    }
}
