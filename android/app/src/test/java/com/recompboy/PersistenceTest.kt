package com.recompboy

import com.recompboy.storage.RecoverableFileOps
import com.recompboy.storage.SafStorageBridge
import com.recompboy.storage.SaveFlushCoordinator
import com.recompboy.storage.SaveLoadException
import com.recompboy.storage.SaveReadResult
import com.recompboy.storage.SaveStorageBackend
import com.recompboy.storage.SaveTarget
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * Pure JVM unit tests for WP04 (12.12 and 12.13):
 * missing vs unreadable saves, configured SAF tree protection, internal storage preservation,
 * and pending save flush / retry / unload ordering.
 */
class PersistenceTest {

    private class MemoryOps : RecoverableFileOps {
        val files = linkedMapOf<String, ByteArray>()
        var writeCount = 0
        var existsException: ((String) -> Exception?)? = null
        var readException: ((String) -> Exception?)? = null
        var returnNullOnRead: ((String) -> Boolean)? = null
        var failWrite = false

        override fun exists(name: String): Boolean {
            existsException?.invoke(name)?.let { throw it }
            return files.containsKey(name)
        }

        override fun read(name: String): ByteArray? {
            readException?.invoke(name)?.let { throw it }
            if (returnNullOnRead?.invoke(name) == true) return null
            return files[name]?.copyOf()
        }

        override fun write(name: String, data: ByteArray): Boolean {
            writeCount++
            if (failWrite) return false
            files[name] = data.copyOf()
            return true
        }

        override fun rename(fromName: String, toName: String): Boolean {
            val bytes = files.remove(fromName) ?: return false
            files[toName] = bytes
            return true
        }

        override fun delete(name: String): Boolean {
            files.remove(name)
            return true
        }
    }

    private class FakeBackend(
        var target: SaveTarget,
        val internal: MemoryOps = MemoryOps()
    ) : SaveStorageBackend {
        override fun resolveSaveTarget(): SaveTarget = target
        override fun internalSaveOps(): RecoverableFileOps = internal
    }

    @Test
    fun checkpointUsesOnlyLoadedOrSuccessfullyCommittedBatteryForThisCart() {
        val saf = MemoryOps()
        val bridge = SafStorageBridge(FakeBackend(SaveTarget.Saf(saf)))
        saf.files["cart.sav"] = byteArrayOf(1)
        bridge.loadBatteryRam("cart", 1)!![0] = 2
        saf.files["cart.sav"] = byteArrayOf(3)
        assertArrayEquals(byteArrayOf(1), bridge.checkpointBattery("cart"))
        assertNull(bridge.checkpointBattery("other"))
        saf.failWrite = true
        assertFalse(bridge.saveBatteryRam("cart", byteArrayOf(4)))
        assertArrayEquals(byteArrayOf(1), bridge.checkpointBattery("cart"))
        saf.failWrite = false
        val saved = byteArrayOf(5)
        assertTrue(bridge.saveBatteryRam("cart", saved))
        saved[0] = 6
        assertArrayEquals(byteArrayOf(5), bridge.checkpointBattery("cart"))
    }

    // ---- 12.12: Distinguish missing saves from unreadable saves ----

    @Test
    fun missingSaveAndRtcAreTreatedAsFirstBoot() {
        val saf = MemoryOps()
        val backend = FakeBackend(SaveTarget.Saf(saf))
        val bridge = SafStorageBridge(backend)

        assertEquals(SaveReadResult.Missing, bridge.readSaveResult("game_a.sav"))
        assertEquals(SaveReadResult.Missing, bridge.readSaveResult("game_a.rtc"))
        assertNull(bridge.loadBatteryRam("game_a", 32))
        assertNull(bridge.loadRtcData("game_a", 48))
        assertNull(bridge.lastLoadError)

        // Subsequent writes succeed on first boot.
        val savBytes = ByteArray(32) { it.toByte() }
        val rtcBytes = ByteArray(48) { (it + 10).toByte() }
        assertTrue(bridge.saveBatteryRam("game_a", savBytes))
        assertTrue(bridge.saveRtcData("game_a", rtcBytes))
        assertArrayEquals(savBytes, bridge.loadBatteryRam("game_a", 32))
        assertArrayEquals(rtcBytes, bridge.loadRtcData("game_a", 48))
        assertEquals(0, backend.internal.writeCount)
    }

    @Test
    fun inaccessibleConfiguredSafTreeFailsWithoutInternalFallback() {
        val backend = FakeBackend(
            target = SaveTarget.Unavailable("Save folder access was revoked.")
        )
        val bridge = SafStorageBridge(backend)

        // Battery load fails distinctly from Missing.
        val savRes = bridge.readSaveResult("game_b.sav")
        assertTrue(savRes is SaveReadResult.Failed)
        try {
            bridge.loadBatteryRam("game_b", 32)
            fail("Expected SaveLoadException for inaccessible SAF tree (.sav)")
        } catch (e: SaveLoadException) {
            assertTrue(e.message!!.contains("revoked"))
        }
        assertNotNull(bridge.lastLoadError)

        // RTC load fails distinctly from Missing.
        val rtcRes = bridge.readSaveResult("game_b.rtc")
        assertTrue(rtcRes is SaveReadResult.Failed)
        try {
            bridge.loadRtcData("game_b", 48)
            fail("Expected SaveLoadException for inaccessible SAF tree (.rtc)")
        } catch (e: SaveLoadException) {
            assertTrue(e.message!!.contains("revoked"))
        }

        // Neither write falls back to internal storage.
        assertFalse(bridge.saveBatteryRam("game_b", ByteArray(32) { 1 }))
        assertFalse(bridge.saveRtcData("game_b", ByteArray(48) { 2 }))
        assertNotNull(bridge.lastSaveError)
        assertEquals(0, backend.internal.writeCount)
        assertTrue(backend.internal.files.isEmpty())
    }

    @Test
    fun readErrorAndPermissionDeniedPropagateDistinctFailureAndSuppressWrites() {
        val saf = MemoryOps()
        saf.files["game_c.sav"] = ByteArray(32) { 0x42 }
        saf.files["game_c.rtc"] = ByteArray(48) { 0x55 }
        val backend = FakeBackend(SaveTarget.Saf(saf))
        val bridge = SafStorageBridge(backend)

        // SecurityException during read.
        saf.readException = { SecurityException("Permission denied") }
        try {
            bridge.loadBatteryRam("game_c", 32)
            fail("Expected SaveLoadException on SecurityException")
        } catch (e: SaveLoadException) {
            assertTrue(e.message!!.contains("Permission denied"))
        }

        // IOException during read.
        saf.readException = { name -> if (name == "game_c.rtc") IOException("I/O error") else null }
        try {
            bridge.loadRtcData("game_c", 48)
            fail("Expected SaveLoadException on IOException")
        } catch (e: SaveLoadException) {
            assertTrue(e.message!!.contains("I/O error"))
        }

        // File exists but returns null stream/bytes.
        saf.readException = null
        saf.returnNullOnRead = { it == "game_c.sav" }
        assertTrue(bridge.readSaveResult("game_c.sav") is SaveReadResult.Failed)

        // Coordinator bound with loadFailed=true suppresses all subsequent writes.
        val written = mutableListOf<Pair<String, ByteArray>>()
        val coordinator = SaveFlushCoordinator { cartId, data ->
            written.add(cartId to data)
            true
        }
        coordinator.bindCart("game_c", loadFailed = true)
        coordinator.requestFlush(ByteArray(32) { 0x77 })
        assertTrue(coordinator.pause(ByteArray(32) { 0x88.toByte() }))
        assertTrue(coordinator.retryPending())
        assertTrue(coordinator.unload(ByteArray(32) { 0x99.toByte() }))
        assertTrue("No writes should occur after a failed load", written.isEmpty())
    }

    @Test
    fun unconfiguredTreePreservesInternalStorage() {
        val backend = FakeBackend(target = SaveTarget.UnconfiguredInternal)
        val bridge = SafStorageBridge(backend)

        assertEquals(SaveReadResult.Missing, bridge.readSaveResult("game_d.sav"))
        assertNull(bridge.loadBatteryRam("game_d", 16))

        val payload = ByteArray(16) { (it + 3).toByte() }
        assertTrue(bridge.saveBatteryRam("game_d", payload))
        assertTrue(backend.internal.files.containsKey("game_d.sav"))
        assertArrayEquals(payload, bridge.loadBatteryRam("game_d", 16))
        assertEquals(SaveReadResult.Missing, bridge.readSaveResult("game_d.rtc"))
    }

    // ---- 12.13: Finish pending saves on exit ----

    @Test
    fun pauseFollowedByImmediateUnloadWritesLatestBytesToCorrectCart() {
        val writes = mutableListOf<Pair<String, ByteArray>>()
        val coordinator = SaveFlushCoordinator { cartId, data ->
            writes.add(cartId to data)
            true
        }

        val v1 = byteArrayOf(1, 2, 3, 4)
        val v2 = byteArrayOf(5, 6, 7, 8)
        coordinator.bindCart("cart_alpha")
        coordinator.requestFlush(v1)
        assertTrue(coordinator.pause(v2))
        assertTrue(coordinator.unload())

        assertEquals(1, writes.size)
        assertEquals("cart_alpha", writes[0].first)
        assertArrayEquals(v2, writes[0].second)
        assertFalse(coordinator.hasPendingData())
        assertNull(coordinator.lastError)
    }

    @Test
    fun repeatedPausePersistsEachLatestSnapshot() {
        val writes = mutableListOf<Pair<String, ByteArray>>()
        val coordinator = SaveFlushCoordinator { cartId, data ->
            writes.add(cartId to data)
            true
        }

        val p1 = byteArrayOf(10, 11)
        val p2 = byteArrayOf(20, 21)
        val p3 = byteArrayOf(30, 31)
        coordinator.bindCart("cart_beta")
        assertTrue(coordinator.pause(p1))
        assertTrue(coordinator.pause(p2))
        assertTrue(coordinator.pause(p3))
        assertTrue(coordinator.unload())

        assertEquals(3, writes.size)
        assertArrayEquals(p1, writes[0].second)
        assertArrayEquals(p2, writes[1].second)
        assertArrayEquals(p3, writes[2].second)
        assertTrue(writes.all { it.first == "cart_beta" })
    }

    @Test
    fun failedWriteRetainsRetryableDataUntilRetrySucceeds() {
        var shouldFail = true
        val committed = linkedMapOf<String, ByteArray>()
        val coordinator = SaveFlushCoordinator { cartId, data ->
            if (shouldFail) {
                false
            } else {
                committed[cartId] = data
                true
            }
        }

        val v1 = byteArrayOf(1, 1, 1)
        val v2 = byteArrayOf(2, 2, 2)
        coordinator.bindCart("cart_gamma")

        // First pause write fails; error surfaced and data retained.
        assertFalse(coordinator.pause(v1))
        assertNotNull(coordinator.lastError)
        assertTrue(coordinator.hasPendingData())
        assertFalse(committed.containsKey("cart_gamma"))

        // Second pause updates pending data to latest bytes and still fails.
        assertFalse(coordinator.pause(v2))
        assertTrue(coordinator.hasPendingData())

        // Storage recovers; retry writes latest bytes to the right cart.
        shouldFail = false
        assertTrue(coordinator.retryPending())
        assertNull(coordinator.lastError)
        assertFalse(coordinator.hasPendingData())
        assertArrayEquals(v2, committed["cart_gamma"])

        // Switch cart and verify isolation.
        val otherBytes = byteArrayOf(9, 9, 9)
        assertTrue(coordinator.unload())
        coordinator.bindCart("cart_delta")
        assertTrue(coordinator.pause(otherBytes))
        assertArrayEquals(v2, committed["cart_gamma"])
        assertArrayEquals(otherBytes, committed["cart_delta"])
    }
}
