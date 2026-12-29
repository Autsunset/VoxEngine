package com.voxengine.reader

import com.voxengine.util.SpeechTextNormalizer
import com.voxengine.engine.VoiceInfo

/** Speech boundaries depend on the source paragraphs, never the current screen size. */
object ReaderSpeechPlanner {
    data class Chunk(
        val paragraphIndex: Int,
        val start: Int,
        val end: Int,
        val speech: ReaderPlaybackPlanner.RoleChunk,
        val context: String?
    )

    fun build(
        content: String,
        roleEnabled: Boolean,
        profile: RoleProfile,
        options: ReaderSynthesisOptions,
        voices: Map<String, VoiceInfo> = emptyMap(),
        overrides: Map<Int, SpeakerTarget> = emptyMap(),
        manualTurns: Set<Int> = overrides.keys,
    ): List<Chunk> {
        val lines = content.lines().map { it.trim() }
        val paragraphs = lines.filter { it.isNotEmpty() }
        val normalizedLines = if (roleEnabled) lines.map(SpeechTextNormalizer::forAttribution)
            else lines.map(SpeechTextNormalizer::normalize)
        val chapter = if (roleEnabled) {
            attribute(normalizedLines, profile, voices, overrides, manualTurns).filterIndexed { i, _ -> lines[i].isNotEmpty() }
        } else null
        val normalizedParagraphs = normalizedLines.filterIndexed { i, _ -> lines[i].isNotEmpty() }
        val chunks = mutableListOf<Chunk>()
        var chapterOffset = 0
        paragraphs.forEachIndexed { index, paragraph ->
            val normalized = normalizedParagraphs[index]
            val spans = chapter?.get(index) ?: listOf(RoleSegment(SpeechRole.NARRATION, null, normalized))
            val context = if (options.contextEnabled) listOf(
                paragraphs.getOrNull(index - 1).orEmpty().takeLast(350), paragraph.take(500),
                paragraphs.getOrNull(index + 1).orEmpty().take(350)
            ).filter { it.isNotBlank() }.joinToString("\n") else null
            var offset = 0
            for (span in spans) {
                offset = normalized.indexOf(span.text, offset).takeIf { it >= 0 } ?: offset
                for (part in ReaderPlaybackPlanner.splitTextForTts(span.text, options.chunkChars)) {
                    if (SpeechTextNormalizer.hasSpeakableContent(part)) {
                        // Translate normalized indices back to the source paragraph for progress.
                        val start = chapterOffset + (offset.toLong() * paragraph.length / normalized.length.coerceAtLeast(1)).toInt()
                        val end = chapterOffset + ((offset + part.length).toLong() * paragraph.length / normalized.length.coerceAtLeast(1)).toInt()
                        val speech = ReaderPlaybackPlanner.RoleChunk(span.role, span.character, part, span.kind, span.group)
                        chunks += Chunk(index, start, end, speech, context)
                    }
                    offset += part.length
                }
            }
            chapterOffset += paragraph.length
        }
        return chunks
    }

    private fun attribute(
        lines: List<String>,
        profile: RoleProfile,
        voices: Map<String, VoiceInfo>,
        overrides: Map<Int, SpeakerTarget>,
        manualTurns: Set<Int>,
        onDecision: ((DialogueTurn, SpeakerDecision) -> Unit)? = null,
    ): List<List<RoleSegment>> {
        val aliases = profile.characters.flatMap { (name, style) ->
            style.aliasNames().map { it to name }
        }.filter { (alias, _) -> alias !in profile.characters }
            .distinct().groupBy({ it.first }, { it.second })
            .mapNotNull { (alias, names) -> names.singleOrNull()?.let { alias to it } }.toMap()
        return RoleSegmenter.chapter(
            lines, profile.characters.keys, profile.matchRules, aliases, onDecision, voices, overrides, manualTurns,
        )
    }

    internal fun preview(
        text: String,
        profile: RoleProfile,
        voices: Map<String, VoiceInfo> = emptyMap(),
        overrides: Map<Int, SpeakerTarget> = emptyMap(),
        manualTurns: Set<Int> = overrides.keys,
    ): SpeakerPreview {
        val lines = text.lineSequence().map { it.trim() }
            .map(SpeechTextNormalizer::forAttribution).toList()
        val rows = mutableListOf<Pair<DialogueTurn, SpeakerDecision>>()
        attribute(lines, profile, voices, overrides, manualTurns) { turn, decision -> rows += turn to decision }
        return SpeakerPreview.summarize(
            rows,
            profile.matchRules.indices.filter { profile.matchRules[it].enabled },
            profile.characters.filterValues { !it.voice.isNullOrBlank() }.keys,
        )
    }

    fun offsetFor(pages: List<TxtPage>, pageIndex: Int, paragraphIndex: Int): Int =
        pages.take(pageIndex.coerceAtLeast(0)).sumOf { page -> page.paragraphs.sumOf { it.length } } +
            pages.getOrNull(pageIndex)?.paragraphs.orEmpty().take(paragraphIndex.coerceAtLeast(0)).sumOf { it.length }

    fun displayPosition(pages: List<TxtPage>, offset: Int): Pair<Int, Int> {
        var remaining = offset.coerceAtLeast(0)
        pages.forEachIndexed { pageIndex, page ->
            page.paragraphs.forEachIndexed { paragraphIndex, paragraph ->
                if (remaining < paragraph.length) return pageIndex to paragraphIndex
                remaining -= paragraph.length
            }
        }
        return pages.lastIndex.coerceAtLeast(0) to (pages.lastOrNull()?.paragraphs?.size ?: 0)
    }

    fun windowEnd(chunks: List<Chunk>, start: Int, characterBudget: Int): Int {
        var end = start
        var chars = 0
        while (end < chunks.size && end - start < 64) {
            chars += chunks[end].speech.text.length
            end++
            if (chars >= characterBudget.coerceAtLeast(1)) break
        }
        return end
    }
}
