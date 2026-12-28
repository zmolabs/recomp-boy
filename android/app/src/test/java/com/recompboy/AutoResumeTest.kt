package com.recompboy

import com.recompboy.storage.AutoResumeSession
import com.recompboy.storage.AutoResumeStore
import com.recompboy.storage.RecoverableFileOps
import org.junit.Assert.*
import org.junit.Test

class AutoResumeTest {
    private val files = mutableMapOf<String, ByteArray>()
    private var failWrites = false
    private val store = AutoResumeStore(object : RecoverableFileOps {
        override fun exists(name: String) = name in files
        override fun read(name: String) = files[name]
        override fun write(name: String, data: ByteArray): Boolean {
            if (failWrites) return false
            files[name] = data
            return true
        }
        override fun rename(fromName: String, toName: String): Boolean {
            files[toName] = files.remove(fromName) ?: return false
            return true
        }
        override fun delete(name: String): Boolean {
            files.remove(name)
            return true
        }
    })
    private val state = byteArrayOf(4, 5, 6)
    private var ram: ByteArray? = null
    private fun session(enabled: Boolean = true, epoch: Long = 0, rom: String = "rom") =
        AutoResumeSession(store, "cart", rom, epoch, enabled) { ram }

    private fun save() = assertNull(session().quit({ true }, { state }))
    private fun noRestore() = assertNull(session().start(false) { throw AssertionError("Stale restore") })

    @Test fun orderedFlushCaptureFingerprintAndOneRestore() {
        val events = mutableListOf<String>()
        val game = AutoResumeSession(store, "cart", "rom", 0, true) { events.add("read"); ram }
        assertNull(game.quit({
            events.add("flush")
            ram = byteArrayOf(2)
            true
        }, { events.add("capture"); state }))
        val next = session()
        repeat(3) {
            assertNull(next.start(false) {
                events.add("restore")
                assertArrayEquals(state, it)
                null
            })
        }
        assertEquals(listOf("flush", "capture", "read", "restore"), events)
    }

    @Test fun interruptedPromotionRecoversBackupAndKeepsCartsSeparate() {
        save()
        val name = files.keys.single()
        files["$name.bak"] = files.remove(name)!!
        files["$name.tmp"] = byteArrayOf(0)
        store.save("second", "rom", 0, null, byteArrayOf(9))
        assertArrayEquals(state, store.load("cart", "rom", 0) { null })
        assertArrayEquals(byteArrayOf(9), store.load("second", "rom", 0) { null })
        assertTrue(name in files)
    }

    @Test fun missingChangedAndNewBatteryRejectResume() {
        for ((old, new) in listOf(null to byteArrayOf(0), byteArrayOf(1) to null,
            byteArrayOf(1) to byteArrayOf(2))) {
            ram = old
            save()
            ram = new
            assertNotNull(session().start(false) { throw AssertionError() })
            noRestore()
        }
    }

    @Test fun corruptionAndOversizeAreRejectedBeforeNativeRestore() {
        for (damage in listOf<(ByteArray) -> ByteArray>(
            { it.copyOf(3) }, { it.apply { this[10]++ } }, { ByteArray(AutoResumeStore.MAX_RECORD + 1) }
        )) {
            save()
            val key = files.keys.single()
            files[key] = damage(files.getValue(key))
            assertNotNull(session().start(false) { throw AssertionError() })
            noRestore()
        }
    }

    @Test fun freshBootAllowsNextExitToSaveAgain() {
        save()
        val game = session()
        assertNull(game.start(true) { throw AssertionError() })
        noRestore()
        assertNull(game.quit({ true }, { state }))
        assertArrayEquals(state, store.load("cart", "rom", 0) { null })
    }

    @Test fun importInvalidatesEvenWhenRamIsIdentical() {
        ram = byteArrayOf(3)
        save()
        store.invalidate("cart")
        noRestore()
    }

    @Test fun disabledOrUnsafeStillFlushesAndNeverCaptures() {
        save()
        val game = session(enabled = false)
        assertNull(game.start(false) { throw AssertionError() })
        var flushed = false
        assertNull(game.quit({ flushed = true; true }, { throw AssertionError() }))
        assertTrue(flushed)
        noRestore()
    }

    @Test fun switchingOffThenBackOnInvalidatesUnplayedCarts() {
        save()
        assertNull(session(epoch = 1).start(false) { throw AssertionError() })
        noRestore()
    }

    @Test fun failedFlushCaptureAndReplacementPreserveLastGoodCheckpoint() {
        save()
        assertNotNull(session().quit({ false }, { throw AssertionError() }))
        assertNotNull(session().quit({ true }, { null }))
        failWrites = true
        assertNotNull(session().checkpoint { byteArrayOf(9) })
        assertArrayEquals(state, store.load("cart", "rom", 0) { null })
        ram = byteArrayOf(8)
        assertNotNull(session().start(false) { throw AssertionError("Changed battery") })
    }

    @Test fun periodicAndBackgroundSaveKeepOnlyTwoGenerationsAndRestoreNewestOnce() {
        val game = session()
        for (n in 1..4) assertNull(game.checkpoint { byteArrayOf(n.toByte()) })
        assertEquals(2, files.size)
        val next = session()
        assertNull(next.start(false) {
            assertArrayEquals(byteArrayOf(4), it)
            null
        })
        assertNull(next.start(false) { throw AssertionError("Restored twice") })
        assertArrayEquals(byteArrayOf(3), store.load("cart", "rom", 0, previous = true) { null })
        store.invalidate("cart")
        assertTrue(files.isEmpty())
    }

    @Test fun corruptNewestRecoversOnlyAMatchingPreviousState() {
        for (changeBattery in listOf(false, true)) {
            ram = null
            save()
            if (changeBattery) ram = byteArrayOf(3)
            session().checkpoint { byteArrayOf(7) }
            val name = files.keys.single { it.endsWith(".resume") }
            files.getValue(name)[12]++
            var restored: ByteArray? = null
            val message = session().start(false) { restored = it; null }
            if (changeBattery) {
                assertNull(restored)
                assertTrue(message!!.contains("Battery"))
            } else {
                assertArrayEquals(state, restored)
                assertTrue(message!!.contains("previous"))
            }
            store.invalidate("cart")
        }
    }

    @Test fun rejectedPrimaryCannotDisplaceWorkingBackupOnNextWrite() {
        save()
        session().checkpoint { byteArrayOf(9) }
        val restored = session().start(false) { if (it.contentEquals(state)) null else "bad state" }
        assertTrue(restored!!.contains("previous"))
        session().checkpoint { byteArrayOf(7) }
        assertArrayEquals(state, store.load("cart", "rom", 0, previous = true) { null })
    }

    @Test fun transientReadFailureLeavesBothGenerationsAvailable() {
        save()
        session().checkpoint { byteArrayOf(9) }
        val unavailable = AutoResumeSession(store, "cart", "rom", 0, true) { throw java.io.IOException() }
        assertNotNull(unavailable.start(false) { throw AssertionError() })
        assertEquals(2, files.size)
        assertArrayEquals(byteArrayOf(9), store.load("cart", "rom", 0) { null })
    }

    @Test fun freshAndDisabledDoNotRecoverOlderGeneration() {
        for (enabled in listOf(true, false)) {
            save()
            session().checkpoint { byteArrayOf(7) }
            val game = session(enabled)
            game.start(fresh = enabled) { throw AssertionError() }
            if (!enabled) assertNull(game.checkpoint { throw AssertionError() })
            noRestore()
        }
    }

    @Test fun wrongRomOrRejectedSnapshotIsDiscarded() {
        save()
        assertNotNull(session(rom = "other").start(false) { throw AssertionError() })
        noRestore()
        save()
        assertNotNull(session().start(false) { "incompatible ABI" })
        noRestore()
    }
}
