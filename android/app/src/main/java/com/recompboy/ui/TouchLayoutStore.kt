package com.recompboy.ui

import android.content.SharedPreferences

/** Private preference records. Count and final delimiter detect partial writes. */
internal fun encodeTouchLayout(layout: TouchLayout): String = buildString {
    append("1|").append(if (layout.showFastForward) 1 else 0)
    append('|').append(if (layout.showRewind) 1 else 0)
    append('|').append(layout.edits.size).append('|')
    for ((control, edit) in layout.edits) {
        append(control.id).append(':').append(edit.scalePercent)
        edit.center?.let { append(':').append(it.x).append(':').append(it.y) }
        append('|')
    }
}

internal fun decodeTouchLayout(value: Any?): TouchLayout {
    if (value !is String || value.length > 1024 || !value.endsWith('|')) return TouchLayout()
    return try {
        val fields = value.dropLast(1).split('|')
        require(fields.size in 4..(4 + TouchControl.entries.size) && fields[0] == "1")
        require(fields[3].toInt() == fields.size - 4)
        fun flag(field: String): Boolean {
            require(field == "0" || field == "1")
            return field == "1"
        }
        val edits = mutableMapOf<TouchControl, TouchEdit>()
        for (record in fields.drop(4)) {
            val parts = record.split(':')
            require(parts.size == 2 || parts.size == 4)
            val control = requireNotNull(TouchControl.entries.find { it.id == parts[0] })
            require(control !in edits)
            val center = if (parts.size == 4) TouchCenter(parts[2].toFloat(), parts[3].toFloat()) else null
            edits[control] = TouchEdit(center, parts[1].toInt())
        }
        TouchLayout(edits, flag(fields[1]), flag(fields[2]))
    } catch (_: IllegalArgumentException) {
        TouchLayout()
    }
}

/** Pass the same preferences as InputProfileStore. No reads or writes in the input loop. */
internal class TouchLayoutStore(private val prefs: SharedPreferences) {
    private fun key(orientation: TouchOrientation) = when (orientation) {
        TouchOrientation.PORTRAIT -> "touch_portrait_v1"
        TouchOrientation.LANDSCAPE -> "touch_landscape_v1"
    }

    fun load(orientation: TouchOrientation): TouchLayout = decodeTouchLayout(prefs.all[key(orientation)])

    fun save(changes: Map<TouchOrientation, TouchLayout>) {
        if (changes.isEmpty()) return
        val editor = prefs.edit()
        for ((orientation, layout) in changes) {
            if (layout == TouchLayout()) editor.remove(key(orientation))
            else editor.putString(key(orientation), encodeTouchLayout(layout))
        }
        editor.apply()
    }

    var hapticsEnabled: Boolean
        get() = prefs.all["touch_haptics_v1"] as? Boolean ?: true
        set(enabled) {
            prefs.edit().putBoolean("touch_haptics_v1", enabled).apply()
        }
}
