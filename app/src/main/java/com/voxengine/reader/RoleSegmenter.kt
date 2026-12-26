package com.voxengine.reader

import com.voxengine.util.SpeechTextNormalizer

/** Chapter-level attribution precedes TTS length splitting, so chunks keep their speaker. */
enum class SpeechRole { NARRATION, DIALOGUE }

data class RoleSegment(
    val role: SpeechRole,
    val character: String?,
    val text: String,
    val kind: DialogueKind = DialogueKind.Ordinary,
)

object RoleSegmenter {
    private const val OPEN_QUOTES = "“「『‘\""
    private const val CLOSE_QUOTES = "”」』’\""

    private val openings = OPEN_QUOTES.toCharArray()

    fun segment(
        text: String,
        configuredNames: Set<String> = emptySet(),
        matchRules: List<RoleMatchRule> = emptyList(),
        aliases: Map<String, String> = emptyMap()
    ): List<RoleSegment> = chapter(
        listOf(SpeechTextNormalizer.normalize(text)), configuredNames, matchRules, aliases
    ).single()

    internal fun chapter(
        lines: List<String>,
        configuredNames: Set<String>,
        matchRules: List<RoleMatchRule>,
        aliases: Map<String, String>,
        onDecision: ((DialogueTurn, SpeakerDecision) -> Unit)? = null,
        voices: Map<String, com.voxengine.engine.VoiceInfo> = emptyMap(),
        overrides: Map<Int, String> = emptyMap(),
    ): List<List<RoleSegment>> {
        val rules = matchRules.mapIndexedNotNull { i, rule ->
            if (!rule.enabled || rule.character !in configuredNames) return@mapIndexedNotNull null
            val pattern = runCatching { rule.compiledPattern() }.getOrNull() ?: return@mapIndexedNotNull null
            DialogueRule(i, rule.character, pattern, rule.afterDialogue)
        }
        val names = aliases + configuredNames.associateWith { it }
        val turns = mutableListOf<DialogueTurn>()
        var close: Char? = null
        val paragraphs = lines.mapIndexed { index, line ->
            buildList {
                fun append(start: Int, end: Int, role: SpeechRole) {
                    val text = line.substring(start, end).trim()
                    if (!SpeechTextNormalizer.hasSpeakableContent(text)) return
                    if (role == SpeechRole.DIALOGUE) {
                        turns += DialogueTurn(index, start, end, text)
                    }
                    add(RoleSegment(role, null, text))
                }
                var cursor = 0
                while (cursor < line.length) {
                    val continuing = close != null
                    val start = if (continuing) cursor else line.indexOfAny(openings, cursor)
                    if (start < 0) {
                        append(cursor, line.length, SpeechRole.NARRATION)
                        break
                    }
                    append(cursor, start, SpeechRole.NARRATION)
                    val closing = close ?: CLOSE_QUOTES[OPEN_QUOTES.indexOf(line[start])]
                    val end = line.indexOf(closing, if (continuing) start else start + 1)
                    cursor = if (end == -1) line.length else end + 1
                    append(start, cursor, SpeechRole.DIALOGUE)
                    close = if (end < 0 && (continuing || continues(lines, index, closing))) closing else null
                }
            }
        }
        val decisions = DialogueAttribution(names, rules, voices).resolve(lines, turns, overrides)
        var index = 0
        return paragraphs.map { spans ->
            spans.map { span ->
                if (span.role == SpeechRole.NARRATION) span else {
                    val decision = decisions[index]
                    onDecision?.invoke(turns[index], decision)
                    index++
                    span.copy(character = decision.speaker, kind = decision.kind)
                }
            }
        }
    }

    private fun continues(lines: List<String>, index: Int, closing: Char): Boolean {
        for (i in index + 1 until lines.size) {
            if (lines[i].isBlank()) break
            for (ch in lines[i]) {
                if (ch == closing) return true
                if (ch in OPEN_QUOTES) return false
            }
        }
        return false
    }

    /** 给定片段与角色档，解析应使用的音色名；未配置则回落到 [fallback]。 */
    fun voiceFor(
        segment: RoleSegment,
        narrationVoice: String?,
        dialogueVoice: String?,
        characterVoices: Map<String, String>,
        fallback: String
    ): String = voiceFor(segment.role, segment.character, narrationVoice, dialogueVoice, characterVoices, fallback)

    /** 直接以角色 + 说话人解析音色，避免每片段构造 [RoleSegment]。 */
    fun voiceFor(
        role: SpeechRole,
        character: String?,
        narrationVoice: String?,
        dialogueVoice: String?,
        characterVoices: Map<String, String>,
        fallback: String
    ): String = voiceForResolvedCharacter(
        role = role,
        narrationVoice = narrationVoice,
        dialogueVoice = dialogueVoice,
        characterVoice = character?.let { characterVoices[it] },
        fallback = fallback
    )

    /** 已完成角色查表时直接路由，避免热路径为单个片段构造完整角色音色 Map。 */
    fun voiceForResolvedCharacter(
        role: SpeechRole,
        narrationVoice: String?,
        dialogueVoice: String?,
        characterVoice: String?,
        fallback: String
    ): String = when (role) {
        SpeechRole.NARRATION -> narrationVoice ?: fallback
        SpeechRole.DIALOGUE -> characterVoice ?: dialogueVoice ?: fallback
    }
}
