package com.recompboy

import android.content.SharedPreferences
import com.recompboy.ui.TouchCenter
import com.recompboy.ui.TouchControl
import com.recompboy.ui.TouchEdit
import com.recompboy.ui.TouchLayout
import com.recompboy.ui.TouchLayoutStore
import com.recompboy.ui.TouchOrientation.LANDSCAPE
import com.recompboy.ui.TouchOrientation.PORTRAIT
import com.recompboy.ui.decodeTouchLayout
import com.recompboy.ui.encodeTouchLayout
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchLayoutStoreTest {
    private val portrait = TouchLayout(
        mapOf(
            TouchControl.DPAD to TouchEdit(TouchCenter(0f, 1f), 50),
            TouchControl.A to TouchEdit(scalePercent = 200),
            TouchControl.FAST_FORWARD to TouchEdit(TouchCenter(.23f, .456789f))
        ),
        showFastForward = false, showRewind = true
    )

    @Test
    fun roundTripPreservesHiddenButtonsScaleOnlyEditsAndAllIds() {
        val all = TouchLayout(TouchControl.entries.associateWith { TouchEdit(TouchCenter(.3f, .7f), 105) })
        for (layout in listOf(TouchLayout(), portrait, all)) {
            assertEquals(layout, decodeTouchLayout(encodeTouchLayout(layout)))
        }
    }

    @Test
    fun partialAndMalformedRecordsFallBackAsAUnit() {
        val complete = encodeTouchLayout(portrait)
        for (length in complete.indices) {
            assertEquals(TouchLayout(), decodeTouchLayout(complete.take(length)))
        }
        for (bad in listOf(
            null, true, 123, "2|0|1|0|", "1|0|yes|0|", "1|0|1|1|", "1|0|1|2|a:100|a:115|",
            "1|0|1|1|unknown:100|", "1|0|1|1|a:100:0|", "1|0|1|1|a:100:0:1:0|",
            "1|0|1|1|a:101|", "1|0|1|1|a:45|", "1|0|1|1|a:205|", "1|0|1|1|a:huge|",
            "1|0|1|1|a:100:NaN:0|", "1|0|1|1|a:100:0:Infinity|", "1|0|1|1|a:100:-0.1:1|",
            "1|0|1|1|a:100:0:1.01|", "1|0|1|1|a:100:0:1e999|"
        )) assertEquals(bad.toString(), TouchLayout(), decodeTouchLayout(bad))
    }

    @Test
    fun saveBatchesBothLayoutsAndResetOnlyTouchesTheRequestedKey() {
        val store = TouchLayoutStore(preferences)
        val landscape = TouchLayout(showRewind = true)
        assertEquals(TouchLayout(), store.load(PORTRAIT))
        assertTrue(store.hapticsEnabled)
        store.save(emptyMap())
        assertEquals(0, writes)
        store.save(mapOf(PORTRAIT to portrait, LANDSCAPE to landscape))
        assertEquals(1, writes)
        assertEquals(portrait, store.load(PORTRAIT))
        store.hapticsEnabled = false
        store.save(mapOf(PORTRAIT to TouchLayout()))
        assertFalse("touch_portrait_v1" in data)
        assertEquals(TouchLayout(), store.load(PORTRAIT))
        assertEquals(landscape, store.load(LANDSCAPE))
        assertFalse(store.hapticsEnabled)
        assertEquals("original", data["input_mapping_v1"])
        assertEquals(3, writes)
    }

    @Test
    fun badTypesAndCorruptDataDoNotResetOtherKeysOrWriteOnRead() {
        val store = TouchLayoutStore(preferences)
        store.save(mapOf(PORTRAIT to portrait))
        data["touch_landscape_v1"] = false
        data["touch_haptics_v1"] = "false"
        assertTrue(store.hapticsEnabled)
        assertEquals(TouchLayout(), store.load(LANDSCAPE))
        data["touch_landscape_v1"] = "partial"
        assertEquals(TouchLayout(), store.load(LANDSCAPE))
        assertEquals(portrait, store.load(PORTRAIT))
        assertEquals(1, writes)
    }

    // Only the Android interfaces are available on the JVM. Fail on unexpected storage operations.
    private var writes = 0
    private val data = mutableMapOf<String, Any>("input_mapping_v1" to "original")
    private val editor = proxy<SharedPreferences.Editor> { self, name, args ->
        when (name) {
            "putString", "putBoolean" -> self.also { data[args[0] as String] = args[1] }
            "remove" -> self.also { data.remove(args[0]) }
            "apply" -> { writes++; null }
            else -> error(name)
        }
    }
    private val preferences = proxy<SharedPreferences> { _, name, _ ->
        when (name) {
            "getAll" -> data
            "edit" -> editor
            else -> error(name)
        }
    }

    private inline fun <reified T> proxy(crossinline call: (Any, String, Array<out Any>) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { self, method, args ->
            call(self, method.name, args ?: emptyArray())
        } as T
}
