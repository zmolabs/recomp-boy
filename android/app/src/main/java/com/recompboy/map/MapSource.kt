package com.recompboy.map

import java.io.InputStream

/** Resolve an import, a generated profile, or plain exploration on the Map worker.
 * readRom returns a snapshot only if the requested hash is still the active cartridge. */
internal class MapSource(val profile: MapProfile? = null, val rom: ByteArray? = null) {
    companion object {
        fun open(
            sha256: String,
            readRom: (String) -> ByteArray?,
            readProfile: (String) -> InputStream?,
            saveCache: (String, ByteArray) -> Unit
        ): MapSource {
            val hash = sha256.lowercase()
            val imported = MapProfile.load(hash, readProfile)
            if (imported != null) {
                return MapSource(imported, if (imported.stage != null) readRom(hash) else null)
            }
            if (hash != Wl2MapProfile.SHA256) return MapSource()
            val rom = readRom(hash) ?: return MapSource()
            val name = "$hash.generated-v1.json"
            val cached = MapProfile.load(hash) { readProfile(name) }
            if (cached?.stage != null) return MapSource(cached, rom)

            val bytes: ByteArray
            val generated: MapProfile
            try {
                bytes = Wl2MapProfile.generate(rom)
                generated = MapProfile.validate(hash, bytes)
            } catch (_: IllegalArgumentException) {
                return MapSource()
            } catch (_: IndexOutOfBoundsException) {
                return MapSource()
            }
            try {
                saveCache(name, bytes)
            } catch (_: Exception) {
                // A read-only or unavailable Data folder still allows in-memory stage maps.
            }
            return MapSource(generated, rom)
        }
    }
}
