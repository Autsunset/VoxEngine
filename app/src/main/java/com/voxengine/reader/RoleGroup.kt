package com.voxengine.reader

import com.voxengine.engine.VoiceAgeGroup
import com.voxengine.engine.VoiceGender

/** Book-local anonymous roles. IDs are independent of display labels and character names. */
data class RoleGroup(
    val id: String = "",
    val gender: String? = null,
    val ageGroup: String? = null,
    val tags: List<String> = emptyList(),
    val voice: String? = null,
) {
    val label: String get() = when (id) {
        UNKNOWN -> "未识别对白"
        THOUGHT -> "心声"
        CROWD -> "群杂"
        PASSERBY -> "路人·未知"
        else -> VoiceGender.labelOf(gender) + " · " + VoiceAgeGroup.labelOf(ageGroup)
    }

    val isExtra get() = id != UNKNOWN && id != THOUGHT

    companion object {
        const val UNKNOWN = "unknown"
        const val THOUGHT = "thought"
        const val CROWD = "crowd"
        const val PASSERBY = "passerby_unknown"

        val slots = buildList<RoleGroup> {
            add(RoleGroup(UNKNOWN))
            add(RoleGroup(THOUGHT))
            add(RoleGroup(CROWD))
            add(RoleGroup(PASSERBY))
            for (gender in listOf(VoiceGender.MALE, VoiceGender.FEMALE)) {
                for (age in VoiceAgeGroup.ALL) add(RoleGroup("${gender}_$age", gender, age))
            }
        }.associateBy { it.id }
    }
}

data class SpeakerTarget(val name: String? = null, val group: String? = null) {
    init {
        require((name != null) != (group != null))
    }
}

internal data class SpeakerSuggestion(val name: String, val gender: String? = null, val ageGroup: String? = null) {
    val label get() = listOfNotNull(name, gender?.let(VoiceGender::labelOf), ageGroup?.let(VoiceAgeGroup::labelOf))
        .joinToString(" · ")

    fun voice(profile: RoleProfile): String? =
        profile.groups.firstOrNull { it.id == "${gender}_$ageGroup" }?.voice
            ?: profile.groupVoice(RoleGroup.PASSERBY) ?: profile.dialogue.voice
}
