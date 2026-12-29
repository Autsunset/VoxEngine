package com.voxengine.reader

import com.voxengine.engine.VoiceAgeGroup
import com.voxengine.engine.VoiceGender
import com.voxengine.engine.VoiceInfo

enum class DialogueKind { Ordinary, Crowd, Thought }

internal data class DialogueTurn(
    val line: Int,
    val start: Int,
    val end: Int,
    val text: String,
    val thought: Boolean = false,
    val locked: Boolean = false,
    val sceneStart: Boolean = false,
    val ordinal: Int = 0,
) {
    val soundEffect = DialogueCues.isSound(text)
}

internal class DialoguePattern(pattern: String, notPattern: String?) {
    val regex = Regex(pattern)
    private val exclusion = notPattern?.takeIf { it.isNotBlank() }?.let {
        require(it.length <= 512) { "排除正则最多 512 字符" }
        Regex(it)
    }

    // Adjacent turns often have no narration. Keep explicit empty-string rules working.
    private val emptyHit = match("")

    fun find(context: String): String? = if (context.isEmpty()) emptyHit else match(context)

    private fun match(context: String): String? {
        val hit = regex.find(context) ?: return null
        if (exclusion?.containsMatchIn(context) == true) return null
        return hit.value
    }
}

internal data class DialogueRule(
    val index: Int,
    val speaker: String,
    val pattern: DialoguePattern,
    val after: Boolean,
)

internal data class SpeakerDecision(
    val speaker: String? = null,
    val ruleIndex: Int? = null,
    val evidence: String = "",
    val inferred: Boolean = false,
    val continuation: Boolean = false,
    val kind: DialogueKind = DialogueKind.Ordinary,
    val group: String? = null,
) {
    val target: SpeakerTarget? get() = when {
        speaker != null -> SpeakerTarget(name = speaker)
        group != null -> SpeakerTarget(group = group)
        else -> null
    }
}

/** One pass per chapter. Ranges refer to the original input, never to synthesized text. */
internal class DialogueAttribution(
    private val names: Map<String, String>,
    private val rules: List<DialogueRule>,
    private val voices: Map<String, VoiceInfo> = emptyMap(),
) {
    private val speech = Regex(
        """(?:说[道着]?|问道?|答道?|喊道?|叫道?|骂道?|吼道?|喝道|笑道|怒道|道|开口|心想|想道|暗道|心道)[，,：:\s]*$"""
    )
    private val thought = DialogueCues.thoughtCue
    private val action = Regex("""(?:苦笑|点头|摇头|叹气|皱眉)[：:]$""")
    private val listenerCue = """(?:对(?!面)着?|向着?|朝着?|听到|听见|看着|望着|盯着|冲着?|跟|给)"""
    private val listener = Regex("""$listenerCue\s*$""")
    private val voice = Regex("""^的.{0,8}(?:声音|嗓音|声线).{0,16}(?:传来|响起|响了起来)""")
    private val crowd = Regex(
        """(?:异口同声|齐声|同声|同时说道|(?:^|[，,、\s])(?:众人|大家|众弟子|众修士|人群)(?:一齐|纷纷|一起|都|大声)?(?:说|答|问|叫|道|喊|喝|应|回应|高呼))"""
    )
    private val scene = Regex("""(?:转眼间|与此同时|另一边|次日|翌日|数日后|场景切换|第.{1,8}[章节回]|[*#—-]{3,})""")
    private val introductions = setOf("这时", "此时", "只听", "只见", "忽然", "随后")
    private val describedListenerOrTopic = Regex(
        """(?:$listenerCue|关于|谈到|谈起|讲到|说起|说到|提到|提及|问起|论及|至于|看向|望向|指着)[^，,、。！？]{0,12}$"""
    )
    private val closing = "”’」』\""
    private val opening = "“‘「『\""
    private val punctuation = "。！？!?；;\n"
    private val cues = "，,：:、"

    fun resolve(
        lines: List<String>,
        turns: List<DialogueTurn>,
        overrides: Map<Int, SpeakerTarget> = emptyMap(),
    ): List<SpeakerDecision> {
        var older: String? = null
        var last: String? = null
        var previousDecision: SpeakerDecision? = null
        var guesses = 0
        val participants = mutableSetOf<String>()
        return turns.mapIndexed { i, turn ->
            val prev = turns.getOrNull(i - 1)
            val next = turns.getOrNull(i + 1)
            val line = lines[turn.line]
            val start = if (prev?.line == turn.line) prev.end else 0
            val end = if (next?.line == turn.line) next.start else line.length
            val left = line.substring(maxOf(start, turn.start - 256), turn.start)
            val right = line.substring(turn.end, minOf(end, turn.end + 256))
            val adjacent = prev != null && (prev.line == turn.line ||
                (turn.line == prev.line + 1 && !turn.sceneStart))
            val previousLine = lines.getOrNull(turn.line - 1).orEmpty()
            val previousEnd = if (prev?.line == turn.line - 1) prev.end else 0
            val before = if (left.isBlank() && start == 0 && !turn.sceneStart) {
                previousLine.substring(maxOf(previousEnd, previousLine.length - 256))
            } else left
            val nextLine = lines.getOrNull(turn.line + 1).orEmpty()
            val nextStart = if (next?.line == turn.line + 1) next.start else nextLine.length
            val sceneEnds = next?.line == turn.line + 1 && next.sceneStart
            val after = if (right.isBlank() && end == line.length && !sceneEnds) {
                nextLine.substring(0, minOf(nextStart, 256))
            } else right
            val preceding = before.takeLastWhile { it !in closing && it !in opening }.trim()
            val trailing = after.takeWhile { it !in opening && it !in closing }.trim()
            // A trailing introduction belongs to the next quote.
            val following = if (trailing.endsWith('：') || trailing.endsWith(':')) {
                trailing.take(trailing.indexOfLast { it in punctuation } + 1)
            } else trailing
            val prefix = preceding.takeLastWhile { it !in punctuation }.takeLast(64)
            val suffix = following.trimStart { it in punctuation || it in cues || it.isWhitespace() }
                .takeWhile { it !in punctuation }.take(64)
            val continues = prev != null && !turn.sceneStart && turn.line == prev.line + 1 && turn.start == 0 &&
                prev.end == previousLine.length && prev.text.isNotEmpty() && prev.text.last() !in closing &&
                turn.text.isNotEmpty() && turn.text.first() !in opening
            val kind = when {
                turn.thought || thought.containsMatchIn(prefix) || thought.containsMatchIn(suffix) ||
                    (DialogueCues.isThought(turn.text) && !speech.containsMatchIn(prefix) && !speech.containsMatchIn(suffix)) ->
                    DialogueKind.Thought
                crowd.containsMatchIn(prefix) || crowd.containsMatchIn(suffix) -> DialogueKind.Crowd
                continues -> previousDecision?.kind ?: DialogueKind.Ordinary
                else -> DialogueKind.Ordinary
            }
            if (!adjacent || scene.containsMatchIn(before) || before.length > 64 || kind != DialogueKind.Ordinary) {
                older = null
                last = null
                guesses = 0
                participants.clear()
            }
            val override = overrides[turn.ordinal]
            val explicit = when {
                turn.locked -> null
                override != null -> SpeakerDecision(override.name, group = override.group)
                turn.soundEffect -> null
                else -> matchRule(preceding, following)
            }
            val named = if (turn.locked || explicit != null || kind == DialogueKind.Crowd || turn.soundEffect) null
                else matchSpeaker(prefix, suffix) ?: matchVocalCue(prefix, suffix, participants)
                    ?: if (next?.line == turn.line && DialogueCues.linksHalves(turn.text, right)) {
                        matchSpeaker(right.trim(), "")
                    } else null
            val decision = when {
                turn.locked -> SpeakerDecision()
                explicit != null -> explicit
                turn.soundEffect -> SpeakerDecision()
                named != null -> named
                continues -> SpeakerDecision(previousDecision?.speaker, continuation = true, group = previousDecision?.group)
                participants.size == 1 && last != null && prev != null && turn.line == prev.line + 1 &&
                    before.isBlank() && following.isBlank() && DialogueCues.isMonologue(prev.text) &&
                    DialogueCues.isMonologue(turn.text) -> SpeakerDecision(last, continuation = true)
                participants.size == 2 && older != null && older != last &&
                    guesses < 2 && before.isBlank() &&
                    turn.text.length <= 48 && following.isBlank() ->
                    SpeakerDecision(older, inferred = true)
                else -> SpeakerDecision()
            }
            val result = if (kind == decision.kind) decision else decision.copy(kind = kind)
            previousDecision = result
            if (decision.continuation) return@mapIndexed result
            if (decision.speaker == null || kind != DialogueKind.Ordinary) {
                older = null
                last = null
            } else {
                participants += decision.speaker
                older = last
                last = decision.speaker
            }
            guesses = if (decision.inferred) guesses + 1 else 0
            result
        }
    }

    private fun matchRule(before: String, after: String): SpeakerDecision? {
        for (rule in rules) {
            val hit = rule.pattern.find(if (rule.after) after else before) ?: continue
            return SpeakerDecision(rule.speaker, rule.index, hit)
        }
        return null
    }

    // A voice cue alone must be distinctive. Gender alone cannot identify a speaker.
    private val vocalCue = Regex("""(?:声音|嗓音|声线|男声|女声|童声)""")

    private fun matchVocalCue(prefix: String, suffix: String, participants: Set<String>): SpeakerDecision? {
        if (voices.isEmpty()) return null
        val cue = listOf(prefix, suffix).singleOrNull { vocalCue.containsMatchIn(it) } ?: return null
        if (names.keys.any { it in cue }) return null
        val gender = when {
            "女声" in cue -> VoiceGender.FEMALE
            "男声" in cue -> VoiceGender.MALE
            else -> null
        }
        val age = when {
            "童声" in cue || "稚嫩" in cue -> VoiceAgeGroup.CHILD
            "苍老" in cue || "年迈" in cue -> VoiceAgeGroup.OLD
            "年轻" in cue || "青年" in cue -> VoiceAgeGroup.YOUNG
            "中年" in cue -> VoiceAgeGroup.MIDDLE
            else -> null
        }
        val scores = voices.mapValues { (name, info) ->
            if (participants.size >= 2 && name !in participants) return@mapValues 0
            if (gender != null && info.gender != null && gender != info.gender) return@mapValues 0
            val tags = info.tags.distinct().count { it.length >= 2 && it in cue }
            tags * 3 + (if (gender != null && gender == info.gender) 1 else 0) +
                (if (age != null && age == info.ageGroup) 2 else 0)
        }
        val best = scores.values.maxOrNull()?.takeIf { it >= 3 } ?: return null
        val winner = scores.entries.singleOrNull { it.value == best } ?: return null
        return SpeakerDecision(winner.key, evidence = cue)
    }

    private fun matchSpeaker(prefix: String, suffix: String): SpeakerDecision? {
        // A directly attached verb outranks a voice cue, then a more distant action.
        // Keep only the strongest evidence for each speaker so aliases do not add votes.
        val scores = mutableMapOf<String, Pair<Int, String>>()
        for (context in listOf(prefix, suffix)) {
            if (context.isBlank()) continue
            val thoughtVerb = thought.find(context)
            val speechVerb = speech.find(context)
            val verb = thoughtVerb ?: speechVerb ?: action.find(context)
            if (verb == null && !context.contains('的') && !context.endsWith("：") && !context.endsWith(":")) continue
            val subject = context.substring(0, verb?.range?.first ?: context.length)
            for ((name, speaker) in names) {
                val index = subject.lastIndexOf(name)
                if (index < 0) continue
                val lead = subject.substring(0, index).trimEnd()
                val tail = subject.substring(index + name.length).trim()
                val classifier = DialogueCues.classifierBeforeName.find(lead)
                if (classifier != null) {
                    // A classifier is a boundary only when this subject directly governs speech.
                    val before = lead.take(classifier.range.first).trimEnd()
                    if (tail.isNotEmpty() || speechVerb == null || thoughtVerb != null ||
                        describedListenerOrTopic.containsMatchIn(before)) continue
                } else if (listener.containsMatchIn(lead) ||
                    (subject.getOrNull(index - 1)?.isLetterOrDigit() == true && lead !in introductions)) continue
                val score = when {
                    voice.containsMatchIn(tail) -> 90
                    tail.startsWith("的话") || tail.startsWith("的回答") -> continue
                    verb != null && tail.isEmpty() -> 100
                    verb != null && tail.length <= 32 && !tail.endsWith("知") -> 80 - tail.length
                    context == prefix && (tail == "：" || tail == ":") -> 85
                    else -> continue
                }
                if (score > (scores[speaker]?.first ?: 0)) {
                    scores[speaker] = score to context
                }
            }
        }
        val best = scores.values.maxOfOrNull { it.first } ?: return null
        val winner = scores.entries.singleOrNull { it.value.first == best } ?: return null
        return SpeakerDecision(winner.key, evidence = winner.value.second)
    }
}

/** Counts the winning rule once per turn, before TTS chunking. */
internal data class SpeakerPreview(
    val rows: List<Pair<DialogueTurn, SpeakerDecision>>,
    val ruleHits: Map<Int, Int>,
    val voiced: Int,
) {
    val assigned = rows.count { it.second.speaker != null || it.second.group != null }
    val dialogueCount = rows.count { (turn, decision) -> !turn.soundEffect || decision.target != null }
    val coverage = if (dialogueCount == 0) 0 else assigned * 100 / dialogueCount

    companion object {
        fun summarize(
            rows: List<Pair<DialogueTurn, SpeakerDecision>>,
            activeIndexes: List<Int>,
            voicedSpeakers: Set<String>,
        ): SpeakerPreview {
            val hits = activeIndexes.associateWith { 0 }.toMutableMap()
            for ((_, decision) in rows) {
                val index = decision.ruleIndex ?: continue
                hits[index] = hits.getValue(index) + 1
            }
            return SpeakerPreview(rows, hits, rows.count { it.second.speaker in voicedSpeakers })
        }
    }
}
