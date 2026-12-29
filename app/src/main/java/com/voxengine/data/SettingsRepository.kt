package com.voxengine.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

data class MiMoClientConfig(
    val baseUrl: String,
    val apiKey: String,
    val userAgent: String
)

data class BookVoices(val ids: Set<Long>, val assigned: Set<String>) {
    fun contains(voice: VoiceListItem) = voice.id in ids || voice.name in assigned
}

class SettingsRepository(private val context: Context) {

    private val aiEnabled = booleanPreferencesKey("attribution_enabled")
    private val aiBase = stringPreferencesKey("attribution_url")
    private val aiModel = stringPreferencesKey("attribution_model")
    private val aiUnknown = booleanPreferencesKey("attribution_unknown")
    private val aiThreshold = floatPreferencesKey("attribution_threshold")
    private val aiGroupThreshold = floatPreferencesKey("attribution_group_threshold")
    private val aiMax = intPreferencesKey("attribution_max_chars")
    private val aiKey = stringPreferencesKey("attribution_key_encrypted")

    val attribution = context.dataStore.data.map { prefs ->
        AttributionSettings(
            enabled = prefs[aiEnabled] ?: false,
            baseUrl = prefs[aiBase] ?: prefs[KEY_BASE_URL] ?: "https://api.xiaomimimo.com",
            model = prefs[aiModel].orEmpty(),
            onlyUnknown = prefs[aiUnknown] ?: true,
            threshold = prefs[aiThreshold] ?: 0.6f,
            groupThreshold = prefs[aiGroupThreshold] ?: 0.4f,
            maxChars = prefs[aiMax] ?: 16000,
            hasKey = prefs[aiKey] != null,
        )
    }.distinctUntilChanged()

    suspend fun saveAttribution(config: AttributionSettings, newKey: String?) {
        context.dataStore.edit { prefs ->
            if (newKey != null || config.baseUrl != prefs[aiBase]) {
                if (newKey.isNullOrBlank()) prefs.remove(aiKey)
                else prefs[aiKey] = AttributionKey.encrypt(newKey.trim(), config.baseUrl)
            }
            prefs[aiEnabled] = config.enabled
            prefs[aiBase] = config.baseUrl
            prefs[aiModel] = config.model
            prefs[aiUnknown] = config.onlyUnknown
            prefs[aiThreshold] = config.threshold
            prefs[aiGroupThreshold] = config.groupThreshold
            prefs[aiMax] = config.maxChars
        }
    }

    suspend fun attributionKey(config: AttributionSettings): String? {
        val prefs = context.dataStore.data.first()
        if (prefs[aiEnabled] != true || prefs[aiBase] != config.baseUrl) return null
        return prefs[aiKey]?.let { AttributionKey.decrypt(it, config.baseUrl) }
    }

    val baseUrl: Flow<String> = context.dataStore.data.map { it[KEY_BASE_URL] ?: "https://api.xiaomimimo.com" }
    val apiKey: Flow<String> = context.dataStore.data.map { it[KEY_API_KEY] ?: "" }
    val defaultVoice: Flow<String> = context.dataStore.data.map { it[KEY_DEFAULT_VOICE] ?: "冰糖" }
    val defaultStyle: Flow<String> = context.dataStore.data.map { it[KEY_DEFAULT_STYLE] ?: "无" }
    val defaultTemperature: Flow<Float> = context.dataStore.data.map { it[KEY_DEFAULT_TEMPERATURE] ?: 0.6f }
    val speed: Flow<Float> = context.dataStore.data.map { it[KEY_SPEED] ?: 1.0f }
    val darkMode: Flow<Boolean> = context.dataStore.data.map { it[KEY_DARK_MODE] ?: false }
    val uiTheme: Flow<AppThemeStyle> = context.dataStore.data
        .map { AppThemeStyle.fromStorage(it[KEY_UI_THEME]) }
        .distinctUntilChanged()
    val currentEngine: Flow<String> = context.dataStore.data.map { it[KEY_CURRENT_ENGINE] ?: "mimo" }
    val userAgent: Flow<String> = context.dataStore.data.map { it[KEY_USER_AGENT] ?: "openclaw/unknown" }
    val parallelSynthesis: Flow<Boolean> = context.dataStore.data.map { it[KEY_PARALLEL_SYNTHESIS] ?: false }
    val ttsConcurrency: Flow<Int> = context.dataStore.data.map { (it[KEY_TTS_CONCURRENCY] ?: 3).coerceIn(1, 8) }
    val readerParagraphGapMs: Flow<Int> = context.dataStore.data.map { it[KEY_READER_PARAGRAPH_GAP_MS] ?: 700 }
    val readerSleepMinutes: Flow<Int> = context.dataStore.data.map { it[KEY_READER_SLEEP_MINUTES] ?: 0 }
    val readerStopAfterChapters: Flow<Int> = context.dataStore.data.map { it[KEY_READER_STOP_AFTER_CHAPTERS] ?: 0 }
    val readerConservativeRequestIntervalMs: Flow<Int> = context.dataStore.data.map { it[KEY_READER_CONSERVATIVE_REQUEST_INTERVAL_MS] ?: 5000 }
    val readerRetryCount: Flow<Int> = context.dataStore.data.map { it[KEY_READER_RETRY_COUNT] ?: 3 }
    val readerRetryBaseDelayMs: Flow<Int> = context.dataStore.data.map { it[KEY_READER_RETRY_BASE_DELAY_MS] ?: 2000 }
    // 分角色朗读档：旁白 / 对话 / 具名角色各自的音色与可选风格。
    // 全局开关（所有书共用）。
    val readerSynthesisOptions: Flow<com.voxengine.reader.ReaderSynthesisOptions> = context.dataStore.data.map { com.voxengine.reader.ReaderSynthesisOptions.parse(it[KEY_READER_SYNTHESIS_OPTIONS]) }
    val readerRoleEnabled: Flow<Boolean> = context.dataStore.data.map { it[KEY_READER_ROLE_ENABLED] ?: false }
    // 按书的 URI 存储角色档（Map<String, String> JSON），不同书独立不冲突。
    // 读取时优先取当前书的档，未命中则回落到旧的全局 KEY_READER_ROLE_PROFILE_JSON（如有则迁移）。
    suspend fun getReaderRoleProfileForBook(bookUri: String): String {
        val preferences = context.dataStore.data.first()
        val map = parseStringMap(preferences[KEY_READER_ROLE_PROFILES_JSON] ?: "")
        val perBookJson = map[bookUri]
        if (!perBookJson.isNullOrBlank()) return perBookJson
        // 向后兼容：旧全局档迁移到当前书
        val legacyJson = preferences[KEY_READER_ROLE_PROFILE_JSON]
        if (!legacyJson.isNullOrBlank()) {
            var resolvedJson = legacyJson
            context.dataStore.edit {
                val updated = parseStringMap(it[KEY_READER_ROLE_PROFILES_JSON] ?: "").toMutableMap()
                val currentJson = updated[bookUri]
                if (currentJson.isNullOrBlank()) updated[bookUri] = legacyJson else resolvedJson = currentJson
                it[KEY_READER_ROLE_PROFILES_JSON] = serializeStringMap(updated)
                it.remove(KEY_READER_ROLE_PROFILE_JSON)
            }
            return resolvedJson
        }
        return ""
    }

    suspend fun updateReaderRoleProfileForBook(bookUri: String, json: String) {
        context.dataStore.edit {
            val updated = parseStringMap(it[KEY_READER_ROLE_PROFILES_JSON] ?: "").toMutableMap()
            updated[bookUri] = json
            it[KEY_READER_ROLE_PROFILES_JSON] = serializeStringMap(updated)
        }
    }

    // Store extra memberships separately from voices so exports never include local book URIs.
    fun bookVoices(bookUri: String): Flow<BookVoices> = context.dataStore.data.map { prefs ->
        prefs[stringPreferencesKey("bookVoices:$bookUri")] to prefs[KEY_READER_ROLE_PROFILES_JSON]
    }.distinctUntilChanged().map { (members, profiles) ->
        val ids = members.orEmpty().split(',').mapNotNull(String::toLongOrNull).toSet()
        val json = parseStringMap(profiles.orEmpty())[bookUri]
        val profile = com.voxengine.reader.RoleProfileJson.parse(json)
        BookVoices(ids, profile.assignedVoices())
    }

    suspend fun setBookVoices(bookUri: String, ids: Set<Long>, include: Boolean) {
        val key = stringPreferencesKey("bookVoices:$bookUri")
        context.dataStore.edit { prefs ->
            val existing = prefs[key].orEmpty().split(',').mapNotNull(String::toLongOrNull).toSet()
            val updated = if (include) existing + ids else existing - ids
            if (updated.isEmpty()) prefs.remove(key) else prefs[key] = updated.joinToString(",")
        }
    }

    suspend fun removeBookVoices(bookUri: String) {
        context.dataStore.edit { it.remove(stringPreferencesKey("bookVoices:$bookUri")) }
    }

    suspend fun getMiMoClientConfig(): MiMoClientConfig {
        val preferences = context.dataStore.data.first()
        return MiMoClientConfig(
            baseUrl = preferences[KEY_BASE_URL] ?: "https://api.xiaomimimo.com",
            apiKey = preferences[KEY_API_KEY] ?: "",
            userAgent = preferences[KEY_USER_AGENT] ?: "openclaw/unknown"
        )
    }

    suspend fun updateMiMoClientConfig(baseUrl: String, apiKey: String, userAgent: String) {
        context.dataStore.edit {
            it[KEY_BASE_URL] = baseUrl
            it[KEY_API_KEY] = apiKey
            it[KEY_USER_AGENT] = userAgent
        }
    }

    suspend fun updateDefaultVoice(voice: String) { context.dataStore.edit { it[KEY_DEFAULT_VOICE] = voice } }
    suspend fun updateDefaultStyle(style: String) { context.dataStore.edit { it[KEY_DEFAULT_STYLE] = style } }
    suspend fun updateDefaultTemperature(temperature: Float) { context.dataStore.edit { it[KEY_DEFAULT_TEMPERATURE] = temperature.coerceIn(0f, 1.5f) } }
    suspend fun updateSpeed(speed: Float) { context.dataStore.edit { it[KEY_SPEED] = speed } }
    suspend fun updateDarkMode(enabled: Boolean) {
        cacheDarkModeMirror(enabled)
        context.dataStore.edit { it[KEY_DARK_MODE] = enabled }
    }

    suspend fun updateUiTheme(style: AppThemeStyle) {
        context.dataStore.edit { it[KEY_UI_THEME] = style.storageValue }
        cacheUiThemeMirror(style)
    }

    // The mirror seeds the first frame; DataStore remains the source of truth.
    private val uiThemeMirrorPreferences by lazy {
        context.getSharedPreferences(UI_THEME_MIRROR_PREFS, Context.MODE_PRIVATE)
    }

    fun uiThemeMirror(): AppThemeStyle =
        AppThemeStyle.fromStorage(uiThemeMirrorPreferences.getString(KEY_UI_THEME_MIRROR, null))

    fun cacheUiThemeMirror(style: AppThemeStyle) {
        uiThemeMirrorPreferences.edit()
            .putString(KEY_UI_THEME_MIRROR, style.storageValue)
            .apply()
    }

    // 夜间模式镜像到 SharedPreferences：启动时同步读取，避免在主线程阻塞读 DataStore（首次访问含磁盘 I/O）。
    private val nightModeMirror by lazy {
        context.getSharedPreferences(NIGHT_MODE_MIRROR_PREFS, Context.MODE_PRIVATE)
    }

    fun darkModeMirror(): Boolean = nightModeMirror.getBoolean(KEY_DARK_MODE_MIRROR, false)

    fun cacheDarkModeMirror(enabled: Boolean) {
        nightModeMirror.edit().putBoolean(KEY_DARK_MODE_MIRROR, enabled).apply()
    }
    suspend fun updateCurrentEngine(engineId: String) { context.dataStore.edit { it[KEY_CURRENT_ENGINE] = engineId } }
    suspend fun updateParallelSynthesis(enabled: Boolean) { context.dataStore.edit { it[KEY_PARALLEL_SYNTHESIS] = enabled } }
    suspend fun updateTtsConcurrency(count: Int) { context.dataStore.edit { it[KEY_TTS_CONCURRENCY] = count.coerceIn(1, 8) } }
    suspend fun updateReaderParagraphGapMs(gapMs: Int) { context.dataStore.edit { it[KEY_READER_PARAGRAPH_GAP_MS] = gapMs } }
    suspend fun updateReaderSleepMinutes(minutes: Int) { context.dataStore.edit { it[KEY_READER_SLEEP_MINUTES] = minutes } }
    suspend fun updateReaderStopAfterChapters(chapters: Int) { context.dataStore.edit { it[KEY_READER_STOP_AFTER_CHAPTERS] = chapters } }
    suspend fun updateReaderConservativeRequestIntervalMs(intervalMs: Int) { context.dataStore.edit { it[KEY_READER_CONSERVATIVE_REQUEST_INTERVAL_MS] = intervalMs } }
    suspend fun updateReaderRetryCount(count: Int) { context.dataStore.edit { it[KEY_READER_RETRY_COUNT] = count } }
    suspend fun updateReaderRetryBaseDelayMs(delayMs: Int) { context.dataStore.edit { it[KEY_READER_RETRY_BASE_DELAY_MS] = delayMs } }
    suspend fun updateReaderSynthesisOptions(options: com.voxengine.reader.ReaderSynthesisOptions) { context.dataStore.edit { it[KEY_READER_SYNTHESIS_OPTIONS] = com.google.gson.Gson().toJson(options.bounded()) } }
    suspend fun updateReaderRoleEnabled(enabled: Boolean) { context.dataStore.edit { it[KEY_READER_ROLE_ENABLED] = enabled } }

    fun getEngineConfig(engineId: String, key: String): Flow<String> {
        val configKey = stringPreferencesKey("${engineId}_$key")
        return context.dataStore.data.map { it[configKey] ?: "" }
    }

    suspend fun updateEngineConfig(engineId: String, key: String, value: String) {
        val configKey = stringPreferencesKey("${engineId}_$key")
        context.dataStore.edit { it[configKey] = value }
    }

    companion object {
        private val KEY_BASE_URL = stringPreferencesKey("base_url")
        private val KEY_API_KEY = stringPreferencesKey("api_key")
        private val KEY_DEFAULT_VOICE = stringPreferencesKey("default_voice")
        private val KEY_DEFAULT_STYLE = stringPreferencesKey("default_style")
        private val KEY_DEFAULT_TEMPERATURE = floatPreferencesKey("default_temperature")
        private val KEY_SPEED = floatPreferencesKey("speed")
        private val KEY_DARK_MODE = booleanPreferencesKey("dark_mode")
        private val KEY_UI_THEME = stringPreferencesKey("ui_theme")
        private val KEY_CURRENT_ENGINE = stringPreferencesKey("current_engine")
        private val KEY_USER_AGENT = stringPreferencesKey("user_agent")
        private val KEY_PARALLEL_SYNTHESIS = booleanPreferencesKey("parallel_synthesis")
        private val KEY_TTS_CONCURRENCY = intPreferencesKey("tts_concurrency")
        private val KEY_READER_PARAGRAPH_GAP_MS = intPreferencesKey("reader_paragraph_gap_ms")
        private val KEY_READER_SLEEP_MINUTES = intPreferencesKey("reader_sleep_minutes")
        private val KEY_READER_STOP_AFTER_CHAPTERS = intPreferencesKey("reader_stop_after_chapters")
        private val KEY_READER_CONSERVATIVE_REQUEST_INTERVAL_MS = intPreferencesKey("reader_conservative_request_interval_ms")
        private val KEY_READER_RETRY_COUNT = intPreferencesKey("reader_retry_count")
        private val KEY_READER_RETRY_BASE_DELAY_MS = intPreferencesKey("reader_retry_base_delay_ms")
        private val KEY_READER_SYNTHESIS_OPTIONS = stringPreferencesKey("reader_synthesis_options")
        private val KEY_READER_ROLE_ENABLED = booleanPreferencesKey("reader_role_enabled")
        // 旧全局角色档（v2026.06.27.4 前），保留用于向后兼容迁移
        private val KEY_READER_ROLE_PROFILE_JSON = stringPreferencesKey("reader_role_profile_json")
        // 新按书角色档：Map<书 URI, RoleProfile JSON>
        private val KEY_READER_ROLE_PROFILES_JSON = stringPreferencesKey("reader_role_profiles_json")

        private const val NIGHT_MODE_MIRROR_PREFS = "night_mode_mirror"
        private const val KEY_DARK_MODE_MIRROR = "dark_mode"
        private const val UI_THEME_MIRROR_PREFS = "ui_theme_mirror"
        private const val KEY_UI_THEME_MIRROR = "ui_theme"

        private val gson by lazy { com.google.gson.Gson() }
        private val stringMapType by lazy {
            object : com.google.gson.reflect.TypeToken<Map<String, String>>() {}.type
        }

        private fun parseStringMap(json: String): Map<String, String> {
            if (json.isBlank()) return emptyMap()
            return runCatching {
                gson.fromJson<Map<String, String>>(json, stringMapType)
            }.getOrNull() ?: emptyMap()
        }

        private fun serializeStringMap(map: Map<String, String>): String = gson.toJson(map)
    }
}
