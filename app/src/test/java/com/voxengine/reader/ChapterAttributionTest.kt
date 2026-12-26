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
                assertEquals("乙", chapter.review(0, text).assignments.speakers[1])
            }
        }
    }

    private class MemoryDao : AttributionDao {
        val cache = mutableListOf<AiChapter>()
        val edits = mutableListOf<SpeakerCorrection>()
        override suspend fun cached(book: String, chapter: Int, content: String, config: String) =
            cache.lastOrNull { it.bookUri == book && it.chapterIndex == chapter &&
                it.contentHash == content && it.configHash == config }?.results
        override suspend fun save(chapter: AiChapter) { cache += chapter }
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
