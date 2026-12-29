package com.voxengine.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert

@Entity(tableName = "ai_chapters", primaryKeys = ["bookUri", "chapterIndex", "contentHash", "configHash"])
data class AiChapter(
    val bookUri: String,
    val chapterIndex: Int,
    val contentHash: String,
    val configHash: String,
    val results: String,
)

@Entity(tableName = "speaker_corrections", primaryKeys = ["bookUri", "chapterIndex", "contentHash", "turn"])
data class SpeakerCorrection(
    val bookUri: String,
    val chapterIndex: Int,
    val contentHash: String,
    val turn: Int,
    val speaker: String,
    val quote: String,
    val groupId: String? = null,
)

@Dao
interface AttributionDao {
    @Query("""SELECT results FROM ai_chapters WHERE bookUri = :book AND chapterIndex = :chapter
        AND contentHash = :content AND configHash = :config""")
    suspend fun cached(book: String, chapter: Int, content: String, config: String): String?

    @Upsert
    suspend fun save(chapter: AiChapter)

    @Query("""UPDATE OR IGNORE ai_chapters SET configHash = :newConfig
        WHERE bookUri = :book AND configHash = :oldConfig""")
    suspend fun moveSuggestedRoster(book: String, oldConfig: String, newConfig: String)

    /** Confirming the model's own suggestion keeps the other predictions for this book usable. */
    @Transaction
    suspend fun confirmSuggestion(correction: SpeakerCorrection, oldConfig: String, legacyConfig: String, newConfig: String) {
        correct(correction)
        // A chapter retried with newer instructions wins conflicts with an older copy.
        moveSuggestedRoster(correction.bookUri, oldConfig, newConfig)
        moveSuggestedRoster(correction.bookUri, legacyConfig, newConfig)
    }

    @Query("DELETE FROM ai_chapters WHERE bookUri = :book")
    suspend fun clearCache(book: String)

    @Query("""SELECT * FROM speaker_corrections WHERE bookUri = :book AND chapterIndex = :chapter
        AND contentHash = :content ORDER BY turn""")
    suspend fun corrections(book: String, chapter: Int, content: String): List<SpeakerCorrection>

    @Query("SELECT * FROM speaker_corrections WHERE bookUri = :book ORDER BY chapterIndex, turn")
    suspend fun samples(book: String): List<SpeakerCorrection>

    @Upsert
    suspend fun correct(correction: SpeakerCorrection)

    @Query("""DELETE FROM speaker_corrections WHERE bookUri = :book AND chapterIndex = :chapter
        AND contentHash = :content AND turn = :turn""")
    suspend fun reset(book: String, chapter: Int, content: String, turn: Int)

    @Query("DELETE FROM speaker_corrections WHERE bookUri = :book")
    suspend fun deleteCorrections(book: String)
}
