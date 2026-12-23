package com.voxengine.ui.screens

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.voxengine.data.AppDatabase
import com.voxengine.data.SettingsRepository
import com.voxengine.data.VoiceEntity
import com.voxengine.data.VoiceListItem
import com.voxengine.engine.EngineRegistry
import com.voxengine.engine.VoiceInfo
import com.voxengine.engine.mimo.MiMoTTSClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * VoiceManageScreen 的状态层：把音色列表加载、预览合成/播放、增删改副作用从 composable 移出。
 * 导入/导出涉及 ActivityResult launcher + ContentResolver + Toast，仍由 composable 驱动；
 * 录音（AudioRecord）生命周期紧耦合对话框状态，也留在 CloneVoiceDialog 内。
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class VoiceManageViewModel(app: Application) : AndroidViewModel(app) {
    private val settings = SettingsRepository(app)
    private val db = AppDatabase.getDatabase(app)

    val currentEngineId: StateFlow<String> =
        settings.currentEngine.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "mimo")

    val books = db.readerBookDao().getAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun bookVoices(uri: String) = settings.bookVoices(uri).flowOn(Dispatchers.Default)

    fun setMembership(uri: String, id: Long, include: Boolean) {
        viewModelScope.launch { settings.setBookVoices(uri, setOf(id), include) }
    }

    val voices: StateFlow<List<VoiceListItem>> = settings.currentEngine
        .distinctUntilChanged()
        .flatMapLatest { engineId -> db.voiceDao().getVoiceItemsByEngine(engineId) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val presetVoices: StateFlow<List<VoiceInfo>> = currentEngineId
        .map { engineId ->
            EngineRegistry.get(engineId)?.getVoices().orEmpty()
                .filter { it.type == com.voxengine.engine.VoiceType.PRESET }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val supportsClone: StateFlow<Boolean> = currentEngineId
        .map { EngineRegistry.get(it)?.supportsVoiceClone ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val supportsDesign: StateFlow<Boolean> = currentEngineId
        .map { EngineRegistry.get(it)?.supportsVoiceDesign ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _previewingVoice = MutableStateFlow<String?>(null)
    val previewingVoice: StateFlow<String?> = _previewingVoice.asStateFlow()
    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    fun previewVoice(voiceName: String, text: String) {
        if (_isPlaying.value) return
        viewModelScope.launch {
            _previewingVoice.value = voiceName
            _isPlaying.value = true
            try {
                val engine = EngineRegistry.getActive(currentEngineId.value)
                val result = withContext(Dispatchers.IO) { engine.synthesize(text, voiceName) }
                playAudio(result.audioData)
            } catch (_: Exception) {
                // 预览失败静默，避免打断列表浏览
            } finally {
                _isPlaying.value = false
                _previewingVoice.value = null
            }
        }
    }

    fun saveCloneVoice(name: String, description: String, audioBase64: String, bookUri: String?) {
        viewModelScope.launch {
            // 只写 voiceParam，不再冗余写 audioBase64：
            // 双份 base64 会让 SELECT * 轻易超过 CursorWindow ~2MB，导致删/改闪退。
            val id = db.voiceDao().insert(
                VoiceEntity(
                    name = name,
                    type = "clone",
                    model = MiMoTTSClient.MODEL_CLONE,
                    voiceParam = "data:audio/wav;base64,$audioBase64",
                    description = description,
                    audioBase64 = null,
                    engineId = currentEngineId.value
                )
            )
            if (bookUri != null) settings.setBookVoices(bookUri, setOf(id), true)
            (EngineRegistry.get("mimo") as? com.voxengine.engine.mimo.MiMoEngine)?.invalidateVoiceCache(name)
        }
    }

    fun saveDesignVoice(name: String, description: String, bookUri: String?) {
        viewModelScope.launch {
            val id = db.voiceDao().insert(
                VoiceEntity(
                    name = name,
                    type = "design",
                    model = MiMoTTSClient.MODEL_DESIGN,
                    voiceParam = description,
                    description = description,
                    engineId = currentEngineId.value
                )
            )
            if (bookUri != null) settings.setBookVoices(bookUri, setOf(id), true)
            (EngineRegistry.get("mimo") as? com.voxengine.engine.mimo.MiMoEngine)?.invalidateVoiceCache(name)
        }
    }

    fun saveVoiceMeta(voice: VoiceListItem, gender: String?, ageGroup: String?, tags: String) {
        viewModelScope.launch {
            // 只 UPDATE 元数据列，绝不 getVoiceById 拉整行 base64（会 CursorWindow 闪退）
            db.voiceDao().updateVoiceMeta(voice.id, gender, ageGroup, tags)
        }
    }

    fun deleteVoice(id: Long) {
        viewModelScope.launch {
            // 只取 name 做缓存失效；deleteById 不读行内容，可安全删掉「大 base64 克隆失败」的音色
            val name = db.voiceDao().getVoiceNameById(id)
            db.voiceDao().deleteById(id)
            (EngineRegistry.get("mimo") as? com.voxengine.engine.mimo.MiMoEngine)
                ?.invalidateVoiceCache(name)
        }
    }

    /**
     * 导出全部音色（供 composable 序列化后写入 launcher 返回的 Uri）。
     * 逐条按 id 加载，且不读 audioBase64，避免 CursorWindow 闪退。
     */
    suspend fun voicesForExport(ids: List<Long>?): List<VoiceEntity> = withContext(Dispatchers.IO) {
        (ids ?: db.voiceDao().getAllVoiceIds()).mapNotNull { id ->
            db.voiceDao().getVoiceForExportById(id)?.toEntity()
        }
    }

    /** 导入音色列表：跳过已存在（同 engineId+name），返回新增数量。 */
    suspend fun importVoices(voices: List<VoiceEntity>, bookUri: String?): Int = withContext(Dispatchers.IO) {
        var count = 0
        val ids = mutableSetOf<Long>()
        for (voice in voices) {
            val existing = db.voiceDao().findId(voice.engineId, voice.name)
            val id = existing ?: run {
                // 丢掉冗余 audioBase64，只保留 voiceParam
                val inserted = db.voiceDao().insert(voice.copy(id = 0, audioBase64 = null))
                (EngineRegistry.get("mimo") as? com.voxengine.engine.mimo.MiMoEngine)
                    ?.invalidateVoiceCache(voice.name)
                count++
                inserted
            }
            ids += id
        }
        if (bookUri != null) settings.setBookVoices(bookUri, ids, true)
        count
    }

    private suspend fun playAudio(wavData: ByteArray) = withContext(Dispatchers.IO) {
        val wav = com.voxengine.audio.AudioUtils.parseWav(wavData)
        val sampleRate = wav.sampleRate
        val channelCount = wav.channelCount
        val bitsPerSample = wav.bitsPerSample
        val pcmData = wav.pcmData

        val channelConfig = when (channelCount) {
            1 -> android.media.AudioFormat.CHANNEL_OUT_MONO
            2 -> android.media.AudioFormat.CHANNEL_OUT_STEREO
            else -> throw IllegalArgumentException("不支持的 WAV 声道数: $channelCount")
        }
        val encoding = when (bitsPerSample) {
            8 -> android.media.AudioFormat.ENCODING_PCM_8BIT
            16 -> android.media.AudioFormat.ENCODING_PCM_16BIT
            else -> throw IllegalArgumentException("不支持的 WAV 位深: $bitsPerSample")
        }

        val bufferSize = android.media.AudioTrack.getMinBufferSize(sampleRate, channelConfig, encoding)
        val track = android.media.AudioTrack.Builder()
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                android.media.AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelConfig)
                    .setEncoding(encoding)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(bufferSize, pcmData.size))
            .setTransferMode(android.media.AudioTrack.MODE_STATIC)
            .build()

        track.write(pcmData, 0, pcmData.size)
        track.play()
        while (track.playState == android.media.AudioTrack.PLAYSTATE_PLAYING) {
            kotlinx.coroutines.delay(50)
        }
        track.release()
    }
}
