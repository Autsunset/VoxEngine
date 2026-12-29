package com.voxengine.reader

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.voxengine.data.*
import com.voxengine.engine.VoiceInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ChapterAttributionTest {
    private val profile = RoleProfile(
        characters = mapOf("甲" to RoleVoiceStyle("冰糖", aliases = "师姐"), "乙" to RoleVoiceStyle("苏打")),
        matchRules = listOf(RoleMatchRule("甲", "门外")),
    )
    private val voices = listOf(
        VoiceInfo("冰糖", "冰糖", "private", gender = "female", ageGroup = "young", tags = listOf("清冷")),
        VoiceInfo("苏打", "苏打", "private", gender = "male", ageGroup = "old"),
    )
    private val dao = MemoryDao()
    private val config = AttributionSettings(enabled = true, model = "chat")
    private val roster = AttributionRoster(profile, voices)
    private val text = "门外：“出发吗？”\n“走吧。”"
    private fun service(
        options: AttributionSettings = config,
        book: String = "book",
        cast: AttributionRoster = roster,
    ) = ChapterAttribution(dao, book, cast, options)

    @Test fun disabledAndCacheInvalidation() = runTest {
        assertFalse(AttributionSettings().enabled)
        val off = service(config.copy(enabled = false))
        val normal = service()
        assertEquals(0, off.run(0, text) { error("disabled") })
        assertEquals(1, normal.run(0, text) { mapOf(1 to AiSpeaker("乙", 0.6)) })
        assertEquals(0, normal.run(0, text) { error("hit") })
        assertEquals("乙", normal.review(0, text).preview.rows.last().second.speaker)
        assertNull(off.review(0, text).preview.rows.last().second.speaker)
        assertEquals(0, service(config.copy(threshold = 0.7f)).plan(0, text).size)
        assertNull(service(config.copy(threshold = 0.7f)).review(0, text).preview.rows.last().second.speaker)
        assertEquals(1, normal.plan(0, text + "啊").size)
        assertEquals(1, service(book = "another").plan(0, text).size)
        assertEquals(1, service(config.copy(model = "other")).plan(0, text).size)
        assertEquals(1, service(cast = AttributionRoster(profile, emptyList())).plan(0, text).size)
        assertEquals(1, service(cast = AttributionRoster(profile.copy(matchRules = emptyList()), voices)).plan(0, text).size)
    }

    @Test fun manualWinsAndSurvivesCacheClearAndReassignment() = runTest {
        val service = service(config.copy(onlyUnknown = false))
        service.run(0, text) { mapOf(0 to AiSpeaker("乙", 0.9)) }
        val first = service.review(0, text)
        assertEquals("乙", first.preview.rows.first().second.speaker)
        service.correct(first, 0, "甲")
        assertEquals("甲", service.review(0, text).preview.rows.first().second.speaker)
        assertEquals(SpeakerEvaluation(1, 1, 0), service.review(0, text).evaluation)
        service.clear()
        service.run(0, text) { prompt ->
            assertEquals(setOf(1), prompt.turns)
            mapOf(1 to AiSpeaker("乙", 0.85))
        }
        val result = service.review(0, text)
        assertEquals(SpeakerEvaluation(1, 1, 1), result.evaluation)
        val spoken = ReaderSpeechPlanner.build(text, true, profile, ReaderSynthesisOptions(), roster.metadata, result.assignments.speakers)
        assertEquals(listOf("甲", "乙"), spoken.filter { it.speech.role == SpeechRole.DIALOGUE }.map { it.speech.character })
        assertEquals(1, dao.samples("book").size)
        assertTrue(service.review(0, "“新章。”").assignments.manual.isEmpty())
        service.correct(result, 0, null)
        assertTrue(dao.samples("book").isEmpty())
    }

    @Test fun sameChapterConcurrentRequestsAndEmptyHit() = runTest {
        val jobs = List(2) {
            async { service().run(0, text) { yield(); emptyMap() } }
        }
        assertEquals(1, jobs.sumOf { it.await() })
        assertTrue(service().plan(0, text).isEmpty())
    }

    @Test fun promptsBoundedAndIndexedBeforeChunking() = runTest {
        val subject = text + "\n" + "“${"正文".repeat(600)}”\n".repeat(10)
        val prompts = service(config.copy(maxChars = 1000)).plan(0, subject)
        assertTrue(prompts.size > 1)
        assertEquals((1..11).toList(), prompts.flatMap { it.turns })
        prompts.forEach { prompt ->
            assertTrue(prompt.chars <= 1000)
            assertFalse("private" in prompt.content)
            assertTrue("清冷" in prompt.content && "师姐" in prompt.content)
            val turns = JsonParser.parseString(prompt.content).asJsonObject.getAsJsonArray("turns")
            assertEquals(prompt.turns.toList(), turns.map { it.asJsonObject["i"].asInt })
        }
        val service = service(config.copy(maxChars = 1000))
        var count = 0
        try {
            service.run(0, subject) {
                if (++count == 2) throw CancellationException()
                emptyMap()
            }
            fail()
        } catch (_: CancellationException) {
            assertEquals(2, count)
        }
        assertEquals(prompts, service.plan(0, subject))
    }

    @Test fun strictJsonOnlyAcceptsRequestedCandidates() {
        val json = """{"items":[{"i":1,"speaker":"甲","confidence":0.86},
            {"i":2,"speaker":"陌生人","confidence":0.98},{"i":3,"speaker":null,"confidence":0.1},
            {"i":4,"speaker":"乙","confidence":1.3},{"i":5,"speaker":"乙","confidence":0.9}]}"""
        val result = AttributionJson.parse(json, (1..4).toSet(), profile.characters.keys)
        assertEquals(mapOf(1 to AiSpeaker("甲", 0.86)), result)
        assertEquals(result, AttributionJson.parse(AttributionJson.encode(result), null, profile.characters.keys))
        for (invalid in listOf("{}", "{items:[]}", "bad", json + " extra", json.replace("0.86", "\"0.86\""))) {
            assertTrue(runCatching { AttributionJson.parse(invalid, null, profile.characters.keys) }.isFailure)
        }
    }

    @Test fun retriesOnceAndPropagatesCancellation() = runTest {
        val prompt = service().plan(0, text).single()
        val valid = Gson().toJson(mapOf("choices" to listOf(mapOf("message" to mapOf(
            "content" to """{"items":[{"i":1,"speaker":"乙","confidence":0.91}]}""",
        )))))
        var count = 0
        val reply = AttributionClient.retryOnce(prompt) {
            if (++count == 1) "illegal" else valid
        }
        assertEquals("乙", reply[1]?.name)
        for (failure in listOf(IOException(), CancellationException(), AttributionFailure("401"))) {
            count = 0
            val thrown = runCatching {
                AttributionClient.retryOnce(prompt) { count++; throw failure }
            }.exceptionOrNull()
            assertEquals(if (failure is IOException) 2 else 1, count)
            if (failure is CancellationException) assertSame(failure, thrown)
            else assertTrue(thrown is AttributionFailure)
        }
    }

    @Test fun voiceCuesAreConservativeAndSoundEffectsBreakAlternation() {
        fun speakers(input: String, cast: List<VoiceInfo> = voices) =
            ReaderSpeechPlanner.preview(input, profile, AttributionRoster(profile, cast).metadata).rows.map { it.second.speaker }
        assertEquals(listOf("甲"), speakers("清冷的嗓音响起：“是我。”"))
        assertEquals(listOf("乙"), speakers("“别动。”苍老的男声响起。"))
        assertEquals(listOf(null), speakers("一个女声响起：“走吧。”"))
        assertEquals(listOf(null), speakers("清冷的声音响起：“走吧。”", voices.map { it.copy(tags = listOf("清冷")) }))
        assertEquals(listOf("甲", "乙", null), speakers("甲说：“走！”乙说：“好！”“砰！”"))
    }

    @Test fun endpointSupportsRootVersionAndFullUrl() {
        val url = "https://api.deepseek.com/v1/chat/completions"
        for (base in listOf("https://api.deepseek.com", "https://api.deepseek.com/v1/", url)) {
            assertEquals(url, AttributionClient.endpoint(base))
        }
        assertNull(AttributionClient.endpoint("http://example.org/"))
    }

    @Test fun chatCompletionRetriesTransientResponsesAndCachesOnlyValidatedResults() = runTest {
        val replies = listOf(429, 503, 200, 401)
        for (status in replies) {
            val chapter = service(book = "case-$status")
            var attempts = 0
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                assertEquals("Bearer fixture", request.header("Authorization"))
                assertEquals("/v1/chat/completions", request.url.encodedPath)
                val buffer = Buffer()
                request.body!!.writeTo(buffer)
                val body = JsonParser.parseString(buffer.readUtf8()).asJsonObject
                assertEquals("chat", body["model"].asString)
                val messages = body.getAsJsonArray("messages")
                val input = JsonParser.parseString(messages[1].asJsonObject["content"].asString).asJsonObject
                assertEquals(1, input.getAsJsonArray("turns").single().asJsonObject["i"].asInt)
                val first = ++attempts == 1
                val content = if (first) "{broken" else """{"items":[{"i":1,"speaker":"乙","confidence":0.8}]}"""
                val envelope = Gson().toJson(mapOf("choices" to listOf(mapOf("message" to mapOf("content" to content)))))
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(if (first) status else 200).message("fixture").body(envelope.toResponseBody()).build()
            }.build()
            val result = runCatching {
                chapter.run(0, text) { AttributionClient.assign(config, "fixture", it, client) }
            }
            if (status == 401) {
                assertTrue(result.exceptionOrNull() is AttributionFailure)
                assertEquals(1, attempts)
                assertNull(chapter.review(0, text).assignments.ai)
            } else {
                assertEquals(1, result.getOrThrow())
                assertEquals(2, attempts)
                assertEquals("乙", chapter.review(0, text).assignments.speakers[1]?.name)
            }
        }
    }

    private val extra = RoleGroup.slots.getValue("male_middle").copy(tags = listOf("掌柜"), voice = "白桦")
    private val withExtras = profile.copy(unknownVoice = "冰糖").withGroup(extra)

    @Test fun groupsAreAnonymousAndNeverReceiveRejectedNames() = runTest {
        val cast = AttributionRoster(withExtras, voices)
        val chapter = service(config.copy(onlyUnknown = false), cast = cast)
        val source = List(7) { "门外：“这是第${it}句。”" }.joinToString("\n")
        val json = """{"items":[
            {"i":0,"speaker":"乙","group":"male_middle","confidence":0.6},
            {"i":1,"speaker":"乙","group":"male_middle","confidence":0.5},
            {"i":2,"speaker":null,"group":"male_middle","confidence":0.4},
            {"i":3,"speaker":null,"group":"male_middle","confidence":0.39},
            {"i":4,"speaker":null,"group":"invalid","confidence":0.95},
            {"i":5,"speaker":null,"group":"passerby_unknown","confidence":0.5},
            {"i":6,"speaker":null,"confidence":0.36}]}"""
        chapter.run(0, source) { prompt ->
            val body = JsonParser.parseString(prompt.content).asJsonObject
            val slots = body.getAsJsonArray("groups")
            assertTrue(slots.all { !it.asJsonObject.has("name") && !it.asJsonObject.has("voice") })
            assertTrue(slots.toString().contains("掌柜"))
            assertEquals(profile.characters.keys, prompt.candidates)
            AttributionJson.parse(json, prompt.turns, prompt.candidates, prompt.groups)
        }
        val review = chapter.review(0, source)
        assertEquals(setOf(0, 2, 5), review.assignments.speakers.keys)
        assertEquals(listOf("乙", "甲", null, "甲", "甲", null, "甲"), review.preview.rows.map { it.second.speaker })
        val chunks = ReaderSpeechPlanner.build(source, true, withExtras, ReaderSynthesisOptions(), cast.metadata,
            review.assignments.speakers).filter { it.speech.role == SpeechRole.DIALOGUE }
        assertEquals("白桦", withExtras.voiceFor(chunks[2].speech, "主音色"))
        assertEquals("冰糖", withExtras.voiceFor(chunks[5].speech, "主音色"))
        val stricter = service(config.copy(onlyUnknown = false, groupThreshold = 0.55f), cast = cast)
        assertEquals(setOf(0), stricter.review(0, source).assignments.speakers.keys)
        assertTrue(stricter.plan(0, source).isEmpty())
        assertNotEquals(cast.cacheKey(config), AttributionRoster(withExtras.withGroup(extra.copy(tags = listOf("书生"))), voices).cacheKey(config))
        assertTrue(AttributionJson.parse(json, null, emptySet()).isEmpty())
        assertFalse(service().plan(0, text).single().content.contains("\"groups\""))
    }

    @Test fun manualGroupsSurviveCacheAndUseOriginalOrdinalsAcrossReferences() = runTest {
        val chapter = service(cast = AttributionRoster(withExtras, voices))
        val source = "他翻开《红尘》，看见【序言】和“启明仙帝”。\n“${"走吧。".repeat(200)}”"
        val review = chapter.review(0, source)
        assertEquals(3, review.preview.rows.single().first.ordinal)
        chapter.correct(review, 0, null, extra.id)
        assertEquals(3, dao.samples("book").single().turn)
        assertEquals(extra.id, dao.samples("book").single().groupId)
        assertTrue(chapter.plan(0, source).isEmpty())
        chapter.clear()
        val off = service(config.copy(enabled = false), cast = AttributionRoster(withExtras, voices))
        val corrected = off.review(0, source)
        assertEquals(extra.id, corrected.preview.rows.single().second.group)
        val chunks = ReaderSpeechPlanner.build(source, true, withExtras, ReaderSynthesisOptions(chunkChars = 180),
            overrides = corrected.assignments.speakers)
        assertEquals(source.replace("\n", ""), chunks.joinToString("") { it.speech.text })
        val dialogue = chunks.filter { it.speech.role == SpeechRole.DIALOGUE }
        assertTrue(dialogue.size > 1)
        assertTrue(dialogue.all { withExtras.voiceFor(it.speech, "主音色") == "白桦" })
        chapter.correct(corrected, 0, null)
        assertEquals(setOf(3), chapter.plan(0, source).single().turns)
    }

    @Test fun newNamesRequireConfirmationAndDoNotFallThroughToExtras() = runTest {
        val cast = AttributionRoster(withExtras, voices)
        val chapter = service(cast = cast)
        val msg = """{"items":[{"i":1,"speaker":null,"newName":"周师叔","gender":"male",
            "ageGroup":"middle","group":"male_middle","confidence":0.83}]}"""
        chapter.run(0, text) { AttributionJson.parse(msg, it.turns, it.candidates, it.groups) }
        val review = chapter.review(0, text)
        val suggestion = review.assignments.ai!!.getValue(1).suggestion!!
        assertEquals("周师叔", suggestion.name)
        assertEquals("白桦", suggestion.voice(withExtras))
        assertNull(review.preview.rows[1].second.target)
        assertTrue(chapter.plan(0, text).isEmpty())
        assertTrue(runCatching { chapter.confirmSuggestion(review, 1, "主音色") { false } }.isFailure)
        assertTrue(dao.edits.isEmpty())
        var updated = withExtras
        chapter.confirmSuggestion(review, 1, "主音色") { next ->
            updated = next
            true
        }
        assertEquals("白桦", updated.characters[suggestion.name]?.voice)
        val after = service(cast = AttributionRoster(updated, voices)).review(0, text)
        assertEquals("周师叔", after.preview.rows[1].second.speaker)
        assertTrue(after.assignments.ai!!.isEmpty())
    }

    @Test fun acceptingSuggestionsKeepsOtherPredictionsAcrossChaptersAndPreservesCacheBoundaries() = runTest {
        var current = withExtras
        fun book(name: String = "book") = service(book = name, cast = AttributionRoster(current, voices))
        val source = "“大门开了。”\n“请进。”\n“慢走。”"
        val suggestions = listOf("周师叔", "三长老")
        val group = AiSpeaker(null, 0.46, group = extra.id)
        book().run(0, source) {
            mapOf(
                0 to AiSpeaker(null, 0.85, suggestion = SpeakerSuggestion(suggestions[0], "male", "middle")),
                1 to AiSpeaker(null, 0.85, suggestion = SpeakerSuggestion(suggestions[1], "male", "middle")),
                2 to group,
            )
        }
        book().run(1, text) { mapOf(1 to group) }
        book("other").run(0, source) { mapOf(2 to group) }
        for (i in suggestions.indices) {
            val chapter = book()
            val review = chapter.review(0, source)
            assertEquals(suggestions[i], review.assignments.ai?.get(i)?.suggestion?.name)
            chapter.confirmSuggestion(review, i, "主音色") { updated ->
                current = updated
                true
            }
            assertEquals(extra.id, book().review(0, source).preview.rows[2].second.group)
            assertEquals(extra.id, book().review(1, text).preview.rows[1].second.group)
            assertTrue(book().plan(0, source).isEmpty())
        }
        assertEquals(suggestions, book().review(0, source).preview.rows.take(2).map { it.second.speaker })
        assertEquals(3, dao.cache.size)
        assertNull(book("other").review(0, source).assignments.ai)
        current = current.withGroup(extra.copy(voice = "苏打"))
        val changed = book().review(0, source)
        assertNull(changed.assignments.ai)
        assertTrue(changed.preview.rows[2].second.inferred)
        assertEquals(setOf(1), book().plan(1, text).single().turns)
    }

    @Test fun confirmingOnceBindsQualifiedMatchesAcrossTheBookAndLeavesManualChoicesAlone() = runTest {
        val chapter = service(cast = AttributionRoster(withExtras, voices))
        val source = "“头一句。”\n“跟着我。”\n“在这里。”\n“这边走。”"
        val suggestion = SpeakerSuggestion("三长老", "male", "middle")
        chapter.run(0, source) {
            mapOf(
                0 to AiSpeaker(null, 0.75, suggestion = suggestion),
                1 to AiSpeaker(null, 0.80, suggestion = suggestion),
                2 to AiSpeaker(null, 0.85, suggestion = suggestion),
                3 to AiSpeaker(null, 0.72, suggestion = SpeakerSuggestion("四长老")),
            )
        }
        chapter.run(1, source) {
            mapOf(
                0 to AiSpeaker(null, 0.68, suggestion = suggestion),
                1 to AiSpeaker(null, 0.56, suggestion = suggestion),
                2 to AiSpeaker(null, 0.97, suggestion = suggestion),
                3 to AiSpeaker(null, 0.96, suggestion = suggestion),
            )
        }
        val second = chapter.review(1, source)
        chapter.correct(second, 2, "甲")
        chapter.correct(second, 3, null, extra.id)
        var changed = withExtras
        val review = chapter.review(0, source)
        val proposal = review.proposals.single { it.suggestion.name == "三长老" }
        assertEquals(2, review.proposals.size)
        assertEquals(3, proposal.count)
        assertEquals(2, proposal.turn)
        chapter.confirmSuggestion(review, proposal.turn, "默认") { changed = it; true }
        val updated = service(cast = AttributionRoster(changed, voices))
        val first = updated.review(0, source)
        assertEquals(listOf("三长老", "三长老", "三长老"), first.preview.rows.take(3).map { it.second.speaker })
        assertEquals(setOf(2), first.assignments.manual.keys)
        assertEquals("四长老", first.assignments.ai?.get(3)?.suggestion?.name)
        val next = updated.review(1, source)
        assertEquals("三长老", next.assignments.speakers[0]?.name)
        assertNull(next.assignments.speakers[1])
        assertEquals("甲", next.assignments.speakers[2]?.name)
        assertEquals(extra.id, next.assignments.speakers[3]?.group)
        assertTrue(updated.plan(1, source).isEmpty())
        val spoken = ReaderSpeechPlanner.build(source, true, changed, ReaderSynthesisOptions(), overrides = first.assignments.speakers)
        assertTrue(spoken.take(3).all { changed.voiceFor(it.speech, "默认") == "白桦" })
        val off = service(config.copy(enabled = false), cast = AttributionRoster(changed, voices))
        assertEquals(setOf(2), off.review(0, source).assignments.speakers.keys)
    }

    @Test fun genericTitlesCannotBecomeCharactersOrRescueLowConfidenceGuesses() = runTest {
        val chapter = service(cast = AttributionRoster(withExtras, voices))
        val source = List(9) { "“进来吧。”" }.joinToString("\n")
        val names = listOf("各位魂明境长老", "一位魂明境长老", "七位魂明境长老", "魂明境长老", "宋师叔", "楠香", "三长老", "一名弟子", "某些考生")
        fun answers() = names.mapIndexed { i, name ->
            i to AiSpeaker(null, if (i == 7) 0.52 else 0.87, suggestion = SpeakerSuggestion(name, "male", "middle"))
        }.toMap()
        chapter.run(0, source) { answers() }
        val result = chapter.review(0, source).assignments.ai!!
        assertEquals(listOf("宋师叔", "楠香", "三长老"), result.values.mapNotNull { it.suggestion?.name })
        assertEquals(RoleGroup.CROWD, result[0]?.group)
        assertEquals(extra.id, result[1]?.group)
        assertEquals(RoleGroup.CROWD, result[2]?.group)
        assertEquals(extra.id, result[3]?.group)
        assertNull(result[7])
        assertEquals(RoleGroup.CROWD, result[8]?.group)
        val disabledGroups = service()
        disabledGroups.run(0, source) { answers() }
        assertEquals(setOf(4, 5, 6), disabledGroups.review(0, source).assignments.ai!!.keys)
    }

    @Test fun version1229SuggestionsRecoverOnUpgradeEvenAfterAcceptance() = runTest {
        val original = AttributionRoster(withExtras, voices)
        val source = "“准备进站。”\n“请往这边走。”"
        val suggestion = SpeakerSuggestion("林站长", "male", "middle")
        val result = AiSpeaker(null, 0.93, suggestion = suggestion)
        val legacy = original.cacheKey(config, AttributionPrompt.legacyInstructions)
        val existing = original.withSuggestedCharacter(suggestion.name, "白桦")
        assertNotEquals(legacy, original.cacheKey(config))
        val raw = AttributionJson.encode(mapOf(0 to result, 1 to result))
        for (i in 0..1) dao.save(AiChapter("book", i, contentHash(source), legacy, raw))
        val chapter = service(cast = original)
        assertTrue(chapter.plan(0, source).isEmpty())
        chapter.confirmSuggestion(chapter.review(0, source), 0, "默认") { it == existing.profile }
        val updated = service(cast = existing)
        assertEquals(suggestion.name, updated.review(1, source).preview.rows[1].second.speaker)
        // The previous release had already moved this cache row but had hidden its matching newName.
        dao.save(AiChapter("other", 0, contentHash(source), existing.cacheKey(config, AttributionPrompt.legacyInstructions), raw))
        val other = service(book = "other", cast = existing)
        assertEquals(2, other.review(0, source).assignments.predicted.size)
        assertTrue(other.plan(0, source, retryUnassigned = true).isEmpty())
        assertNull(service(book = "different", cast = existing).review(0, source).assignments.ai)
    }

    @Test fun retryOnlySendsUnresolvedTurnsAndKeepsThePreviousResultOnFailure() = runTest {
        val options = config.copy(onlyUnknown = false)
        val cast = AttributionRoster(withExtras, voices)
        val chapter = service(options, cast = cast)
        val source = listOf(
            "“天亮了。”", "“出门吧。”", "“多少钱？”", "“进站。”", "“嗯。”",
            "门外：“收到。”", "“铮！”", "他看见牌位。", "“高天上圣大慈仁者明光大天尊玄穹高启明仙帝”", "“还有票吗？”",
        ).joinToString("\n")
        val hash = contentHash(source)
        val original = mapOf(
            0 to AiSpeaker("甲", 0.91), 1 to AiSpeaker(null, 0.6, group = extra.id),
            2 to AiSpeaker(null, 0.8, suggestion = SpeakerSuggestion("张会计")),
            3 to AiSpeaker("乙", 0.49), 7 to AiSpeaker("乙", 0.9),
        )
        dao.save(AiChapter("book", 0, hash, cast.cacheKey(options, AttributionPrompt.legacyInstructions), AttributionJson.encode(original)))
        val review = chapter.review(0, source)
        assertFalse(review.preview.rows.any { it.first.ordinal == 7 })
        chapter.correct(review, 4, "乙")
        assertTrue(chapter.plan(0, source).isEmpty())
        assertEquals(setOf(3, 8), chapter.plan(0, source, retryUnassigned = true).single().turns)
        assertTrue(runCatching {
            chapter.run(0, source, retryUnassigned = true) { throw CancellationException() }
        }.exceptionOrNull() is CancellationException)
        assertEquals(1, dao.cache.size)
        assertEquals(1, chapter.run(0, source, retryUnassigned = true) {
            assertEquals(setOf(3, 8), it.turns)
            mapOf(0 to AiSpeaker("乙", 0.95), 3 to AiSpeaker("乙", 0.72), 8 to AiSpeaker(null, 0.64, group = extra.id))
        })
        val done = chapter.review(0, source)
        assertEquals("甲", done.assignments.speakers[0]?.name)
        assertEquals(extra.id, done.assignments.speakers[1]?.group)
        assertEquals("张会计", done.proposals.single().suggestion.name)
        assertEquals("乙", done.assignments.manual[4]?.name)
        assertEquals(extra.id, done.assignments.speakers[8]?.group)
        assertTrue(chapter.plan(0, source, retryUnassigned = true).isEmpty())
        assertEquals(0, service(options.copy(enabled = false), cast = cast).run(0, source, true) { error("disabled") })
    }

    @Test fun theSameLabelCanBeANamedRoleAGroupTagOrAProposalInDifferentBooks() = runTest {
        val tag = "调度员"
        val named = profile.copy(characters = mapOf(tag to RoleVoiceStyle("苏打")))
        val grouped = profile.withGroup(extra.copy(tags = listOf(tag)))
        val input = "“请核对班次。”"
        val raw = AiSpeaker(null, 0.91, suggestion = SpeakerSuggestion(tag))
        suspend fun resolve(book: String, roles: RoleProfile): AiSpeaker {
            val chapter = service(book = book, cast = AttributionRoster(roles, voices))
            chapter.run(0, input) { mapOf(0 to raw) }
            return chapter.review(0, input).assignments.ai!!.getValue(0)
        }
        assertEquals(tag, resolve("first", named).name)
        assertEquals(extra.id, resolve("second", grouped).group)
        assertEquals(tag, resolve("third", profile).suggestion?.name)
    }

    @Test fun existingAliasesDoNotCreateDuplicateRolesAndContextSpansShortParagraphs() = runTest {
        val chapter = service()
        val source = "把信交给掌柜。\n屋外雨停了。\n“原来如此。”\n那人回头。\n风吹起了门帘。"
        chapter.run(0, source) { prompt ->
            val turn = JsonParser.parseString(prompt.content).asJsonObject.getAsJsonArray("turns").single().asJsonObject
            assertTrue(turn["before"].asString.contains("掌柜"))
            assertTrue(turn["after"].asString.contains("门帘"))
            mapOf(0 to AiSpeaker(null, 0.85, suggestion = SpeakerSuggestion("师姐")))
        }
        assertTrue(chapter.review(0, source).assignments.ai!!.isEmpty())
        assertTrue(chapter.plan(0, source).isEmpty())
    }

    @Test fun extrasWorkWithoutNamedCharactersAndCrowdFallsBackToUnknown() = runTest {
        val book = RoleProfile(unknownVoice = "冰糖").withGroup(extra)
        val chapter = service(cast = AttributionRoster(book, voices))
        val source = "众人齐声道：“遵命！”"
        chapter.run(0, source) { prompt ->
            assertTrue(prompt.candidates.isEmpty())
            assertEquals(setOf(extra.id, RoleGroup.PASSERBY, RoleGroup.CROWD), prompt.groups)
            mapOf(0 to AiSpeaker(null, 0.45, group = RoleGroup.CROWD))
        }
        val review = chapter.review(0, source)
        assertEquals(RoleGroup.CROWD, review.preview.rows.single().second.group)
        val speech = ReaderSpeechPlanner.build(source, true, book, ReaderSynthesisOptions(),
            overrides = review.assignments.speakers).last().speech
        assertEquals("冰糖", book.voiceFor(speech, "主音色"))
        chapter.correct(review, 0, null, extra.id)
        assertEquals(extra.id, chapter.review(0, source).preview.rows.single().second.group)
    }

    @Test fun soundEffectsUseNarrationUnlessManuallyReassigned() = runTest {
        val source = "门外：“轰隆隆！”\n“离开这里！”"
        val chapter = service()
        val review = chapter.review(0, source)
        assertEquals(1, review.preview.dialogueCount)
        val speech = ReaderSpeechPlanner.build(source, true, profile, ReaderSynthesisOptions())
        assertEquals(SpeechRole.NARRATION, speech.first { it.speech.text.contains("轰") }.speech.role)
        chapter.correct(review, 0, "乙")
        val assigned = chapter.review(0, source)
        assertEquals(2, assigned.preview.dialogueCount)
        assertEquals("乙", assigned.preview.rows.first().second.speaker)
    }

    @Test fun contextIsBoundedAndNonDialogueNeverBecomesAnAiTarget() = runTest {
        val sounds = listOf("铮！", "叮叮当当。", "轰！！", "轰隆隆！！！", "咔嚓！", "叮咚！")
        val source = sounds.joinToString("\n") { "“$it”" } +
            "\n《比翼双飞》【寄情】“池水”“启明仙帝”“登仙令？”\n" +
            "前".repeat(160) + "“请问怎么走？”" + "后".repeat(160)
        val plan = service().plan(0, source).single()
        val turn = JsonParser.parseString(plan.content).asJsonObject.getAsJsonArray("turns").single().asJsonObject
        assertEquals("“请问怎么走？”", turn["quote"].asString)
        assertEquals("前".repeat(120), turn["before"].asString)
        assertEquals("后".repeat(120), turn["after"].asString)
        assertTrue(sounds.all { DialogueCues.isSound("「$it」") })
        assertFalse(DialogueCues.isSound("“轰隆隆的声音。”"))
    }

    private class MemoryDao : AttributionDao {
        val cache = mutableListOf<AiChapter>()
        val edits = mutableListOf<SpeakerCorrection>()
        override suspend fun cached(book: String, chapter: Int, content: String, config: String) =
            cache.lastOrNull { it.bookUri == book && it.chapterIndex == chapter &&
                it.contentHash == content && it.configHash == config }?.results
        override suspend fun save(chapter: AiChapter) { cache += chapter }
        override suspend fun moveSuggestedRoster(book: String, oldConfig: String, newConfig: String) {
            cache.replaceAll { row ->
                if (row.bookUri == book && row.configHash == oldConfig) row.copy(configHash = newConfig) else row
            }
        }
        override suspend fun clearCache(book: String) { cache.removeAll { it.bookUri == book } }
        override suspend fun samples(book: String) = edits.filter { it.bookUri == book }
        override suspend fun corrections(book: String, chapter: Int, content: String) =
            samples(book).filter { it.chapterIndex == chapter && it.contentHash == content }
        override suspend fun correct(correction: SpeakerCorrection) { edits += correction }
        override suspend fun reset(book: String, chapter: Int, content: String, turn: Int) {
            edits.removeAll(corrections(book, chapter, content).filter { it.turn == turn }.toSet())
        }
        override suspend fun deleteCorrections(book: String) { edits.removeAll { it.bookUri == book } }
    }
}
