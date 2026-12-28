package com.recompboy.input

import android.content.SharedPreferences

/** Thin SharedPreferences persistence wrapper for [InputProfile]. */
class InputProfileStore(private val prefs: SharedPreferences) {

    fun load(): InputProfile =
        InputProfile.fromJsonString(prefs.getString(KEY_INPUT_MAPPING, null))

    fun save(profile: InputProfile) {
        prefs.edit().putString(KEY_INPUT_MAPPING, profile.toJsonString()).apply()
    }

    fun reset(): InputProfile {
        prefs.edit().remove(KEY_INPUT_MAPPING).apply()
        return InputProfile.DEFAULT
    }

    companion object {
        const val KEY_INPUT_MAPPING = "input_mapping_v1"
    }
}
