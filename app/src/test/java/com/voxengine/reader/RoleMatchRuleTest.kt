package com.voxengine.reader

import org.junit.Assert.*
import org.junit.Test

class RoleMatchRuleTest {
    private val cast = RoleProfile(characters = listOf("秦轩", "石毅", "吴行之", "陈离", "魂明境长老", "三长老")
        .associateWith { RoleVoiceStyle(it) })

    private fun speakers(text: String): List<String?> =
        ReaderSpeechPlanner.build(text, true, cast, ReaderSynthesisOptions())
            .filter { it.speech.role == SpeechRole.DIALOGUE }.map { it.speech.character }

    @Test fun quantifiedSubjectsNeedAnImmediateSpeechVerb() {
        val cases = listOf(
            "一位魂明境长老笑道：“开始吧。”" to "魂明境长老",
            "这时一位秦轩说道：“出发。”" to "秦轩",
            "对面那位石毅答道：“等一下。”" to "石毅",
            "那边的几位魂明境长老问道：“何时？”" to "魂明境长老",
            "“好。”另一名石毅答道。" to "石毅",
            "那位秦轩，石毅说道：“人来了。”" to "石毅",
            "那位秦轩，他问道：“来吗？”" to null,
            "秦轩对那位石毅说：“走吧。”" to "秦轩",
            "说起那位秦轩说道：“走吧。”" to null,
            "关于一位秦轩说道：“走吧。”" to null,
            "提到另一位秦轩说道：“走吧。”" to null,
            "一位十三长老说道：“走吧。”" to null,
            "那位秦轩点头：“好。”" to null,
            "那位秦轩心想：“还早。”" to null,
        )
        for ((source, expected) in cases) assertEquals(source, listOf(expected), speakers(source))
    }

    @Test fun aliasesResolveOnlyWithinTheirBookAndOnlyAsTheSpeaker() {
        for ((name, alias) in listOf("顾兰" to "值班护士", "杜衡" to "边关守将", "叶青" to "舰队领航员")) {
            val profile = RoleProfile(characters = mapOf(name to RoleVoiceStyle("音色", aliases = alias)))
            fun speaker(text: String) = ReaderSpeechPlanner.preview(text, profile).rows.single().second.speaker
            for (prefix in listOf("一位", "另一名", "那边的几位", "这时一名", "那位")) {
                val subject = prefix + alias
                val source = "${subject}问道：“准备好了吗？”"
                assertEquals(name, speaker(source))
                assertNull(speaker("他对${subject}说道：“到了。”"))
                assertNull(speaker("说起$subject，他说道：“到了。”"))
                assertNull(ReaderSpeechPlanner.preview(source, cast).rows.single().second.speaker)
            }
        }
    }

    @Test fun inscriptionsAndInlineEmphasisKeepUnmarkedRepliesIntact() {
        val references = listOf(
            "他看见了牌位。\n「高天上圣大慈仁者明光大天尊玄穹高启明仙帝」",
            "灵位上的“高天上圣大慈仁者明光大天尊玄穹高启明仙帝”已经褪色。",
            "他看着牌位，心里默念：「高天，上圣，大慈，仁者，明光大天尊，玄穹高」",
            "他对“以退为进”的说法深信不疑。",
            "文中将「登高望远之意」单独标出。",
            "车站的告示牌。\n“本次列车将改由东站台出发”",
            "她走近那块纪念碑。\n她默读：“江河，星辰，山川，四季”",
            "他用“供需平衡”概括市场变化。",
        )
        for (source in references) assertEquals(source, emptyList<String>(), speakers(source))
        for (source in listOf("“嗯。”", "“好！”", "“参见仙帝！”", "牌位。\n“别动！”", "“走吧”他说道。", "他对着碑文说道：“参见仙帝！”")) {
            assertEquals(source, 1, speakers(source).size)
        }
        assertEquals(2, speakers("“嗯。”“好！”").size)
        assertEquals(1, speakers("他望着纪念碑。\n“我以后一定会回来的。”").size)
        assertEquals(1, speakers("他看着告示牌说：“今天我们一起去听音乐会”").size)
        assertEquals(1, speakers("他望着纪念碑。\n“我以后一定会回来这里看你”他说道。").size)
    }

    @Test fun chapterAttribution() {
        val cases = listOf(
            "秦轩对众人说：“稍等！”" to listOf("秦轩"),
            "大家看向秦轩，秦轩开口道：“出发！”" to listOf("秦轩"),
            "众人齐声答道：“遵命！”" to listOf(null),
            "“原来如此。”秦轩心中暗道。" to listOf("秦轩"),
            "“别出声。”石毅在心里想道。" to listOf("石毅"),
            "秦轩和石毅异口同声道：“好！”" to listOf(null),
            "秦轩问道：“去哪？”石毅答道：“城里。”陈离问道：“几时？”“明早。”" to
                listOf("秦轩", "石毅", "陈离", null),
            "秦轩问道：“去哪？”\n石毅答道：“城里。”\n\n“何时？”" to listOf("秦轩", "石毅", null),
            "秦轩说：“第一句。\n第二句。\n第三句。”" to listOf("秦轩", "秦轩", "秦轩"),
            "秦轩说：“第一句。\n第二句。”" to listOf("秦轩", "秦轩"),
            "秦轩说道：“我看见石毅。”\n“秦轩，你好。”" to listOf("秦轩", null),
            "“走吧。”秦轩说道。石毅问道：“去哪？”" to listOf("秦轩", "石毅"),
            "听到陈离的话语，秦轩苦笑：“走吧。”" to listOf("秦轩"),
            "秦轩看着吴行之，吴行之说道：“走吧。”" to listOf("吴行之"),
            "“好”石毅答道。" to listOf("石毅"),
            "秦轩问道：“去哪？”\n石毅心想：“不好。”\n“真的吗？”" to listOf("秦轩", "石毅", null),
            "秦轩对着吴行之问道：“到了吗？”" to listOf("秦轩"),
            "对着吴行之问道：“到了吗？”" to listOf(null),
            "听到陈离的话语，秦轩苦笑道：“走吧。”" to listOf("秦轩"),
            "“秦轩，你来了！”“怎么了？”" to listOf(null, null),
            "“走吧。”过了好一会儿，石毅才抬眸，缓缓开口道。" to listOf("石毅"),
            "“走吧。”\n石毅低声道。" to listOf("石毅"),
            "“走吧。”这时，秦轩的声音从房门响起。" to listOf("秦轩"),
            "秦轩问道：  「走吗？」" to listOf("秦轩"),
            "秦轩问道：\n「走吗？」" to listOf("秦轩"),
            "秦轩问道：“去哪？”石毅答道：“城里。”『何时？』“明早。”" to
                listOf("秦轩", "石毅", "秦轩", "石毅"),
            "秦轩问道：“去哪？”\n石毅答道：“城里。”\n“何时？”\n“明早。”\n“还有谁？”" to
                listOf("秦轩", "石毅", "秦轩", "石毅", null),
            "秦轩问道：“去哪？”\n石毅答道：“城里。”\n***\n“何时？”" to listOf("秦轩", "石毅", null),
            "秦轩说道：“走吧。”众人齐声喊道：“好！”" to listOf("秦轩", null),
            "“冷吗？”\n秦轩答道：“还好。”" to listOf(null, "秦轩"),
            "“其实。”秦轩清了下嗓子，开口说道：“还有一个办法。”" to listOf("秦轩", "秦轩"),
            "“不过，”石毅接着说：“再等等。”" to listOf("石毅", "石毅"),
            "“说完了。”说完，她看向秦轩：“走吧。”" to listOf(null, null),
            "“不服气？”石毅笑道：“你宗？呸！”" to listOf(null, "石毅"),
            "“池水”\n“启明仙帝”\n“登仙令？”\n“你好”" to listOf(null),
            "“站住”\n“师父”\n“再等等”\n“Stop”" to listOf(null, null, null, null),
            "秦轩说：\n“池水”" to listOf("秦轩"),
            "“池水”\n石毅说道。" to listOf("石毅"),
        )
        cases.forEach { (text, expected) -> assertEquals(text, expected, speakers(text)) }
    }

    @Test fun longMonologuesContinueButShortRepliesAndSceneBreaksDoNot() {
        val paragraph = "“${"他解释了事情经过。".repeat(8)}”"
        val lecture = "秦轩说道：" + List(32) { paragraph }.joinToString("\n")
        assertEquals(List(32) { "秦轩" }, speakers(lecture))
        assertEquals(listOf("秦轩", null), speakers("秦轩说道：$paragraph\n“真的吗？”"))
        assertEquals(listOf("秦轩", null), speakers("秦轩说道：$paragraph\n\n$paragraph"))
        val thoughts = ReaderSpeechPlanner.preview("“我所思，我所念，我所求……”\n“不，我在瞎想什么呢！”\n秦轩暗自思忖：“是谁？”", cast)
        assertTrue(thoughts.rows.all { it.second.kind == DialogueKind.Thought })
        assertEquals("秦轩", thoughts.rows.last().second.speaker)
    }

    @Test fun exclusionsUseTheSameContextAndPreserveRulePriority() {
        val json = """[{"character":"陈离","pattern":"陈离","notPattern":"听到陈离|对着陈离"},{"character":"秦轩","pattern":"秦轩"}]"""
        val profile = RoleProfileJson.import(json, cast)
        val restored = RoleProfileJson.import(RoleProfileJson.serialize(profile))
        assertEquals(profile, restored)
        val report = ReaderSpeechPlanner.preview("听到陈离的话，秦轩说：“好！”\n陈离点头：“走吧！”", restored)
        assertEquals(listOf("秦轩", "陈离"), report.rows.map { it.second.speaker })
        assertEquals(listOf(1, 0), report.rows.map { it.second.ruleIndex })
        assertTrue(runCatching { RoleProfileJson.import(json.replace("听到陈离|对着陈离", "["), cast) }.isFailure)
    }

    @Test fun fallbackVoicesSurviveRoundTripAndPlaybackChunking() {
        val configured = cast.copy(
            dialogue = RoleVoiceStyle("默认对白"),
            unknownVoice = "未知",
            crowdVoice = "合声",
            thoughtVoice = "内心",
        )
        val profile = RoleProfileJson.import(RoleProfileJson.serialize(configured))
        assertEquals(configured, profile)
        assertTrue(profile.assignedVoices().containsAll(listOf("未知", "合声", "内心")))
        val text = "“谁？”\n众人齐声答道：“" + "来了！".repeat(110) + "”\n他心想：“不对。”\n秦轩心想：“走吧。”"
        val chunks = ReaderSpeechPlanner.build(text, true, profile, ReaderSynthesisOptions(chunkChars = 180))
            .map { it.speech }.filter { it.role == SpeechRole.DIALOGUE }
        assertTrue(chunks.size > 4)
        assertEquals("未知", profile.voiceFor(chunks.first(), "主音色"))
        assertTrue(chunks.drop(1).dropLast(2).all { profile.voiceFor(it, "主音色") == "合声" })
        assertEquals("内心", profile.voiceFor(chunks[chunks.lastIndex - 1], "主音色"))
        assertEquals("秦轩", profile.voiceFor(chunks.last(), "主音色"))
        assertEquals("未知", profile.copy(crowdVoice = null).voiceFor(chunks[1], "主音色"))
        assertEquals("默认对白", profile.copy(crowdVoice = null, unknownVoice = null).voiceFor(chunks[1], "主音色"))
        assertEquals("主音色", RoleProfile().voiceFor(chunks[1], "主音色"))
    }

    @Test fun groupAndThoughtDoNotBecomeInferredSpeakers() {
        val text = "秦轩说：“走！”石毅说：“好！”“等等！”众人齐声喊道。\n“走错了。”他暗道。"
        val report = ReaderSpeechPlanner.preview(text, cast)
        assertEquals(listOf(DialogueKind.Crowd, DialogueKind.Thought), report.rows.takeLast(2).map { it.second.kind })
        assertTrue(report.rows.takeLast(2).all { it.second.speaker == null })
        val rule = RoleMatchRule("秦轩", "众人齐声", afterDialogue = true)
        val overridden = ReaderSpeechPlanner.preview(text, cast.copy(matchRules = listOf(rule)))
        assertEquals("秦轩", overridden.rows[2].second.speaker)
    }

    @Test fun longDialogueCountsOnceAndKeepsItsSpeakerAcrossChunks() {
        val profile = cast.copy(matchRules = listOf(RoleMatchRule("石毅", "门外")))
        val text = "门外传来声音：“" + "还在等你。".repeat(120) + "”"
        val chunks = ReaderSpeechPlanner.build(text, true, profile, ReaderSynthesisOptions(chunkChars = 180))
        val spoken = chunks.filter { it.speech.role == SpeechRole.DIALOGUE }
        assertTrue(spoken.size > 1)
        assertTrue(spoken.all { it.speech.character == "石毅" })
        assertEquals(text, chunks.joinToString("") { it.speech.text })
        val preview = ReaderSpeechPlanner.preview(text, profile)
        assertEquals(1, preview.assigned)
        assertEquals(mapOf(0 to 1), preview.ruleHits)
    }

    @Test fun previewMatchesPlaybackBeforeChunkingAndCountsOnlyWinningRules() {
        val rules = listOf(
            RoleMatchRule("陈离", "石毅", enabled = false),
            RoleMatchRule("秦轩", "石毅"),
            RoleMatchRule("吴行之", "石毅"),
            RoleMatchRule("陈离", "转身", afterDialogue = true),
        )
        val profile = cast.copy(matchRules = rules, characters = cast.characters + ("陈离" to RoleVoiceStyle()))
        val content = "石毅说道：“石毅来了。”\n“知道了。”\n他转身离开。"
        val result = ReaderSpeechPlanner.preview(content, profile)
        val actual = ReaderSpeechPlanner.build(content, true, profile, ReaderSynthesisOptions())
            .filter { it.speech.role == SpeechRole.DIALOGUE }.map { it.speech.character }
        assertEquals(listOf("秦轩", "陈离"), actual)
        assertEquals(actual, result.rows.map { it.second.speaker })
        assertEquals(mapOf(1 to 1, 2 to 0, 3 to 1), result.ruleHits)
        assertEquals(listOf("石毅", "转身"), result.rows.map { it.second.evidence })
        assertEquals(1, result.voiced)
        assertEquals(2, result.assigned)
    }

    @Test fun importLegadoRulesPreservesVoicesAndCreatesMissingCharacters() {
        val current = RoleProfile(
            narration = RoleVoiceStyle("旁白"),
            characters = mapOf("张三" to RoleVoiceStyle("苏打"))
        )
        val json = List(501) { """{"character":"李四","pattern":"小李$it"}""" }.joinToString(",", "[", "]")
        val imported = RoleProfileJson.import(json, current)
        assertEquals(current.narration, imported.narration)
        assertEquals("苏打", imported.characters["张三"]?.voice)
        assertTrue(imported.characters.getValue("李四").isEmpty())
        assertEquals(501, imported.matchRules.size)
        assertEquals(imported, RoleProfileJson.import(RoleProfileJson.serialize(imported)))
        assertEquals(imported.copy(matchRules = emptyList()), RoleProfileJson.import("[]", imported))
    }

    @Test fun aliasesResolveOnlyWhenUnambiguous() {
        val profile = RoleProfile(characters = mapOf(
            "秦轩" to RoleVoiceStyle("苏打", aliases = "清玄、师兄"),
            "石毅" to RoleVoiceStyle("冰糖", aliases = "师兄")
        ))
        val chunks = ReaderSpeechPlanner.build("清玄说道：“你好。”\n师兄说道：“是我。”", true, profile, ReaderSynthesisOptions())
        assertEquals(listOf("秦轩", null), chunks.filter { it.speech.role == SpeechRole.DIALOGUE }.map { it.speech.character })
    }

    @Test fun aliasRuleOverridesDefaultAndPreservesText() {
        val text = "小张握紧拳头：\u201c我不答应！\u201d"
        val segments = RoleSegmenter.segment(text, setOf("张三"), listOf(RoleMatchRule("张三", "小张.*")))
        assertEquals("张三", segments.last().character)
        assertEquals(text, segments.joinToString("") { it.text })
    }

    @Test fun afterDialogueRulesAndDisabledRules() {
        val text = "\u201c可以。\u201d张公子点头。"
        val rules = listOf(RoleMatchRule("张三", "张公子.*", afterDialogue = true))
        assertEquals("张三", RoleSegmenter.segment(text, setOf("张三"), rules).first().character)
        assertNull(RoleSegmenter.segment(text, setOf("张三"), rules.map { it.copy(enabled = false) }).first().character)
    }

    @Test fun oldProfilesAndRulesRoundTrip() {
        assertTrue(RoleProfileJson.parse("{\"characters\":{\"张三\":{\"voice\":\"苏打\"}}}").matchRules.isEmpty())
        val profile = RoleProfile(characters = mapOf("张三" to RoleVoiceStyle("苏打")), matchRules = listOf(RoleMatchRule("张三", "小张.*")))
        assertEquals(profile, RoleProfileJson.import(RoleProfileJson.serialize(profile)))
    }

    @Test fun invalidImportCannotEraseConfiguration() {
        for (json in listOf("{}", "{\"characters\":null}", "{\"matchRules\":[{\"character\":\"张三\",\"pattern\":\"[\"}]}")) {
            assertTrue(runCatching { RoleProfileJson.import(json) }.isFailure)
        }
    }
}
