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
    val cached: Map<Int, AiSpeaker>? = ai,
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
) {
    data class Proposal(val turn: Int, val suggestion: SpeakerSuggestion, val confidence: Double, val count: Int = 1)

    // Keep one create action per name. The highest-confidence quote supplies the voice hint.
    val proposals by lazy {
        preview.rows.mapIndexedNotNull { index, (turn, _) ->
            if (turn.ordinal in assignments.manual) return@mapIndexedNotNull null
            val answer = assignments.ai?.get(turn.ordinal) ?: return@mapIndexedNotNull null
            answer.suggestion?.let { Proposal(index, it, answer.confidence) }
        }.groupBy { it.suggestion.name }.values.map { proposals ->
            proposals.maxBy { it.confidence }.copy(count = proposals.size)
        }
    }
}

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
    private val legacyHash by lazy { roster.cacheKey(config, AttributionPrompt.legacyInstructions) }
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
        val cached = if (config.enabled) {
            val json = dao.cached(book, index, hash, configHash) ?: dao.cached(book, index, hash, legacyHash)
            json?.let {
                runCatching { AttributionJson.parse(json, null, names, roster.groups.keys) }.getOrNull()
            }
        } else null
        val ai = cached?.mapNotNull { (turn, result) ->
            if (result.group == null && result.confidence < threshold) return@mapNotNull null
            val resolved = roster.resolve(result, turn in manual) ?: return@mapNotNull null
            if (resolved.group != null && resolved.confidence < groupThreshold) return@mapNotNull null
            turn to resolved
        }?.toMap()
        return ChapterAssignments(manual, ai, cached)
    }

    suspend fun review(index: Int, text: String): ChapterReview {
        val hash = contentHash(text)
        val assignments = load(index, hash)
        val preview = ReaderSpeechPlanner.preview(
            text, roster.profile, roster.metadata, assignments.speakers, assignments.manual.keys,
        )
        val evaluation = if (assignments.manual.isEmpty()) null else {
            val automatic = ReaderSpeechPlanner.preview(text, roster.profile, roster.metadata, assignments.predicted, emptySet())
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
            dao.confirmSuggestion(correction, configHash, legacyHash, newHash)
        }
    }

    suspend fun plan(index: Int, text: String, retryUnassigned: Boolean = false): List<AttributionPrompt> {
        if (!config.enabled) return emptyList()
        return prompts(text, load(index, contentHash(text)), retryUnassigned)
    }

    private fun prompts(text: String, saved: ChapterAssignments, retryUnassigned: Boolean): List<AttributionPrompt> {
        if (saved.ai != null && !retryUnassigned) return emptyList()
        val preview = ReaderSpeechPlanner.preview(text, roster.profile, roster.metadata, saved.speakers, saved.manual.keys)
        val excluded = saved.manual.keys + saved.ai.orEmpty().keys
        return roster.prompts(text, preview, excluded, if (retryUnassigned) config.copy(onlyUnknown = true) else config)
    }

    suspend fun run(
        index: Int,
        text: String,
        retryUnassigned: Boolean = false,
        send: suspend (AttributionPrompt) -> Map<Int, AiSpeaker>,
    ): Int = requests.withLock {
        if (!config.enabled) return@withLock 0
        val hash = contentHash(text)
        val saved = load(index, hash)
        val prompts = prompts(text, saved, retryUnassigned)
        if (prompts.isEmpty()) return@withLock 0
        // Preserve unrequested entries and confidence scores, even below the current threshold.
        val results = saved.cached.orEmpty().toMutableMap()
        for (prompt in prompts) {
            currentCoroutineContext().ensureActive()
            results.putAll(send(prompt).filterKeys { it in prompt.turns })
        }
        currentCoroutineContext().ensureActive()
        dao.save(AiChapter(book, index, hash, configHash, AttributionJson.encode(results)))
        prompts.size
    }

    suspend fun clear() = requests.withLock { dao.clearCache(book) }

    companion object {
        private val requests = Mutex()
    }
}
