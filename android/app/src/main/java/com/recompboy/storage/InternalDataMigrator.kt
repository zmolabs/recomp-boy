package com.recompboy.storage

import java.io.IOException
import java.security.MessageDigest

/**
 * Injectable directory operations supporting file listing, subdirectories, timestamps,
 * and empty-directory cleanup on top of [RecoverableFileOps].
 * Pure Kotlin so migration behavior can be tested thoroughly on the JVM.
 */
interface MigrationDirectoryOps : RecoverableFileOps {
    fun listFiles(): List<String>
    fun listSubdirs(): List<String>
    fun subdir(name: String, create: Boolean = false): MigrationDirectoryOps?
    fun lastModifiedMs(name: String): Long?
    fun deleteIfEmpty(): Boolean
}

enum class MigrationCategory {
    SAVE,
    STATE,
    CHEAT
}

data class InternalDataInventory(
    val saveFiles: Int = 0,
    val stateFiles: Int = 0,
    val cheatFiles: Int = 0
) {
    val totalFiles: Int get() = saveFiles + stateFiles + cheatFiles
    val isEmpty: Boolean get() = totalFiles == 0
}

data class InternalMigrationConflict(
    val category: MigrationCategory,
    val subDir: String,
    val fileName: String,
    val internalSizeBytes: Int,
    val internalLastModifiedMs: Long?,
    val internalSha256: String,
    val safSizeBytes: Int,
    val safLastModifiedMs: Long?,
    val safSha256: String,
    val cartIdHint: String
)

data class InternalMigrationFailure(
    val category: MigrationCategory,
    val subDir: String,
    val fileName: String,
    val reason: String
)

enum class MigrationConflictChoice {
    USE_INTERNAL,
    KEEP_SAF,
    SKIP
}

data class InternalMigrationReport(
    val migratedCount: Int = 0,
    val alreadyUpToDateCount: Int = 0,
    val conflicts: List<InternalMigrationConflict> = emptyList(),
    val failures: List<InternalMigrationFailure> = emptyList()
) {
    val hasUnresolved: Boolean get() = conflicts.isNotEmpty() || failures.isNotEmpty()
}

/**
 * Pure-Kotlin internal fallback (`fallback_saves`, `fallback_states`, `fallback_cheats`)
 * to SAF Data folder migrator.
 *
 * Guarantees:
 * - Recovers `.bak`-only files via [RecoverableFileReplacer.read] and ignores `.tmp` scratch files.
 * - Verifies exact readback in SAF before removing any migrated internal file.
 * - Never overwrites a differing SAF file without explicit conflict resolution.
 * - Performs TOCTOU digest checks on both sides during conflict resolution.
 */
object InternalDataMigrator {

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun inspectInventory(
        internalSaves: MigrationDirectoryOps?,
        internalStates: MigrationDirectoryOps?,
        internalCheats: MigrationDirectoryOps?
    ): InternalDataInventory {
        val saves = internalSaves?.let { logicalNames(it, MigrationCategory.SAVE).size } ?: 0
        val states = internalStates?.let { root ->
            root.listSubdirs().sumOf { sub ->
                root.subdir(sub, create = false)?.let { logicalNames(it, MigrationCategory.STATE).size } ?: 0
            }
        } ?: 0
        val cheats = internalCheats?.let { logicalNames(it, MigrationCategory.CHEAT).size } ?: 0
        return InternalDataInventory(
            saveFiles = saves,
            stateFiles = states,
            cheatFiles = cheats
        )
    }

    fun migrate(
        internalSaves: MigrationDirectoryOps?,
        safSaves: MigrationDirectoryOps?,
        internalStates: MigrationDirectoryOps?,
        safStates: MigrationDirectoryOps?,
        internalCheats: MigrationDirectoryOps?,
        safCheats: MigrationDirectoryOps?,
        runSavesLocked: (() -> Unit) -> Unit = { it() },
        runCheatsLocked: (() -> Unit) -> Unit = { it() }
    ): InternalMigrationReport {
        var migrated = 0
        var alreadyUpToDate = 0
        val conflicts = mutableListOf<InternalMigrationConflict>()
        val failures = mutableListOf<InternalMigrationFailure>()

        fun processFlatDir(
            category: MigrationCategory,
            subDir: String,
            src: MigrationDirectoryOps,
            dst: MigrationDirectoryOps?
        ) {
            val names = logicalNames(src, category)
            if (names.isEmpty()) {
                cleanupStaleTempFiles(src)
                src.deleteIfEmpty()
                return
            }
            if (dst == null) {
                for (name in names) {
                    failures.add(
                        InternalMigrationFailure(
                            category = category,
                            subDir = subDir,
                            fileName = name,
                            reason = "Destination SAF folder is unavailable."
                        )
                    )
                }
                return
            }

            for (name in names) {
                val srcBytes = try {
                    RecoverableFileReplacer.read(src, name)
                } catch (e: Exception) {
                    failures.add(
                        InternalMigrationFailure(
                            category = category,
                            subDir = subDir,
                            fileName = name,
                            reason = "Could not read internal file: ${e.message ?: e.javaClass.simpleName}"
                        )
                    )
                    continue
                }
                if (srcBytes == null) {
                    failures.add(
                        InternalMigrationFailure(
                            category = category,
                            subDir = subDir,
                            fileName = name,
                            reason = "Internal file '$name' could not be read."
                        )
                    )
                    continue
                }

                val dstExists = try {
                    RecoverableFileReplacer.exists(dst, name)
                } catch (e: Exception) {
                    failures.add(
                        InternalMigrationFailure(
                            category = category,
                            subDir = subDir,
                            fileName = name,
                            reason = "Could not check destination SAF file: ${e.message ?: e.javaClass.simpleName}"
                        )
                    )
                    continue
                }

                if (dstExists) {
                    val dstBytes = try {
                        RecoverableFileReplacer.read(dst, name)
                    } catch (e: Exception) {
                        failures.add(
                            InternalMigrationFailure(
                                category = category,
                                subDir = subDir,
                                fileName = name,
                                reason = "Could not read existing SAF file: ${e.message ?: e.javaClass.simpleName}"
                            )
                        )
                        continue
                    }
                    if (dstBytes == null) {
                        failures.add(
                            InternalMigrationFailure(
                                category = category,
                                subDir = subDir,
                                fileName = name,
                                reason = "Existing SAF file '$name' could not be read for comparison."
                            )
                        )
                        continue
                    }
                    if (dstBytes.contentEquals(srcBytes)) {
                        alreadyUpToDate++
                        RecoverableFileReplacer.delete(src, name)
                    } else {
                        conflicts.add(
                            InternalMigrationConflict(
                                category = category,
                                subDir = subDir,
                                fileName = name,
                                internalSizeBytes = srcBytes.size,
                                internalLastModifiedMs = effectiveLastModifiedMs(src, name),
                                internalSha256 = sha256Hex(srcBytes),
                                safSizeBytes = dstBytes.size,
                                safLastModifiedMs = effectiveLastModifiedMs(dst, name),
                                safSha256 = sha256Hex(dstBytes),
                                cartIdHint = deriveCartIdHint(category, subDir, name)
                            )
                        )
                    }
                } else {
                    val wrote = try {
                        RecoverableFileReplacer.write(dst, name, srcBytes) &&
                            RecoverableFileReplacer.read(dst, name)?.contentEquals(srcBytes) == true
                    } catch (e: Exception) {
                        failures.add(
                            InternalMigrationFailure(
                                category = category,
                                subDir = subDir,
                                fileName = name,
                                reason = "Failed writing to SAF: ${e.message ?: e.javaClass.simpleName}"
                            )
                        )
                        continue
                    }
                    if (wrote) {
                        migrated++
                        RecoverableFileReplacer.delete(src, name)
                    } else {
                        failures.add(
                            InternalMigrationFailure(
                                category = category,
                                subDir = subDir,
                                fileName = name,
                                reason = "Could not write and verify '$name' in SAF Data folder."
                            )
                        )
                    }
                }
            }
            cleanupStaleTempFiles(src)
            src.deleteIfEmpty()
        }

        if (internalSaves != null) {
            runSavesLocked {
                processFlatDir(MigrationCategory.SAVE, "", internalSaves, safSaves)
            }
        }

        if (internalStates != null) {
            for (subName in internalStates.listSubdirs().sorted()) {
                val srcSub = internalStates.subdir(subName, create = false) ?: continue
                val hasLogical = logicalNames(srcSub, MigrationCategory.STATE).isNotEmpty()
                val dstSub = if (hasLogical) safStates?.subdir(subName, create = true) else null
                processFlatDir(MigrationCategory.STATE, subName, srcSub, dstSub)
            }
            cleanupStaleTempFiles(internalStates)
            internalStates.deleteIfEmpty()
        }

        if (internalCheats != null) {
            runCheatsLocked {
                processFlatDir(MigrationCategory.CHEAT, "", internalCheats, safCheats)
            }
        }

        return InternalMigrationReport(
            migratedCount = migrated,
            alreadyUpToDateCount = alreadyUpToDate,
            conflicts = conflicts,
            failures = failures
        )
    }

    fun resolveConflict(
        conflict: InternalMigrationConflict,
        choice: MigrationConflictChoice,
        srcDir: MigrationDirectoryOps?,
        dstDir: MigrationDirectoryOps?,
        onSafKeptForBatterySave: (cartIdHint: String) -> Unit = {}
    ): Result<Unit> {
        if (choice == MigrationConflictChoice.SKIP) {
            return Result.success(Unit)
        }
        val src = srcDir ?: return Result.failure(IOException("Internal source directory is unavailable."))
        val dst = dstDir ?: return Result.failure(IOException("Destination SAF directory is unavailable."))

        val currentSafBytes = try {
            RecoverableFileReplacer.read(dst, conflict.fileName)
        } catch (e: Exception) {
            return Result.failure(IOException("Could not verify SAF file '${conflict.fileName}': ${e.message}", e))
        }
        if (currentSafBytes == null || sha256Hex(currentSafBytes) != conflict.safSha256) {
            return Result.failure(
                IOException("SAF file '${conflict.fileName}' changed while deciding. Re-run migration to review.")
            )
        }

        return when (choice) {
            MigrationConflictChoice.KEEP_SAF -> {
                RecoverableFileReplacer.delete(src, conflict.fileName)
                cleanupStaleTempFiles(src)
                src.deleteIfEmpty()
                if (conflict.category == MigrationCategory.SAVE &&
                    conflict.fileName.lowercase().endsWith(".sav")
                ) {
                    onSafKeptForBatterySave(conflict.cartIdHint)
                }
                Result.success(Unit)
            }
            MigrationConflictChoice.USE_INTERNAL -> {
                val currentInternalBytes = try {
                    RecoverableFileReplacer.read(src, conflict.fileName)
                } catch (e: Exception) {
                    return Result.failure(
                        IOException("Could not read internal file '${conflict.fileName}': ${e.message}", e)
                    )
                }
                if (currentInternalBytes == null || sha256Hex(currentInternalBytes) != conflict.internalSha256) {
                    return Result.failure(
                        IOException("Internal file '${conflict.fileName}' changed while deciding. Re-run migration.")
                    )
                }
                val wrote = try {
                    RecoverableFileReplacer.write(dst, conflict.fileName, currentInternalBytes) &&
                        RecoverableFileReplacer.read(dst, conflict.fileName)?.contentEquals(currentInternalBytes) == true
                } catch (e: Exception) {
                    return Result.failure(
                        IOException("Failed writing '${conflict.fileName}' to SAF: ${e.message}", e)
                    )
                }
                if (!wrote) {
                    return Result.failure(
                        IOException("Could not verify '${conflict.fileName}' after writing to SAF.")
                    )
                }
                RecoverableFileReplacer.delete(src, conflict.fileName)
                cleanupStaleTempFiles(src)
                src.deleteIfEmpty()
                Result.success(Unit)
            }
            MigrationConflictChoice.SKIP -> Result.success(Unit)
        }
    }

    internal fun logicalNames(ops: MigrationDirectoryOps, category: MigrationCategory): List<String> {
        val out = linkedSetOf<String>()
        for (raw in ops.listFiles().sorted()) {
            if (raw.endsWith(RecoverableFileReplacer.TMP_SUFFIX, ignoreCase = true)) continue
            val logical = if (raw.endsWith(RecoverableFileReplacer.BAK_SUFFIX, ignoreCase = true)) {
                raw.dropLast(RecoverableFileReplacer.BAK_SUFFIX.length)
            } else {
                raw
            }
            if (isSupportedFile(logical, category)) {
                out.add(logical)
            }
        }
        return out.sorted()
    }

    private fun isSupportedFile(fileName: String, category: MigrationCategory): Boolean {
        val lower = fileName.lowercase()
        return when (category) {
            MigrationCategory.SAVE -> lower.endsWith(".sav") || lower.endsWith(".rtc")
            MigrationCategory.STATE -> lower.endsWith(".rbstate") || lower.endsWith(".png")
            MigrationCategory.CHEAT -> lower.endsWith(".cht")
        }
    }

    private fun effectiveLastModifiedMs(ops: MigrationDirectoryOps, logicalName: String): Long? {
        val primary = if (ops.exists(logicalName)) ops.lastModifiedMs(logicalName) else null
        if (primary != null && primary > 0L) return primary
        val bak = RecoverableFileReplacer.bakName(logicalName)
        return if (ops.exists(bak)) ops.lastModifiedMs(bak)?.takeIf { it > 0L } else null
    }

    private fun deriveCartIdHint(category: MigrationCategory, subDir: String, fileName: String): String {
        return when (category) {
            MigrationCategory.STATE -> subDir.ifBlank { fileName.substringBeforeLast('.') }
            MigrationCategory.SAVE, MigrationCategory.CHEAT -> fileName.substringBeforeLast('.')
        }
    }

    private fun cleanupStaleTempFiles(ops: MigrationDirectoryOps) {
        for (name in ops.listFiles()) {
            if (name.endsWith(RecoverableFileReplacer.TMP_SUFFIX, ignoreCase = true)) {
                runCatching { ops.delete(name) }
            }
        }
    }
}
