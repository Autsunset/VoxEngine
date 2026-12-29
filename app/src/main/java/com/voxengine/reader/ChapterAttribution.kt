package com.voxengine.reader

import com.voxengine.data.AiChapter
import com.voxengine.data.AttributionDao
import com.voxengine.data.AttributionSettings
import com.voxengine.data.SpeakerCorrection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class ChapterAssignments(
    val manual: Map<Int, SpeakerTarget>,
    val ai: Map<Int, AiSpeaker>?,
) {
    val predicted = ai.orEmpty().mapNotNull { (id, result) -> result.target?.let { id to it } }.toMap()
    val speakers = predicted + manual
}

internal data class ChapterReview(
    val index: Int,
    val hash: String,
    val assignments: ChapterAssignments,
    val preview: SpeakerPreview,
    val evaluation: SpeakerEvaluation?,
)

/** Score the automatic result before applying the user's labels. */
internal data class SpeakerEvaluation(val labeled: Int, val predicted: Int, val correct: Int) {
    val precision get() = if (predicted == 0) null else correct * 100 / predicted
    val recall get() = correct * 100 / labeled
    val f1 get() = 200 * correct / (labeled + predicted)
}

/** Playback only reads committed results. A failed or cancelled chapter never becomes a cache hit. */
internal class ChapterAttribution(
    private val dao: AttributionDao,
    private val book: String,
    private val roster: AttributionRoster,
    private val config: AttributionSettings,
) {
    private val configHash by lazy { roster.cacheKey(config) }
    private val threshold = config.threshold.toString().toDouble()
    private val groupThreshold = config.groupThreshold.toString().toDouble()

    suspend fun load(index: Int, hash: String): ChapterAssignments {
        val names = roster.profile.characters.keys
        val manual = dao.corrections(book, index, hash).mapNotNull { row ->
            when {
                row.speaker in names -> row.turn to SpeakerTarget(name = row.speaker)
                row.groupId in RoleGroup.slots -> row.turn to SpeakerTarget(group = row.groupId)
                else -> null
            }
        }.toMap()
        val ai = if (config.enabled) {
            dao.cached(book, index, hash, configHash)?.let { json ->
                runCatching { AttributionJson.parse(json, null, names, roster.groups.keys) }.getOrNull()
                    ?.filterValues { result ->
                        val minimum = if (result.group != null) groupThreshold else threshold
                        result.confidence >= minimum && result.suggestion?.name !in roster.knownNames
                    }
            }
        } else null
        return ChapterAssignments(manual, ai)
    }

    suspend fun review(index: Int, text: String): ChapterReview {
        val hash = contentHash(text)
        val assignments = load(index, hash)
        val preview = ReaderSpeechPlanner.preview(text, roster.profile, roster.metadata, assignments.speakers)
        val evaluation = if (assignments.manual.isEmpty()) null else {
            val automatic = ReaderSpeechPlanner.preview(text, roster.profile, roster.metadata, assignments.predicted)
                .rows.associate { (turn, decision) -> turn.ordinal to decision.target }
            val labels = assignments.manual.filterKeys { it in automatic }
            if (labels.isEmpty()) null else SpeakerEvaluation(
                labeled = labels.size,
                predicted = labels.keys.count { automatic[it] != null },
                correct = labels.count { (i, expected) -> automatic[i] == expected },
            )
        }
        return ChapterReview(index, hash, assignments, preview, evaluation)
    }

    suspend fun correct(review: ChapterReview, turn: Int, name: String?, group: String? = null) {
        val quote = review.preview.rows[turn].first
        if (name == null && group == null) {
            dao.reset(book, review.index, review.hash, quote.ordinal)
        } else {
            if (group == null) {
                require(name in roster.profile.characters)
            } else {
                require(name == null && group in RoleGroup.slots)
            }
            dao.correct(SpeakerCorrection(book, review.index, review.hash, quote.ordinal, name.orEmpty(), quote.text, group))
        }
    }

    suspend fun confirmSuggestion(
        review: ChapterReview,
        turn: Int,
        defaultVoice: String,
        saveProfile: suspend (RoleProfile) -> Boolean,
    ) = requests.withLock {
        val quote = review.preview.rows[turn].first
        val suggestion = requireNotNull(review.assignments.ai?.get(quote.ordinal)?.suggestion)
        require(quote.ordinal !in review.assignments.manual)
        val voice = suggestion.voice(roster.profile) ?: defaultVoice
        val updated = roster.withSuggestedCharacter(suggestion.name, voice)
        val newHash = withContext(Dispatchers.Default) { updated.cacheKey(config) }
        val correction = SpeakerCorrection(book, review.index, review.hash, quote.ordinal, suggestion.name, quote.text)
        // Finish both local writes even if the dialog closes during the preference edit.
        withContext(NonCancellable) {
            if (!saveProfile(updated.profile)) throw AttributionFailure("添加失败，请检查角色数量和配置大小")
            dao.confirmSuggestion(correction, configHash, newHash)
        }
    }

    suspend fun plan(index: Int, text: String): List<AttributionPrompt> {
        if (!config.enabled) return emptyList()
        val saved = load(index, contentHash(text))
        if (saved.ai != null) return emptyList()
        val preview = ReaderSpeechPlanner.preview(text, roster.profile, roster.metadata, saved.manual)
        return roster.prompts(text, preview, saved.manual.keys, config)
    }

    suspend fun run(
        index: Int,
        text: String,
        send: suspend (AttributionPrompt) -> Map<Int, AiSpeaker>,
    ): Int = requests.withLock {
        val prompts = plan(index, text)
        if (prompts.isEmpty()) return@withLock 0
        val results = mutableMapOf<Int, AiSpeaker>()
        for (prompt in prompts) {
            currentCoroutineContext().ensureActive()
            results.putAll(send(prompt))
        }
        currentCoroutineContext().ensureActive()
        dao.save(AiChapter(book, index, contentHash(text), configHash, AttributionJson.encode(results)))
        prompts.size
    }

    suspend fun clear() = requests.withLock { dao.clearCache(book) }

    companion object {
        private val requests = Mutex()
    }
}
