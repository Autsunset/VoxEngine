package com.voxengine.reader

import org.junit.Assert.*
import org.junit.Test

class RoleMatchRuleTest {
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
