package com.voxengine.reader

object ReaderPlaybackPlanner {
    const val MIN_TTS_CHUNK_CHARS = 40
    const val MAX_TTS_CHUNK_CHARS = 180
    const val MAX_PREFETCH_AHEAD = 8

    private const val SENTENCE_END_CHARS = "。！？；.!?;"
    private const val SOFT_SPLIT_CHARS = "，、,：:"

    data class Position(val chapterIndex: Int, val pageIndex: Int)
    data class ChunkKey(val position: Position, val paragraphIndex: Int, val chunkIndex: Int)

    /**
     * 一个待合成片段：携带 [role]/[character]（分角色路由用）与 [text]（已按长度切分）。
     * 角色关闭时所有片段均为 [SpeechRole.NARRATION]、character=null，退化为单音色行为。
     */
    data class RoleChunk(
        val role: SpeechRole,
        val character: String?,
        val text: String,
        val kind: DialogueKind = DialogueKind.Ordinary,
        val group: String? = null,
    )

    fun buildPrefetchWindow(
        chapters: List<TxtChapter>,
        currentPosition: Position,
        startParagraphIndex: Int,
        nextChapterPrefetchPageCount: Int,
        pageTargetLength: Int,
        maxChunks: Int = Int.MAX_VALUE,
        bufferPages: Int? = null,
        chunkChars: Int = MAX_TTS_CHUNK_CHARS,
        pagesForChapter: (Int) -> List<TxtPage> = { chapterIndex ->
            TxtNovelParser.paginate(chapters[chapterIndex].content, pageTargetLength)
        }
    ): List<Pair<ChunkKey, String>> = buildPrefetchWindowCore(
        chapters, currentPosition, startParagraphIndex, nextChapterPrefetchPageCount,
        pageTargetLength, maxChunks, pagesForChapter, bufferPages, chunkChars, roleEnabled = false, configuredNames = emptySet()
    ).map { (key, chunk) -> key to chunk.text }

    /** 角色感知版预取窗口：返回 [RoleChunk]，供听书服务按角色解析音色。 */
    fun buildPrefetchWindowRoleAware(
        chapters: List<TxtChapter>,
        currentPosition: Position,
        startParagraphIndex: Int,
        nextChapterPrefetchPageCount: Int,
        pageTargetLength: Int,
        maxChunks: Int = Int.MAX_VALUE,
        bufferPages: Int? = null,
        chunkChars: Int = MAX_TTS_CHUNK_CHARS,
        pagesForChapter: (Int) -> List<TxtPage> = { chapterIndex ->
            TxtNovelParser.paginate(chapters[chapterIndex].content, pageTargetLength)
        },
        configuredNames: Set<String> = emptySet(),
        matchRules: List<RoleMatchRule> = emptyList()
    ): List<Pair<ChunkKey, RoleChunk>> = buildPrefetchWindowCore(
        chapters, currentPosition, startParagraphIndex, nextChapterPrefetchPageCount,
        pageTargetLength, maxChunks, pagesForChapter, bufferPages, chunkChars, roleEnabled = true, configuredNames = configuredNames, matchRules = matchRules
    )

    private fun buildPrefetchWindowCore(
        chapters: List<TxtChapter>,
        currentPosition: Position,
        startParagraphIndex: Int,
        nextChapterPrefetchPageCount: Int,
        pageTargetLength: Int,
        maxChunks: Int,
        pagesForChapter: (Int) -> List<TxtPage>,
        bufferPages: Int?,
        chunkChars: Int,
        roleEnabled: Boolean,
        configuredNames: Set<String> = emptySet(),
        matchRules: List<RoleMatchRule> = emptyList()
    ): List<Pair<ChunkKey, RoleChunk>> {
        val chunkLimit = maxChunks.coerceAtLeast(0)
        if (chunkLimit == 0) return emptyList()
        val window = ArrayList<Pair<ChunkKey, RoleChunk>>(minOf(chunkLimit, MAX_PREFETCH_AHEAD))

        fun appendPage(position: Position, page: TxtPage, paragraphIndex: Int): Boolean {
            val remaining = chunkLimit - window.size
            if (remaining <= 0) return true
            val chunks = chunkKeysForPage(
                page = page,
                position = position,
                startParagraphIndex = paragraphIndex,
                roleEnabled = roleEnabled,
                configuredNames = configuredNames, matchRules = matchRules, chunkChars = chunkChars
            )
            if (chunks.size <= remaining) window.addAll(chunks) else window.addAll(chunks.take(remaining))
            return window.size >= chunkLimit
        }

        if (bufferPages != null) {
            var position: Position? = currentPosition
            repeat(bufferPages.coerceIn(1, 20)) {
                val pos = position ?: return window
                val page = pagesForChapter(pos.chapterIndex).getOrNull(pos.pageIndex) ?: return window
                if (appendPage(pos, page, if (pos == currentPosition) startParagraphIndex else 0)) return window
                position = nextPosition(chapters, pos, pageTargetLength, pagesForChapter)
            }
            return window
        }

        val currentChapterPages = pagesForChapter(currentPosition.chapterIndex)
        for (pageIndex in currentPosition.pageIndex until currentChapterPages.size) {
            if (appendPage(
                    position = Position(currentPosition.chapterIndex, pageIndex),
                    page = currentChapterPages[pageIndex],
                    paragraphIndex = if (pageIndex == currentPosition.pageIndex) startParagraphIndex else 0
                )
            ) return window
        }

        val nextChapterPosition = normalizePosition(
            chapters = chapters,
            position = Position(currentPosition.chapterIndex + 1, 0),
            pageTargetLength = pageTargetLength,
            pagesForChapter = pagesForChapter
        )
        if (nextChapterPosition != null && nextChapterPosition.chapterIndex != currentPosition.chapterIndex) {
            val nextChapterPages = pagesForChapter(nextChapterPosition.chapterIndex)
            val pageCount = nextChapterPrefetchPageCount.coerceIn(0, nextChapterPages.size)
            for (pageIndex in 0 until pageCount) {
                if (appendPage(Position(nextChapterPosition.chapterIndex, pageIndex), nextChapterPages[pageIndex], 0)) {
                    return window
                }
            }
        }
        return window
    }

    fun chunkKeysForPlayback(
        chapters: List<TxtChapter>,
        position: Position,
        startParagraphIndex: Int,
        pageTargetLength: Int,
        chunkChars: Int = MAX_TTS_CHUNK_CHARS,
        pagesForChapter: (Int) -> List<TxtPage> = { chapterIndex ->
            TxtNovelParser.paginate(chapters[chapterIndex].content, pageTargetLength)
        }
    ): List<Pair<ChunkKey, String>> =
        chunkKeysCore(position, startParagraphIndex, pagesForChapter, chunkChars, roleEnabled = false, configuredNames = emptySet())
            .map { (key, chunk) -> key to chunk.text }

    /** 角色感知版：每段先经 [RoleSegmenter.segment] 切旁白/对话，再按长度切分，片段携带角色。 */
    fun chunkKeysForPlaybackRoleAware(
        chapters: List<TxtChapter>,
        position: Position,
        startParagraphIndex: Int,
        pageTargetLength: Int,
        chunkChars: Int = MAX_TTS_CHUNK_CHARS,
        pagesForChapter: (Int) -> List<TxtPage> = { chapterIndex ->
            TxtNovelParser.paginate(chapters[chapterIndex].content, pageTargetLength)
        },
        configuredNames: Set<String> = emptySet(),
        matchRules: List<RoleMatchRule> = emptyList()
    ): List<Pair<ChunkKey, RoleChunk>> =
        chunkKeysCore(position, startParagraphIndex, pagesForChapter, chunkChars, roleEnabled = true, configuredNames = configuredNames, matchRules = matchRules)

    private fun chunkKeysCore(
        position: Position,
        startParagraphIndex: Int,
        pagesForChapter: (Int) -> List<TxtPage>,
        chunkChars: Int,
        roleEnabled: Boolean,
        configuredNames: Set<String> = emptySet(),
        matchRules: List<RoleMatchRule> = emptyList()
    ): List<Pair<ChunkKey, RoleChunk>> {
        val page = pagesForChapter(position.chapterIndex).getOrNull(position.pageIndex)
            ?: return emptyList()
        return chunkKeysForPage(page, position, startParagraphIndex, roleEnabled, configuredNames, matchRules, chunkChars)
    }

    private fun chunkKeysForPage(
        page: TxtPage,
        position: Position,
        startParagraphIndex: Int,
        roleEnabled: Boolean,
        configuredNames: Set<String>,
        matchRules: List<RoleMatchRule>,
        chunkChars: Int
    ): List<Pair<ChunkKey, RoleChunk>> {
        val startIndex = startParagraphIndex.coerceIn(0, page.paragraphs.size)
        val chunks = ArrayList<Pair<ChunkKey, RoleChunk>>(page.paragraphs.size - startIndex)
        for (paragraphIndex in startIndex until page.paragraphs.size) {
            val paragraph = page.paragraphs[paragraphIndex]
            // 角色关闭：整段作为单个 NARRATION 片段 → splitTextForTts 行为与历史完全一致。
            if (roleEnabled) {
                var chunkIndex = 0
                for (span in RoleSegmenter.segment(paragraph, configuredNames, matchRules)) {
                    chunkIndex = appendSpanChunks(
                        chunks,
                        position,
                        paragraphIndex,
                        chunkIndex,
                        span.role,
                        span.character,
                        span.text,
                        chunkChars,
                        span.kind
                    )
                }
            } else {
                appendSpanChunks(
                    chunks,
                    position,
                    paragraphIndex,
                    0,
                    SpeechRole.NARRATION,
                    null,
                    paragraph,
                    chunkChars
                )
            }
        }
        return chunks
    }

    private fun appendSpanChunks(
        chunks: MutableList<Pair<ChunkKey, RoleChunk>>,
        position: Position,
        paragraphIndex: Int,
        startChunkIndex: Int,
        role: SpeechRole,
        character: String?,
        text: String,
        chunkChars: Int,
        kind: DialogueKind = DialogueKind.Ordinary,
    ): Int {
        var chunkIndex = startChunkIndex
        for (part in splitTextForTts(text, chunkChars)) {
            // 跳过纯符号片段（无字/数字）：送合成只会产生杂音。
            if (part.none { it.isLetterOrDigit() }) continue
            chunks += ChunkKey(position, paragraphIndex, chunkIndex) to RoleChunk(role, character, part, kind)
            chunkIndex += 1
        }
        return chunkIndex
    }

    fun splitTextForTts(text: String, chunkChars: Int = MAX_TTS_CHUNK_CHARS): List<String> {
        val limit = chunkChars.coerceIn(MIN_TTS_CHUNK_CHARS, 1800)
        if (text.length <= limit) return listOf(text)
        val chunks = ArrayList<String>(text.length / limit + 1)
        var start = 0
        while (start < text.length) {
            val end = chooseTtsSplitEnd(text, start, limit)
            chunks += text.substring(start, end)
            start = end
        }
        return chunks
    }

    fun normalizePosition(
        chapters: List<TxtChapter>,
        position: Position,
        pageTargetLength: Int,
        pagesForChapter: (Int) -> List<TxtPage> = { chapterIndex ->
            TxtNovelParser.paginate(chapters[chapterIndex].content, pageTargetLength)
        }
    ): Position? {
        if (chapters.isEmpty()) return null
        var chapterIndex = position.chapterIndex.coerceIn(0, chapters.lastIndex)
        while (chapterIndex <= chapters.lastIndex) {
            val pages = pagesForChapter(chapterIndex)
            if (pages.isNotEmpty()) {
                return Position(chapterIndex, position.pageIndex.coerceIn(0, pages.lastIndex))
            }
            chapterIndex += 1
        }
        return null
    }

    fun nextPosition(
        chapters: List<TxtChapter>,
        position: Position,
        pageTargetLength: Int,
        pagesForChapter: (Int) -> List<TxtPage> = { chapterIndex ->
            TxtNovelParser.paginate(chapters[chapterIndex].content, pageTargetLength)
        }
    ): Position? {
        val pages = pagesForChapter(position.chapterIndex)
        if (position.pageIndex < pages.lastIndex) return Position(position.chapterIndex, position.pageIndex + 1)
        val nextChapter = position.chapterIndex + 1
        if (nextChapter > chapters.lastIndex) return null
        return normalizePosition(chapters, Position(nextChapter, 0), pageTargetLength, pagesForChapter)
    }

    /** 媒体键切章使用严格边界；越界返回 null，避免末章“下一章”把当前章从头重播。 */
    fun targetChapter(currentChapter: Int, delta: Int, chapterCount: Int): Int? {
        if (chapterCount <= 0) return null
        val target = currentChapter.toLong() + delta.toLong()
        return if (target in 0 until chapterCount.toLong()) target.toInt() else null
    }

    private fun chooseTtsSplitEnd(text: String, start: Int, limit: Int): Int {
        val maxEnd = minOf(text.length, start + limit)
        if (maxEnd == text.length) return text.length
        val minEnd = minOf(text.length, start + MIN_TTS_CHUNK_CHARS)
        val sentenceEnd = findLastSplitChar(text, minEnd, maxEnd, SENTENCE_END_CHARS)
        if (sentenceEnd > start) return sentenceEnd
        val softEnd = findLastSplitChar(text, minEnd, maxEnd, SOFT_SPLIT_CHARS)
        if (softEnd > start) return softEnd
        return text.safeUtf16End(start, maxEnd)
    }

    /** 不在 UTF-16 代理对中间切段，避免 emoji 等补充平面字符变成非法文本。 */
    private fun String.safeUtf16End(start: Int, proposedEnd: Int): Int =
        if (proposedEnd > start && proposedEnd < length &&
            this[proposedEnd - 1].isHighSurrogate() && this[proposedEnd].isLowSurrogate()
        ) {
            proposedEnd - 1
        } else {
            proposedEnd
        }

    private fun findLastSplitChar(text: String, minEnd: Int, maxEnd: Int, chars: String): Int {
        for (index in maxEnd - 1 downTo minEnd) {
            if (text[index] in chars) return index + 1
        }
        return -1
    }
}
