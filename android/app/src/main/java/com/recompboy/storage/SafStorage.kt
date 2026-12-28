package com.recompboy.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.recompboy.guide.GuideDocumentReader
import com.recompboy.guide.GuideFormat
import com.recompboy.guide.GuideFormatDetector
import com.recompboy.guide.GuideHtmlIndexer
import com.recompboy.guide.GuideIndexCodec
import com.recompboy.guide.GuideIndexException
import com.recompboy.guide.GuideIndexLimits
import com.recompboy.guide.GuideTxtIndexer
import com.recompboy.map.MapProfile
import com.recompboy.map.MapSource
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream
import java.util.concurrent.CompletableFuture

data class CartEntry(
    val cartId: String,
    val title: String,
    val soPath: String,
    val romPath: String,
    val romSha256: String,
    val embeddedRom: Boolean,
    val hasBattery: Boolean,
    val cgbFlag: Int,
    val romTitle: String = title,
    val artworkPath: String = "",
    val artworkFitMode: ArtworkFitMode = ArtworkFitMode.CROP,
    val artworkVersion: Long = 0L,
    val hasRtc: Boolean = false,
    val displayOverride: GameDisplayOverride? = null,
    val originalRomName: String = "",
    val catalogFlag: Int? = null,
    val catalogResult: CatalogResult = CatalogResult.SKIPPED
)

data class SafRomEntry(
    val name: String,
    val uri: Uri
)

/**
 * Result of reading a persisted `.sav` or `.rtc` file, distinguishing genuine first boot
 * ([Missing]) from access denial, inaccessible configured trees, or read errors ([Failed]).
 */
sealed class SaveReadResult {
    data object Missing : SaveReadResult()
    data class Loaded(val bytes: ByteArray) : SaveReadResult()
    data class Failed(val reason: String) : SaveReadResult()
}

/**
 * Resolution of the save storage directory. When a user has configured a SAF tree that is
 * unavailable or revoked, [Unavailable] is returned instead of falling back to internal storage.
 */
sealed class SaveTarget {
    data object UnconfiguredInternal : SaveTarget()
    data class Saf(val ops: RecoverableFileOps) : SaveTarget()
    data class Unavailable(val reason: String) : SaveTarget()
}

/**
 * Backend contract for battery and RTC persistence so read/write error handling can be
 * exercised in pure JVM unit tests without Android framework classes.
 */
interface SaveStorageBackend {
    fun resolveSaveTarget(): SaveTarget
    fun internalSaveOps(): RecoverableFileOps
}

/**
 * Thrown by [SafStorageBridge] when a save/RTC load fails due to access denial, an
 * inaccessible configured SAF tree, or a read error (as distinct from a missing first-boot file).
 */
class SaveLoadException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Tracks pending save flushes and retryable snapshots while a cart is live so a failed write
 * or pause followed immediately by unload never silently drops the latest bytes.
 */
class SaveFlushCoordinator(
    private val writer: (cartId: String, data: ByteArray) -> Boolean
) {
    private var activeCartId: String? = null
    private var persistenceLoadFailed: Boolean = false
    private var pendingData: ByteArray? = null
    private var flushRequested: Boolean = false

    @Volatile
    var lastError: String? = null
        private set

    fun bindCart(cartId: String, loadFailed: Boolean = false) {
        activeCartId = cartId
        persistenceLoadFailed = loadFailed
        pendingData = null
        flushRequested = false
        lastError = null
    }

    fun requestFlush(latestData: ByteArray) {
        if (activeCartId == null) return
        if (persistenceLoadFailed) {
            pendingData = null
            flushRequested = false
            return
        }
        pendingData = latestData.copyOf()
        flushRequested = true
    }

    fun flushPending(): Boolean {
        val cartId = activeCartId ?: return true
        if (persistenceLoadFailed) {
            pendingData = null
            flushRequested = false
            return true
        }
        val data = pendingData ?: return true
        if (!flushRequested) return true

        val ok = try {
            writer(cartId, data.copyOf())
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            false
        }

        if (ok) {
            pendingData = null
            flushRequested = false
            lastError = null
        } else if (lastError == null) {
            lastError = "Failed to write save for '$cartId'"
        }
        return ok
    }

    fun pause(latestData: ByteArray): Boolean {
        requestFlush(latestData)
        return flushPending()
    }

    fun retryPending(): Boolean {
        if (persistenceLoadFailed) {
            pendingData = null
            flushRequested = false
            return true
        }
        if (pendingData == null) return true
        flushRequested = true
        return flushPending()
    }

    fun unload(latestData: ByteArray? = null): Boolean {
        if (latestData != null) {
            requestFlush(latestData)
        } else if (pendingData != null) {
            flushRequested = true
        }
        val ok = flushPending()
        activeCartId = null
        persistenceLoadFailed = false
        pendingData = null
        flushRequested = false
        return ok
    }

    fun hasPendingData(): Boolean = pendingData != null
}

/**
 * JNI callback interface invoked by native libgbrt.so for .sav and .rtc persistence.
 */
class SafStorageBridge(private val backend: SaveStorageBackend) {
    // Readers can recover .bak files. Never recover in the middle of another activity's commit.
    companion object {
        internal val batteryLock = Any()
    }

    constructor(storage: SafStorage) : this(storage as SaveStorageBackend)

    @Volatile
    var lastLoadError: String? = null
        private set

    @Volatile
    var lastSaveError: String? = null
        private set

    fun clearErrors() {
        lastLoadError = null
        lastSaveError = null
    }

    // Match checkpoints to the bytes the emulator actually loaded or successfully
    // committed. A periodic checkpoint must not adopt a third party's newer save.
    @Volatile private var committedBattery: Pair<String, ByteArray?>? = null

    fun loadBatteryRam(cartId: String, expectedSize: Int): ByteArray? =
        loadOrThrow("$cartId.sav").also { committedBattery = cartId to it?.copyOf() }

    fun saveBatteryRam(cartId: String, data: ByteArray): Boolean =
        saveInternal("$cartId.sav", data).also { if (it) committedBattery = cartId to data.copyOf() }

    internal fun checkpointBattery(cartId: String): ByteArray? {
        val last = committedBattery
        return if (last?.first == cartId) last.second else loadOrThrow("$cartId.sav")
    }

    fun loadRtcData(cartId: String, expectedSize: Int): ByteArray? =
        loadOrThrow("$cartId.rtc")

    fun saveRtcData(cartId: String, data: ByteArray): Boolean =
        saveInternal("$cartId.rtc", data)

    fun readSaveResult(fileName: String): SaveReadResult {
        val target = backend.resolveSaveTarget()
        val ops = when (target) {
            is SaveTarget.Unavailable -> return SaveReadResult.Failed(target.reason)
            is SaveTarget.UnconfiguredInternal -> backend.internalSaveOps()
            is SaveTarget.Saf -> target.ops
        }
        return synchronized(batteryLock) { readWithStatus(ops, fileName) }
    }

    private fun loadOrThrow(fileName: String): ByteArray? {
        return when (val result = readSaveResult(fileName)) {
            is SaveReadResult.Loaded -> {
                lastLoadError = null
                result.bytes
            }
            is SaveReadResult.Missing -> null
            is SaveReadResult.Failed -> {
                lastLoadError = result.reason
                throw SaveLoadException(result.reason)
            }
        }
    }

    private fun saveInternal(fileName: String, data: ByteArray): Boolean {
        val target = backend.resolveSaveTarget()
        val ops = when (target) {
            is SaveTarget.Unavailable -> {
                lastSaveError = target.reason
                return false
            }
            is SaveTarget.UnconfiguredInternal -> backend.internalSaveOps()
            is SaveTarget.Saf -> target.ops
        }
        val ok = synchronized(batteryLock) { RecoverableFileReplacer.write(ops, fileName, data) }
        if (ok) {
            lastSaveError = null
        } else {
            lastSaveError = "Failed to write '$fileName'."
        }
        return ok
    }

    private fun readWithStatus(ops: RecoverableFileOps, fileName: String): SaveReadResult {
        val bakName = RecoverableFileReplacer.bakName(fileName)
        val primaryExists = try {
            ops.exists(fileName)
        } catch (e: SecurityException) {
            return SaveReadResult.Failed("Permission denied checking '$fileName': ${e.message ?: "access denied"}")
        } catch (e: Exception) {
            return SaveReadResult.Failed("Error checking '$fileName': ${e.message ?: e.javaClass.simpleName}")
        }

        var primaryFailure: String? = null
        if (primaryExists) {
            val current = try {
                ops.read(fileName)
            } catch (e: SecurityException) {
                return SaveReadResult.Failed("Permission denied reading '$fileName': ${e.message ?: "access denied"}")
            } catch (e: Exception) {
                primaryFailure = "Error reading '$fileName': ${e.message ?: e.javaClass.simpleName}"
                null
            }
            if (current != null) return SaveReadResult.Loaded(current)
            if (primaryFailure == null) {
                primaryFailure = "Save file '$fileName' exists but could not be read."
            }
        }

        val backupExists = try {
            ops.exists(bakName)
        } catch (e: SecurityException) {
            return SaveReadResult.Failed("Permission denied checking '$bakName': ${e.message ?: "access denied"}")
        } catch (e: Exception) {
            return SaveReadResult.Failed(primaryFailure ?: "Error checking '$bakName': ${e.message ?: e.javaClass.simpleName}")
        }

        if (backupExists) {
            val backup = try {
                ops.read(bakName)
            } catch (e: SecurityException) {
                return SaveReadResult.Failed("Permission denied reading '$bakName': ${e.message ?: "access denied"}")
            } catch (e: Exception) {
                return SaveReadResult.Failed(primaryFailure ?: "Error reading '$bakName': ${e.message ?: e.javaClass.simpleName}")
            }
            if (backup != null) {
                if (!primaryExists) {
                    RecoverableFileReplacer.read(ops, fileName)
                }
                return SaveReadResult.Loaded(backup)
            }
            return SaveReadResult.Failed(primaryFailure ?: "Backup save '$bakName' exists but could not be read.")
        }

        return if (primaryFailure != null) {
            SaveReadResult.Failed(primaryFailure)
        } else {
            SaveReadResult.Missing
        }
    }
}

class SafStorage(private val context: Context) : SaveStorageBackend {
    companion object {
        private const val TAG = "RecompSAF"
        private val copyQueue = SaveCopyQueue()
        private val cheatLock = Any()
        private val guideLock = Any()
        private val mapProfileLock = Any()
        private const val MAP_PROFILES = "map-profiles"
        private const val PREFS = "recomp_boy_prefs"
        private val REQUIRED_DIRS = listOf("roms", "bundles", "saves", "states", "cheats", "shaders", "guides")
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val resumeStore = AutoResumeStore(
        FileDirectoryOps(File(context.noBackupFilesDir, "resume"), AutoResumeStore.MAX_RECORD)
    )

    var autoResumeEnabled: Boolean
        get() = prefs.getBoolean("auto_resume", true)
        set(value) {
            val edit = prefs.edit().putBoolean("auto_resume", value)
            if (!value) edit.putLong("resume_epoch", prefs.getLong("resume_epoch", 0L) + 1)
            edit.apply()
        }

    fun resumeSession(id: String, rom: String, safe: Boolean) = AutoResumeSession(
        resumeStore, id, rom, prefs.getLong("resume_epoch", 0L), autoResumeEnabled && safe
    ) { bridge.checkpointBattery(id) }

    val folders = FolderPreferences(
        read = { prefs.getString(it, null) },
        write = { key, value -> prefs.edit().putString(key, value).apply() },
        take = { raw, writable ->
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                (if (writable) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            context.contentResolver.takePersistableUriPermission(Uri.parse(raw), flags)
        },
        release = { raw, read, write ->
            val flags = (if (read) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                (if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            try {
                context.contentResolver.releasePersistableUriPermission(Uri.parse(raw), flags)
            } catch (e: SecurityException) {
                // A provider may already have revoked the previous selection.
                Log.w(TAG, "Previous folder grant unavailable", e)
            }
        }
    )
    val bridge = SafStorageBridge(this)
    internal val cheatDatabase = CheatDatabase(File(context.noBackupFilesDir, "cheats.db"))
    val cheatCatalog get() = cheatDatabase.catalog

    internal fun importCheatDatabase(
        uri: Uri, folder: Boolean, onFolderProgress: (Int) -> Unit
    ): CheatDatabase.Index {
        val resolver = context.contentResolver
        fun open(document: Uri) = resolver.openInputStream(document)
            ?: throw IOException("Cannot read the selected cheat collection.")
        if (!folder) {
            val name = DocumentFile.fromSingleUri(context, uri)?.name ?: "Imported ZIP"
            return open(uri).use { cheatDatabase.importZip(it, name) }
        }
        val root = RomDocument(DocumentsContract.getTreeDocumentId(uri),
            DocumentFile.fromTreeUri(context, uri)?.name ?: "Imported folder", true)
        var scanned = 0
        return cheatDatabase.importFolder(root, { resolver.documentChildren(uri, it) }) { id ->
            if (scanned > 0 && scanned % 50 == 0) onFolderProgress(scanned)
            scanned++
            open(DocumentsContract.buildDocumentUriUsingTree(uri, id))
        }
    }

    fun cheatSource(id: String): String? = prefs.getString("cheat_source|${sanitizeId(id)}", null)

    private fun hasCheatFile(id: String, ops: RecoverableFileOps): Boolean {
        val names = setOf(sanitizeId(id), id)
        // Preserve even empty, malformed or temporarily unreadable manual files.
        if (ops is SafDirectoryOps) return ops.containsCheats(names)
        return names.any { ops.exists("$it.cht") || ops.exists("$it.cht.bak") }
    }

    private fun finishCartImport(entry: CartEntry): CartEntry = synchronized(cheatLock) {
        val id = entry.cartId
        val result = cheatCatalog.attach(
            entry.originalRomName, entry.catalogFlag,
            removed = prefs.getBoolean("cheat_removed|${sanitizeId(id)}", false),
            occupied = {
                cheatSource(id) != null || when (val target = resolveCheatTarget()) {
                    is SaveTarget.Unavailable -> true
                    is SaveTarget.UnconfiguredInternal -> hasCheatFile(id, internalCheatOps())
                    is SaveTarget.Saf -> hasCheatFile(id, target.ops)
                }
            },
            save = { source, validated ->
                writeValidatedCheatsForCart(id, validated, source).getOrThrow()
            }
        )
        entry.copy(catalogResult = result)
    }

    fun getSafRootUri(): Uri? {
        val raw = folders.selected(Folder.DATA) ?: return null
        val uri = Uri.parse(raw)
        val hasPerm = context.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
        return if (hasPerm) uri else null
    }

    var copyExtension: String
        get() = if (prefs.getString("copy_extension", null) == "sav") "sav" else "srm"
        set(value) {
            require(value == "srm" || value == "sav")
            prefs.edit().putString("copy_extension", value).apply()
        }

    var copyNaming: CopyNaming
        get() = CopyNaming.fromKey(prefs.getString("copy_naming", null))
        set(value) {
            prefs.edit().putString("copy_naming", value.key).apply()
        }

    val copyTarget: CopyTarget?
        get() = folders.selected(Folder.COPIES)?.let { CopyTarget(it, copyExtension, copyNaming) }

    val pendingCopies: List<String>
        get() = copyTarget?.let { prefs.getStringSet("pending|${it.key}", null).orEmpty().sorted() }.orEmpty()

    val copyStatus: String
        get() = copyTarget?.let { target ->
            val pending = pendingCopies
            val status = prefs.getString("status|${target.key}", null) ?: "No copies yet."
            if (pending.isEmpty()) status else "$status\n${pending.size} need attention. Choose Retry to review."
        } ?: "Off"

    private fun openCopyOps(target: CopyTarget): TimestampedFileOps {
        check(target == copyTarget)
        val uri = Uri.parse(target.tree)
        check(context.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        })
        val dir = checkCopyFolder(uri)
        return CopyDirectoryOps(dir)
    }

    private val copyService = SaveCopyService(
        destination = ::openCopyOps,
        lastDigest = { prefs.getString("digest|$it", null) },
        remember = { key, hash -> prefs.edit().putString("digest|$key", hash).apply() }
    )

    private val conflictResolver = SaveConflictResolver(
        destination = ::openCopyOps,
        lastDigest = { prefs.getString("digest|$it", null) },
        remember = { key, hash -> prefs.edit().putString("digest|$key", hash).apply() },
        copyService = copyService
    )

    private fun checkCopyFolder(uri: Uri): DocumentFile {
        val dir = checkNotNull(DocumentFile.fromTreeUri(context, uri))
        val id = DocumentsContract.getTreeDocumentId(uri)
        require(dir.isDirectory && dir.canRead() && dir.canWrite())
        require(!uri.authority.orEmpty().startsWith(context.packageName + "."))
        require(SaveCopyService.isSharedDirectory(id))
        folders.selected(Folder.DATA)?.let { raw ->
            val data = Uri.parse(raw)
            if (data.authority == uri.authority) {
                val root = checkNotNull(DocumentFile.fromTreeUri(context, data))
                val saves = checkNotNull(root.findFile("saves"))
                require(SaveCopyService.isSharedDirectory(id, DocumentsContract.getDocumentId(saves.uri)))
            }
        }
        return dir
    }

    /** This queue is shared across activities. Only the worker mutates the pending set. */
    fun enqueueSaveCopy(id: String, approval: CopyConflict? = null): CompletableFuture<CopyResult>? {
        val target = copyTarget ?: return null
        if (approval != null && approval.target != target) return null
        return copyQueue.submit("${target.key}|$id|${approval?.digest}") {
            copyOne(target, id, approval)
        }
    }

    private fun copyOne(target: CopyTarget, id: String, approval: CopyConflict? = null): CopyResult {
        if (copyTarget != target) return CopyResult("Copy settings changed.")
        val result = try {
            val entry = checkNotNull(getCartById(id, resolveRom = false))
            copyService.publish(
                target = target,
                id = id,
                spec = inspectCartSaveSpec(entry),
                read = { readCartSaveForExport(entry) },
                approval = approval,
                originalRomName = entry.originalRomName
            )
        } catch (_: Exception) {
            CopyResult("Could not read the save for $id. Retry when available.", true)
        }
        val key = "pending|${target.key}"
        val pending = prefs.getStringSet(key, null).orEmpty().toMutableSet()
        if (result.failed) pending.add(id) else pending.remove(id)
        prefs.edit().putStringSet(key, pending).putString("last|${target.key}", id)
            .putString("status|${target.key}", result.message).apply()
        return result
    }

    fun copySaves(retry: Boolean): CompletableFuture<CopyResult>? {
        val target = copyTarget ?: return null
        return copyQueue.submit("${target.key}|batch|$retry") {
            val ids = if (retry) {
                prefs.getStringSet("pending|${target.key}", null).orEmpty().ifEmpty {
                    listOfNotNull(prefs.getString("last|${target.key}", null)).toSet()
                }
            } else {
                installedCarts(resolveRom = false).map { it.cartId }.toSet()
            }
            val results = ids.map { copyOne(target, it) }
            val result = results.firstOrNull { it.conflict != null } ?: results.firstOrNull { it.failed }
                ?: results.singleOrNull() ?: CopyResult(if (ids.isEmpty()) "No saves to copy." else
                    "Checked ${ids.size} cartridges. All available battery saves are up to date.")
            prefs.edit().putString("status|${target.key}", result.message).apply()
            result
        }
    }

    private fun localSaveLastModifiedMs(entry: CartEntry): Long? {
        val target = resolveSaveTarget()
        val ops = when (target) {
            is SaveTarget.Unavailable -> return null
            is SaveTarget.UnconfiguredInternal -> FileDirectoryOps(File(context.filesDir, "fallback_saves"))
            is SaveTarget.Saf -> target.ops as? MigrationDirectoryOps ?: return null
        }
        val names = buildList {
            add("${entry.cartId}.sav")
            add(RecoverableFileReplacer.bakName("${entry.cartId}.sav"))
            if (entry.romTitle.isNotBlank() && entry.romTitle != entry.cartId) {
                add("${entry.romTitle}.sav")
                add(RecoverableFileReplacer.bakName("${entry.romTitle}.sav"))
            }
        }
        for (name in names) {
            val ts = runCatching { ops.lastModifiedMs(name) }.getOrNull()
            if (ts != null && ts > 0L) return ts
        }
        return null
    }

    private fun readLocalSaveSnapshot(entry: CartEntry): LocalSaveSnapshot {
        return when (val result = readCartSaveForExport(entry)) {
            SaveReadResult.Missing -> LocalSaveSnapshot.Missing
            is SaveReadResult.Failed -> LocalSaveSnapshot.Failed(result.reason)
            is SaveReadResult.Loaded -> LocalSaveSnapshot.Loaded(result.bytes, localSaveLastModifiedMs(entry))
        }
    }

    fun inspectSaveSync(cartId: String): SaveSyncState {
        val target = copyTarget ?: return SaveSyncState.Disabled
        val entry = getCartById(cartId, resolveRom = false)
            ?: return SaveSyncState.Unavailable("Cartridge '$cartId' is no longer installed.")
        val spec = inspectCartSaveSpec(entry)
        return conflictResolver.inspect(
            target = target,
            cartId = entry.cartId,
            cartTitle = entry.title,
            spec = spec,
            readLocal = { readLocalSaveSnapshot(entry) },
            originalRomName = entry.originalRomName
        )
    }

    private fun clearPendingCopyStatus(target: CopyTarget, cartId: String, statusMessage: String) {
        val key = "pending|${target.key}"
        val pending = prefs.getStringSet(key, null).orEmpty().toMutableSet()
        pending.remove(cartId)
        prefs.edit()
            .putStringSet(key, pending)
            .putString("last|${target.key}", cartId)
            .putString("status|${target.key}", statusMessage)
            .apply()
    }

    fun resolveSaveConflictKeepLocal(details: SaveConflictDetails): CompletableFuture<SaveResolutionOutcome> {
        return copyQueue.submitSerialized(
            onError = { SaveResolutionOutcome.Failed("Could not update external save. Check folder access and retry.") }
        ) {
            if (copyTarget != details.target) {
                return@submitSerialized SaveResolutionOutcome.Failed("Save copies settings changed.")
            }
            val entry = getCartById(details.cartId, resolveRom = false)
                ?: return@submitSerialized SaveResolutionOutcome.Failed("Cartridge '${details.cartId}' is no longer installed.")
            val spec = inspectCartSaveSpec(entry)
            val outcome = conflictResolver.resolveKeepLocal(
                details = details,
                spec = spec,
                readLocal = { readLocalSaveSnapshot(entry) },
                onResolved = {
                    clearPendingCopyStatus(
                        details.target,
                        details.cartId,
                        "Kept local save and updated ${details.fileName}."
                    )
                }
            )
            outcome
        }
    }

    fun resolveSaveConflictUseExternal(details: SaveConflictDetails): CompletableFuture<SaveResolutionOutcome> {
        return copyQueue.submitSerialized(
            onError = { SaveResolutionOutcome.Failed("Could not import external save. Check folder access and retry.") }
        ) {
            if (copyTarget != details.target) {
                return@submitSerialized SaveResolutionOutcome.Failed("Save copies settings changed.")
            }
            val entry = getCartById(details.cartId, resolveRom = false)
                ?: return@submitSerialized SaveResolutionOutcome.Failed("Cartridge '${details.cartId}' is no longer installed.")
            val spec = inspectCartSaveSpec(entry)
            conflictResolver.resolveUseExternal(
                details = details,
                spec = spec,
                readLocal = { readLocalSaveSnapshot(entry) },
                writeLocal = { sramBytes ->
                    val target = resolveSaveTarget()
                    val ops = when (target) {
                        is SaveTarget.Unavailable -> return@resolveUseExternal false
                        is SaveTarget.UnconfiguredInternal -> internalSaveOps()
                        is SaveTarget.Saf -> target.ops
                    }
                    synchronized(SafStorageBridge.batteryLock) {
                        RecoverableFileReplacer.write(ops, "${entry.cartId}.sav", sramBytes)
                    }
                },
                onImported = {
                    resumeStore.invalidate(entry.cartId)
                    clearPendingCopyStatus(
                        details.target,
                        entry.cartId,
                        "Loaded external save for ${entry.title}."
                    )
                }
            )
        }
    }

    // Query failures must never look like an empty folder. Keep replacement scratch files
    // separate from any .bak and .tmp files owned by other apps in the shared directory.
    private inner class CopyDirectoryOps(private val dir: DocumentFile) : TimestampedFileOps {
        private val resolver = context.contentResolver
        private val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            dir.uri, DocumentsContract.getDocumentId(dir.uri)
        )

        private fun external(name: String) =
            if (name.endsWith(".sav") || name.endsWith(".srm")) name else ".recompboy-$name"

        private fun findEntry(name: String): Pair<Uri, Long?>? {
            val columns = arrayOf(
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )
            val expected = external(name)
            var found: Pair<Uri, Long?>? = null
            checkNotNull(resolver.query(children, columns, null, null, null)).use { cursor ->
                check(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING))
                check(cursor.extras.getString(DocumentsContract.EXTRA_ERROR) == null)
                while (cursor.moveToNext()) {
                    val actual = cursor.getString(0)
                    if (actual.equals(expected, ignoreCase = true)) {
                        check(found == null && actual == expected)
                        val uri = DocumentsContract.buildDocumentUriUsingTree(dir.uri, cursor.getString(1))
                        val ts = if (!cursor.isNull(2)) cursor.getLong(2).takeIf { it > 0L } else null
                        found = uri to ts
                    }
                }
            }
            return found
        }

        private fun find(name: String): Uri? = findEntry(name)?.first

        override fun lastModifiedMs(name: String): Long? = findEntry(name)?.second

        override fun exists(name: String) = find(name) != null

        override fun read(name: String): ByteArray? {
            val uri = find(name) ?: return null
            val bytes = readBoundedBytes(uri, SaveTransferCodec.MAX_IMPORT_BYTES + 1, name).getOrThrow()
            check(bytes.size <= SaveTransferCodec.MAX_IMPORT_BYTES)
            return bytes
        }

        override fun write(name: String, data: ByteArray): Boolean {
            val doc = dir.createFile("application/octet-stream", external(name)) ?: return false
            if (doc.name != external(name)) {
                doc.delete()
                return false
            }
            checkNotNull(resolver.openOutputStream(doc.uri, "wt")).use { it.write(data) }
            return true
        }

        override fun rename(fromName: String, toName: String): Boolean {
            val from = find(fromName) ?: return false
            return DocumentsContract.renameDocument(resolver, from, external(toName)) != null
        }

        override fun delete(name: String): Boolean {
            val uri = find(name) ?: return true
            return DocumentsContract.deleteDocument(resolver, uri)
        }
    }

    fun selectFolder(folder: Folder, uri: Uri) {
        if (folder == Folder.COPIES) checkCopyFolder(uri)
        // Use the picker's temporary grant to check the replacement before retiring the old root.
        if (folder == Folder.DATA) {
            val root = DocumentFile.fromTreeUri(context, uri)
            check(root != null && root.isDirectory && root.canWrite() && ensureFolders(root))
            copyTarget?.let { target ->
                val copy = Uri.parse(target.tree)
                if (copy.authority == uri.authority) {
                    val saves = checkNotNull(root.findFile("saves"))
                    require(SaveCopyService.isSharedDirectory(
                        DocumentsContract.getTreeDocumentId(copy), DocumentsContract.getDocumentId(saves.uri)
                    ))
                }
            }
        }
        folders.picked(folder, uri.toString())
    }

    fun bootstrapFolders() {
        getRootDocument()?.let { ensureFolders(it) }
    }

    private fun ensureFolders(root: DocumentFile): Boolean {
        var ready = true
        for (dirName in REQUIRED_DIRS) {
            val dir = root.findFile(dirName) ?: root.createDirectory(dirName)
            if (dir?.isDirectory != true) ready = false
        }
        return ready
    }

    private fun getRootDocument(): DocumentFile? {
        val uri = getSafRootUri() ?: return null
        val doc = DocumentFile.fromTreeUri(context, uri)
        return if (doc != null && doc.exists() && doc.isDirectory) doc else null
    }

    private fun getOrCreateSubdir(name: String): DocumentFile? {
        val root = getRootDocument() ?: return null
        return root.findFile(name)?.takeIf { it.isDirectory } ?: root.createDirectory(name)
    }

    override fun resolveSaveTarget(): SaveTarget = resolveSubdirTarget("saves", "save")

    fun resolveCheatTarget(): SaveTarget = resolveSubdirTarget("cheats", "cheat")

    fun resolveGuideTarget(): SaveTarget = resolveSubdirTarget("guides", "guide")

    private fun resolveSubdirTarget(subdirName: String, label: String): SaveTarget {
        val raw = folders.selected(Folder.DATA)
            ?: return SaveTarget.UnconfiguredInternal
        val uri = Uri.parse(raw)
        val hasPerm = try {
            context.contentResolver.persistedUriPermissions.any {
                it.uri == uri && it.isReadPermission && it.isWritePermission
            }
        } catch (e: SecurityException) {
            return SaveTarget.Unavailable("Permission denied accessing configured $label folder.")
        } catch (e: Exception) {
            return SaveTarget.Unavailable("Could not verify $label folder permissions: ${e.message ?: e.javaClass.simpleName}")
        }
        if (!hasPerm) {
            val message = if (subdirName == "saves") {
                "Save folder access was revoked. Re-select your SAF folder to resume saving."
            } else {
                "SAF folder access was revoked. Re-select your SAF folder to access $subdirName."
            }
            return SaveTarget.Unavailable(message)
        }

        val root = try {
            DocumentFile.fromTreeUri(context, uri)
        } catch (e: SecurityException) {
            return SaveTarget.Unavailable("Permission denied accessing configured $label folder.")
        } catch (e: Exception) {
            return SaveTarget.Unavailable("Could not access configured $label folder: ${e.message ?: e.javaClass.simpleName}")
        }
        if (root == null || !root.exists() || !root.isDirectory) {
            return SaveTarget.Unavailable("Configured $label folder is unavailable.")
        }

        val subDir = try {
            root.findFile(subdirName)?.takeIf { it.isDirectory } ?: root.createDirectory(subdirName)
        } catch (e: SecurityException) {
            return SaveTarget.Unavailable("Permission denied accessing $subdirName directory.")
        } catch (e: Exception) {
            return SaveTarget.Unavailable("Could not access $subdirName directory: ${e.message ?: e.javaClass.simpleName}")
        }
        if (subDir == null) {
            return SaveTarget.Unavailable("Could not open or create $subdirName directory.")
        }
        return SaveTarget.Saf(safOps(subDir))
    }

    override fun internalSaveOps(): RecoverableFileOps =
        FileDirectoryOps(File(context.filesDir, "fallback_saves"))

    private fun internalCheatOps(): RecoverableFileOps =
        FileDirectoryOps(File(context.filesDir, "fallback_cheats"))

    private fun guideCacheDir(cartId: String, guideId: String): File =
        File(File(File(context.filesDir, "guide_cache"), sanitizeId(cartId)), sanitizeId(guideId))

    private fun resolveCartGuideDirOps(cartId: String, create: Boolean): Pair<SaveTarget, MigrationDirectoryOps?> {
        val safeId = sanitizeId(cartId)
        return when (val target = resolveGuideTarget()) {
            is SaveTarget.Unavailable -> target to null
            is SaveTarget.UnconfiguredInternal -> {
                val dir = File(File(context.filesDir, "fallback_guides"), safeId)
                val ops = if (dir.isDirectory || (create && dir.mkdirs())) FileDirectoryOps(dir) else null
                target to ops
            }
            is SaveTarget.Saf -> {
                val rootOps = target.ops as? MigrationDirectoryOps
                val cartOps = rootOps?.subdir(safeId, create = create)
                target to cartOps
            }
        }
    }

    var guideReaderPrefs: GuideReaderPrefs
        get() = GuideReaderPrefs(
            textScale = GuideTextScale.fromKey(prefs.getString("guide_text_scale", null)),
            wrapMode = GuideWrapMode.fromKey(prefs.getString("guide_wrap_mode", null)),
            showImages = prefs.getBoolean("guide_show_images", true)
        )
        set(value) {
            prefs.edit()
                .putString("guide_text_scale", value.textScale.key)
                .putString("guide_wrap_mode", value.wrapMode.key)
                .putBoolean("guide_show_images", value.showImages)
                .apply()
        }

    /** List loose `.txt`, `.html`, `.htm` files stored directly inside SAF `guides/`. */
    fun listSafGuideFiles(): List<SafRomEntry> {
        val guidesDir = getOrCreateSubdir("guides") ?: return emptyList()
        return guidesDir.listFiles()
            .filter { doc ->
                doc.isFile && GuideFormat.fromFileName(doc.name) != null
            }
            .mapNotNull { doc -> doc.name?.let { SafRomEntry(it, doc.uri) } }
            .sortedBy { it.name.lowercase() }
    }

    fun loadCartGuideLibrary(cartId: String): CartGuideLibrary = synchronized(guideLock) {
        val (_, ops) = resolveCartGuideDirOps(cartId, create = false)
        if (ops == null) return CartGuideLibrary()
        val raw = RecoverableFileReplacer.read(ops, GuideLibraryStore.MANIFEST_FILE)
            ?.toString(Charsets.UTF_8)
        return GuideLibraryStore.fromJsonString(raw)
    }

    private fun writeCartGuideLibraryLocked(ops: RecoverableFileOps, library: CartGuideLibrary): Boolean {
        val bytes = GuideLibraryStore.toJsonString(library).toByteArray(Charsets.UTF_8)
        return RecoverableFileReplacer.write(ops, GuideLibraryStore.MANIFEST_FILE, bytes)
    }

    /**
     * Streams a guide from [uri] using a fixed 32 KiB buffer: detects format, builds the
     * disk-backed index under `filesDir/guide_cache/`, stream-copies the original source
     * into durable SAF `guides/<cartId>/` (or internal fallback), and updates `guides.json`.
     */
    fun attachGuideFromUri(
        cartId: String,
        uri: Uri,
        displayName: String,
        customTitle: String? = null
    ): Result<AttachedGuide> = synchronized(guideLock) {
        val safeCartId = sanitizeId(cartId)
        val (target, cartOps) = resolveCartGuideDirOps(cartId, create = true)
        if (target is SaveTarget.Unavailable) {
            return Result.failure(IOException(target.reason))
        }
        if (cartOps == null) {
            return Result.failure(IOException("Could not open guides directory for this cartridge."))
        }

        val currentLibrary = loadCartGuideLibrary(cartId)
        if (currentLibrary.guides.size >= GuideLibraryStore.MAX_GUIDES_PER_CART) {
            return Result.failure(
                IllegalStateException("A cartridge can have at most ${GuideLibraryStore.MAX_GUIDES_PER_CART} attached guides.")
            )
        }

        val guideId = "g_" + UUID.randomUUID().toString().replace("-", "").take(10)
        val cacheParent = File(File(context.filesDir, "guide_cache"), safeCartId).apply { mkdirs() }
        val stageFile = File(cacheParent, "$guideId.import.tmp")
        val cacheDir = guideCacheDir(cartId, guideId)

        try {
            // Step 1: Stream-copy to local staging file with bounded 32 KiB buffer & format sniff.
            val (detectedFormat, totalBytes) = streamUriToStageFile(uri, displayName, stageFile)
            val destFileName = "$guideId.${detectedFormat.extension}"

            // Step 2: Stream-index from staging file into app-private cacheDir.
            val fallbackTitle = GuideLibraryStore.defaultTitleFromFileName(displayName)
            val meta = BufferedInputStream(FileInputStream(stageFile), GuideIndexLimits.STREAM_BUFFER_BYTES).use { stream ->
                when (detectedFormat) {
                    GuideFormat.TXT -> GuideTxtIndexer.index(stream, cacheDir, fallbackTitle)
                    GuideFormat.HTML -> GuideHtmlIndexer.index(stream, cacheDir, fallbackTitle)
                }
            }

            // Step 3: Stream-copy staging file to durable SAF / fallback destination.
            val copied = streamFileToCartGuideStorage(cartId, destFileName, stageFile, detectedFormat)
            if (!copied) {
                GuideIndexCodec.deleteRecursivelySafe(cacheDir)
                return Result.failure(IOException("Failed to save guide copy to storage."))
            }

            // Step 4: Commit updated per-cart guides manifest atomically.
            val chosenTitle = GuideLibraryStore.sanitizeTitle(
                customTitle?.takeIf { it.isNotBlank() } ?: meta.detectedTitle.ifBlank { fallbackTitle },
                fallbackTitle
            )
            val attached = AttachedGuide(
                id = guideId,
                title = chosenTitle,
                format = detectedFormat,
                fileName = destFileName,
                sourceName = displayName.ifBlank { destFileName },
                sizeBytes = totalBytes,
                sha256 = meta.sourceSha256,
                addedAtMs = System.currentTimeMillis(),
                position = GuidePosition()
            )
            val updated = GuideLibraryStore.addGuide(currentLibrary, attached).getOrElse { err ->
                deleteCartGuideSourceFile(cartId, destFileName)
                GuideIndexCodec.deleteRecursivelySafe(cacheDir)
                return Result.failure(err)
            }
            if (!writeCartGuideLibraryLocked(cartOps, updated)) {
                deleteCartGuideSourceFile(cartId, destFileName)
                GuideIndexCodec.deleteRecursivelySafe(cacheDir)
                return Result.failure(IOException("Failed to update guides manifest."))
            }
            Result.success(attached)
        } catch (e: Exception) {
            GuideIndexCodec.deleteRecursivelySafe(cacheDir)
            Result.failure(e)
        } finally {
            runCatching { stageFile.delete() }
        }
    }

    /**
     * Opens a disk-backed [GuideDocumentReader] for [guide], rebuilding the local index cache
     * transparently from durable storage if missing or stale (e.g., after app reinstall).
     */
    fun openGuideReader(cartId: String, guide: AttachedGuide): Result<GuideDocumentReader> {
        val cacheDir = guideCacheDir(cartId, guide.id)
        if (!GuideIndexCodec.isCacheValid(cacheDir, guide.sha256)) {
            val rebuildResult = synchronized(guideLock) {
                if (GuideIndexCodec.isCacheValid(cacheDir, guide.sha256)) {
                    Result.success(Unit)
                } else {
                    rebuildGuideCacheLocked(cartId, guide, cacheDir)
                }
            }
            if (rebuildResult.isFailure) {
                return Result.failure(rebuildResult.exceptionOrNull() ?: IOException("Could not rebuild guide index."))
            }
        }
        return runCatching { GuideDocumentReader.open(cacheDir) }
    }

    fun saveGuidePosition(cartId: String, guideId: String, position: GuidePosition): Boolean = synchronized(guideLock) {
        val (_, ops) = resolveCartGuideDirOps(cartId, create = false)
        if (ops == null) return false
        val current = loadCartGuideLibrary(cartId)
        if (current.findById(guideId) == null) return false
        val updated = GuideLibraryStore.updatePosition(current, guideId, position, markActive = true)
        writeCartGuideLibraryLocked(ops, updated)
    }

    fun renameCartGuide(cartId: String, guideId: String, newTitle: String): Result<CartGuideLibrary> = synchronized(guideLock) {
        val (target, ops) = resolveCartGuideDirOps(cartId, create = false)
        if (target is SaveTarget.Unavailable) return Result.failure(IOException(target.reason))
        if (ops == null) return Result.failure(IOException("Guides directory is unavailable."))
        val current = loadCartGuideLibrary(cartId)
        if (current.findById(guideId) == null) return Result.failure(IOException("Guide not found."))
        val updated = GuideLibraryStore.renameGuide(current, guideId, newTitle)
        if (!writeCartGuideLibraryLocked(ops, updated)) {
            return Result.failure(IOException("Failed to update guides manifest."))
        }
        Result.success(updated)
    }

    fun reorderCartGuide(cartId: String, guideId: String, delta: Int): Result<CartGuideLibrary> = synchronized(guideLock) {
        val (target, ops) = resolveCartGuideDirOps(cartId, create = false)
        if (target is SaveTarget.Unavailable) return Result.failure(IOException(target.reason))
        if (ops == null) return Result.failure(IOException("Guides directory is unavailable."))
        val current = loadCartGuideLibrary(cartId)
        val updated = GuideLibraryStore.moveGuide(current, guideId, delta)
        if (updated == current) return Result.success(current)
        if (!writeCartGuideLibraryLocked(ops, updated)) {
            return Result.failure(IOException("Failed to update guides manifest."))
        }
        Result.success(updated)
    }

    fun resetCartGuidePosition(cartId: String, guideId: String): Result<CartGuideLibrary> = synchronized(guideLock) {
        val (target, ops) = resolveCartGuideDirOps(cartId, create = false)
        if (target is SaveTarget.Unavailable) return Result.failure(IOException(target.reason))
        if (ops == null) return Result.failure(IOException("Guides directory is unavailable."))
        val current = loadCartGuideLibrary(cartId)
        val updated = GuideLibraryStore.resetPosition(current, guideId)
        if (!writeCartGuideLibraryLocked(ops, updated)) {
            return Result.failure(IOException("Failed to update guides manifest."))
        }
        Result.success(updated)
    }

    fun removeCartGuide(cartId: String, guideId: String): Result<CartGuideLibrary> = synchronized(guideLock) {
        val (target, ops) = resolveCartGuideDirOps(cartId, create = false)
        if (target is SaveTarget.Unavailable) return Result.failure(IOException(target.reason))
        if (ops == null) return Result.failure(IOException("Guides directory is unavailable."))
        val current = loadCartGuideLibrary(cartId)
        val removed = current.findById(guideId)
            ?: return Result.failure(IOException("Guide not found."))
        val updated = GuideLibraryStore.removeGuide(current, guideId)
        if (!writeCartGuideLibraryLocked(ops, updated)) {
            return Result.failure(IOException("Failed to update guides manifest."))
        }
        deleteCartGuideSourceFile(cartId, removed.fileName)
        GuideIndexCodec.deleteRecursivelySafe(guideCacheDir(cartId, guideId))
        Result.success(updated)
    }

    private fun streamUriToStageFile(uri: Uri, displayName: String, stageFile: File): Pair<GuideFormat, Long> {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Could not open '$displayName'.")
        input.use { stream ->
            val buf = ByteArray(GuideIndexLimits.STREAM_BUFFER_BYTES)
            var firstLen = 0
            while (firstLen < buf.size) {
                val n = stream.read(buf, firstLen, buf.size - firstLen)
                if (n <= 0) break
                firstLen += n
            }
            if (firstLen == 0) {
                throw GuideIndexException("Selected guide file is empty.")
            }
            val format = GuideFormatDetector.detect(displayName, buf, firstLen)
                ?: throw GuideIndexException("Unsupported file format. Choose a .txt (GameFAQs) or .html (SingleFile) guide.")
            val maxBytes = when (format) {
                GuideFormat.TXT -> GuideIndexLimits.MAX_TXT_BYTES
                GuideFormat.HTML -> GuideIndexLimits.MAX_HTML_BYTES
            }
            var total = firstLen.toLong()
            if (total > maxBytes) {
                throw GuideIndexException("Guide exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MiB).")
            }
            BufferedOutputStream(FileOutputStream(stageFile), GuideIndexLimits.STREAM_BUFFER_BYTES).use { out ->
                out.write(buf, 0, firstLen)
                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) {
                        throw GuideIndexException("Guide exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MiB).")
                    }
                    out.write(buf, 0, n)
                }
                out.flush()
            }
            return format to total
        }
    }

    private fun streamFileToCartGuideStorage(
        cartId: String,
        fileName: String,
        sourceFile: File,
        format: GuideFormat
    ): Boolean {
        val safeCartId = sanitizeId(cartId)
        val mime = if (format == GuideFormat.HTML) "text/html" else "text/plain"
        return when (resolveGuideTarget()) {
            is SaveTarget.Unavailable -> false
            is SaveTarget.UnconfiguredInternal -> {
                val dir = File(File(context.filesDir, "fallback_guides"), safeCartId).apply { mkdirs() }
                val tmp = File(dir, "$fileName.tmp")
                val dest = File(dir, fileName)
                try {
                    FileInputStream(sourceFile).use { input ->
                        FileOutputStream(tmp).use { fos ->
                            copyStreamChunked(input, fos)
                            fos.flush()
                            fos.fd.sync()
                        }
                    }
                    if (dest.exists()) dest.delete()
                    tmp.renameTo(dest)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed writing internal guide '$fileName'", e)
                    runCatching { tmp.delete() }
                    false
                }
            }
            is SaveTarget.Saf -> {
                val guidesRoot = getOrCreateSubdir("guides") ?: return false
                val cartDir = guidesRoot.findFile(safeCartId)?.takeIf { it.isDirectory }
                    ?: guidesRoot.createDirectory(safeCartId)
                    ?: return false
                try {
                    cartDir.findFile(fileName)?.delete()
                    val doc = cartDir.createFile(mime, fileName) ?: return false
                    context.contentResolver.openFileDescriptor(doc.uri, "wt")?.use { pfd ->
                        FileInputStream(sourceFile).use { input ->
                            FileOutputStream(pfd.fileDescriptor).use { fos ->
                                copyStreamChunked(input, fos)
                                fos.flush()
                                pfd.fileDescriptor.sync()
                            }
                        }
                    } ?: return false
                    true
                } catch (e: Exception) {
                    Log.e(TAG, "Failed writing SAF guide '$fileName'", e)
                    false
                }
            }
        }
    }

    private fun openCartGuideSourceStream(cartId: String, fileName: String): InputStream? {
        val safeCartId = sanitizeId(cartId)
        return when (resolveGuideTarget()) {
            is SaveTarget.Unavailable -> null
            is SaveTarget.UnconfiguredInternal -> {
                val file = File(File(File(context.filesDir, "fallback_guides"), safeCartId), fileName)
                if (file.isFile) FileInputStream(file) else null
            }
            is SaveTarget.Saf -> {
                val guidesRoot = getOrCreateSubdir("guides") ?: return null
                val cartDir = guidesRoot.findFile(safeCartId)?.takeIf { it.isDirectory } ?: return null
                val doc = cartDir.findFile(fileName) ?: return null
                context.contentResolver.openInputStream(doc.uri)
            }
        }
    }

    private fun deleteCartGuideSourceFile(cartId: String, fileName: String) {
        val safeCartId = sanitizeId(cartId)
        when (resolveGuideTarget()) {
            is SaveTarget.Unavailable -> Unit
            is SaveTarget.UnconfiguredInternal -> {
                runCatching {
                    File(File(File(context.filesDir, "fallback_guides"), safeCartId), fileName).delete()
                }
            }
            is SaveTarget.Saf -> {
                runCatching {
                    val guidesRoot = getOrCreateSubdir("guides")
                    val cartDir = guidesRoot?.findFile(safeCartId)?.takeIf { it.isDirectory }
                    cartDir?.findFile(fileName)?.delete()
                }
            }
        }
    }

    private fun rebuildGuideCacheLocked(cartId: String, guide: AttachedGuide, cacheDir: File): Result<Unit> {
        val stream = openCartGuideSourceStream(cartId, guide.fileName)
            ?: return Result.failure(IOException("Guide source file '${guide.title}' could not be found in storage."))
        return runCatching {
            BufferedInputStream(stream, GuideIndexLimits.STREAM_BUFFER_BYTES).use { buffered ->
                when (guide.format) {
                    GuideFormat.TXT -> GuideTxtIndexer.index(buffered, cacheDir, guide.title)
                    GuideFormat.HTML -> GuideHtmlIndexer.index(buffered, cacheDir, guide.title)
                }
            }
            Unit
        }
    }

    private fun copyStreamChunked(input: InputStream, output: FileOutputStream) {
        val buf = ByteArray(GuideIndexLimits.STREAM_BUFFER_BYTES)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
        }
    }

    private fun internalSavesMigrationOps(): MigrationDirectoryOps? =
        File(context.filesDir, "fallback_saves").takeIf { it.isDirectory }?.let { FileDirectoryOps(it) }

    private fun internalStatesMigrationOps(): MigrationDirectoryOps? =
        File(context.filesDir, "fallback_states").takeIf { it.isDirectory }?.let { FileDirectoryOps(it) }

    private fun internalCheatsMigrationOps(): MigrationDirectoryOps? =
        File(context.filesDir, "fallback_cheats").takeIf { it.isDirectory }?.let { FileDirectoryOps(it) }

    fun inspectInternalFallbackData(): InternalDataInventory =
        InternalDataMigrator.inspectInventory(
            internalSaves = internalSavesMigrationOps(),
            internalStates = internalStatesMigrationOps(),
            internalCheats = internalCheatsMigrationOps()
        )

    fun migrateInternalDataToSaf(): Result<InternalMigrationReport> {
        val root = getRootDocument()
            ?: return Result.failure(IOException("Data folder is not configured or unavailable."))
        if (!root.canWrite()) {
            return Result.failure(IOException("Data folder is not writable."))
        }
        val safSaves = getOrCreateSubdir("saves")?.let { SafDirectoryOps(context, it) }
        val safStates = getOrCreateSubdir("states")?.let { SafDirectoryOps(context, it) }
        val safCheats = getOrCreateSubdir("cheats")?.let { SafDirectoryOps(context, it) }
        val report = InternalDataMigrator.migrate(
            internalSaves = internalSavesMigrationOps(),
            safSaves = safSaves,
            internalStates = internalStatesMigrationOps(),
            safStates = safStates,
            internalCheats = internalCheatsMigrationOps(),
            safCheats = safCheats,
            runSavesLocked = { block -> synchronized(SafStorageBridge.batteryLock) { block() } },
            runCheatsLocked = { block -> synchronized(cheatLock) { block() } }
        )
        return Result.success(report)
    }

    fun resolveInternalMigrationConflict(
        conflict: InternalMigrationConflict,
        choice: MigrationConflictChoice
    ): Result<Unit> {
        val root = getRootDocument()
            ?: return Result.failure(IOException("Data folder is not configured or unavailable."))
        if (!root.canWrite()) {
            return Result.failure(IOException("Data folder is not writable."))
        }

        fun run(): Result<Unit> {
            val (srcDir, dstDir) = when (conflict.category) {
                MigrationCategory.SAVE -> {
                    internalSavesMigrationOps() to getOrCreateSubdir("saves")?.let { SafDirectoryOps(context, it) }
                }
                MigrationCategory.STATE -> {
                    val srcRoot = internalStatesMigrationOps()
                    val dstRoot = getOrCreateSubdir("states")?.let { SafDirectoryOps(context, it) }
                    val srcSub = if (conflict.subDir.isNotEmpty()) srcRoot?.subdir(conflict.subDir, create = false) else srcRoot
                    val dstSub = if (conflict.subDir.isNotEmpty()) dstRoot?.subdir(conflict.subDir, create = true) else dstRoot
                    srcSub to dstSub
                }
                MigrationCategory.CHEAT -> {
                    internalCheatsMigrationOps() to getOrCreateSubdir("cheats")?.let { SafDirectoryOps(context, it) }
                }
            }
            val result = InternalDataMigrator.resolveConflict(
                conflict = conflict,
                choice = choice,
                srcDir = srcDir,
                dstDir = dstDir,
                onSafKeptForBatterySave = { cartIdHint ->
                    resumeStore.invalidate(cartIdHint)
                }
            )
            if (result.isSuccess && conflict.category == MigrationCategory.STATE) {
                internalStatesMigrationOps()?.deleteIfEmpty()
            }
            return result
        }

        return when (conflict.category) {
            MigrationCategory.SAVE -> synchronized(SafStorageBridge.batteryLock) { run() }
            MigrationCategory.CHEAT -> synchronized(cheatLock) { run() }
            MigrationCategory.STATE -> run()
        }
    }

    fun readSaveFile(fileName: String): ByteArray? =
        when (val res = bridge.readSaveResult(fileName)) {
            is SaveReadResult.Loaded -> res.bytes
            is SaveReadResult.Missing -> null
            is SaveReadResult.Failed -> null
        }

    /**
     * Atomic SAF persistence protocol via [RecoverableFileReplacer]:
     * 1. Write full bytes to `<name>.tmp` + fsync via ParcelFileDescriptor and verify read-back.
     * 2. Retain a verified `<name>.bak` copy of the prior file until `<name>` reads back cleanly.
     * 3. Promote via DocumentsContract.renameDocument (with verified copy fallback on providers
     *    that reject renameDocument) and clean up `.tmp`/`.bak` only after final verification.
     *
     * Never silently falls back to internal storage when a SAF tree is configured.
     */
    fun writeSaveFileAtomic(fileName: String, data: ByteArray): Boolean =
        when (val target = resolveSaveTarget()) {
            is SaveTarget.Unavailable -> false
            is SaveTarget.UnconfiguredInternal -> RecoverableFileReplacer.write(internalSaveOps(), fileName, data)
            is SaveTarget.Saf -> RecoverableFileReplacer.write(target.ops, fileName, data)
        }

    /** Extract bundled curated GB/GBC shaders from APK assets to filesDir/shaders/. */
    fun extractBundledShaders(): File {
        val outRoot = File(context.filesDir, "shaders").apply { mkdirs() }
        copyAssetDir("shaders", outRoot)
        return outRoot
    }

    /** Extract minimal C11 + gbrt.h + recomp_cart_abi.h compiler headers for on-device libtcc. */
    fun extractBundledCompilerHeaders(): File {
        val outRoot = File(context.filesDir, "compiler_headers").apply { mkdirs() }
        copyAssetDir("compiler_headers", outRoot)
        return outRoot
    }

    /** List user-provided .gb / .gbc / .zip ROMs inside the SAF roms/ directory. */
    fun listSafRoms(): List<SafRomEntry> {
        val romsDir = getOrCreateSubdir("roms") ?: return emptyList()
        return romsDir.listFiles()
            .filter { doc ->
                val n = doc.name?.lowercase() ?: ""
                doc.isFile && (n.endsWith(".gb") || n.endsWith(".gbc") || n.endsWith(".zip"))
            }
            .mapNotNull { doc -> doc.name?.let { SafRomEntry(it, doc.uri) } }
            .sortedBy { it.name.lowercase() }
    }

    /**
     * Copy a SAF or OpenDocument ROM URI to an app-private cache file for compilation.
     * Transparently extracts the first .gb/.gbc ROM entry when given a .zip archive.
     */
    fun stageRomUriToCache(uri: Uri, displayName: String): File {
        val cacheDir = File(context.cacheDir, "compile_roms").apply { mkdirs() }
        val lower = displayName.lowercase()
        if (lower.endsWith(".zip")) {
            val maxRomBytes = 16L * 1024L * 1024L
            context.contentResolver.openInputStream(uri)?.use { raw ->
                ZipInputStream(raw).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val base = File(entry.name).name
                            val entryLower = base.lowercase()
                            if (entryLower.endsWith(".gb") || entryLower.endsWith(".gbc")) {
                                val ext = entryLower.substringAfterLast('.', "gb")
                                val safeName = sanitizeId(base.substringBeforeLast('.')) + "." + ext
                                val dst = File(cacheDir, safeName)
                                FileOutputStream(dst).use { out ->
                                    val buf = ByteArray(16384)
                                    var total = 0L
                                    while (true) {
                                        val n = zis.read(buf)
                                        if (n <= 0) break
                                        total += n
                                        if (total > maxRomBytes) {
                                            dst.delete()
                                            error("ROM entry '$base' exceeds 16 MiB limit")
                                        }
                                        out.write(buf, 0, n)
                                    }
                                }
                                return dst
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            } ?: error("Could not read archive '$displayName'")
            error("Archive '$displayName' does not contain a .gb or .gbc ROM")
        }

        val safeName = sanitizeId(displayName.substringBeforeLast('.')) + "." +
            displayName.substringAfterLast('.', "gb").lowercase()
        val dst = File(cacheDir, safeName)
        context.contentResolver.openInputStream(uri)?.use { inp ->
            FileOutputStream(dst).use { out -> inp.copyTo(out) }
        } ?: error("Could not read ROM '$displayName'")
        return dst
    }

    /** Inspect a SAF or OpenDocument ROM URI header and SHA-256 without writing to disk. */
    fun inspectRomUri(uri: Uri, displayName: String): InspectedRomInfo {
        return context.contentResolver.openInputStream(uri)?.use { inp ->
            RomHeaderInspector.inspectRomStream(inp, displayName)
        } ?: throw IOException("Could not read ROM '$displayName'")
    }

    /**
     * Find an already-installed cartridge by its SHA-256 digest without triggering SAF sync.
     */
    fun findInstalledCartBySha256(romSha256: String): CartEntry? {
        val needle = romSha256.trim().lowercase()
        if (needle.isEmpty()) return null
        val libRoot = File(context.filesDir, "library")
        if (!libRoot.isDirectory) return null
        val dirs = libRoot.listFiles()
            ?.filter { it.isDirectory && File(it, "cart.so").isFile }
            ?.sortedBy { it.name }
            ?: return null
        for (dir in dirs) {
            val manifest = readManifest(dir)
            val sha = manifest.optString("rom_sha256", "").trim().lowercase()
            if (sha == needle) {
                return buildCartEntry(dir, manifest)
            }
        }
        return null
    }

    /**
     * Install an on-device compiled cart .so + paired ROM into filesDir/library/<cart_id>/.
     * Unlinks any prior read-only cart.so before replacing so API 34+ DCL stays clean.
     */
    fun installCompiledCart(
        metadata: JSONObject,
        tempSo: File,
        tempRom: File,
        customTitle: String? = null,
        artworkChange: ArtworkChange = ArtworkChange.Keep,
        originalRomName: String? = null
    ): CartEntry {
        val cartId = sanitizeId(metadata.optString("cart_id", "cart"))
        val libRoot = File(context.filesDir, "library").apply { mkdirs() }
        val destDir = File(libRoot, cartId).apply { mkdirs() }

        val destOps = FileDirectoryOps(destDir)
        val existingManifest = if (RecoverableFileReplacer.exists(destOps, "manifest.json")) {
            readManifest(destDir)
        } else {
            null
        }
        val existingFields = existingManifest?.let { readCustomizationFields(it, cartId) }
        val existingDisplayOverride = existingManifest?.let { readDisplayOverride(it) }

        val destSo = File(destDir, "cart.so")
        if (destSo.exists()) destSo.delete()
        if (!tempSo.renameTo(destSo)) {
            tempSo.copyTo(destSo, overwrite = true)
            tempSo.delete()
        }
        destSo.setReadOnly()

        val destRom = File(destDir, "rom.gb")
        if (tempRom.isFile) {
            if (destRom.exists()) destRom.delete()
            if (!tempRom.renameTo(destRom)) {
                tempRom.copyTo(destRom, overwrite = true)
                tempRom.delete()
            }
        }

        val romHeaderTitle = metadata.optString("title", cartId)
        val customized = CartCustomization.applyCustomization(
            ops = FileDirectoryOps(destDir),
            existing = existingFields,
            romHeaderTitle = romHeaderTitle,
            customTitle = customTitle,
            artworkChange = artworkChange,
            nowMs = System.currentTimeMillis()
        )

        val manifest = JSONObject().apply {
            put("cart_id", cartId)
            val manifestRomName = originalRomName
                ?: existingManifest?.optString("rom_filename", "")?.takeIf { it.isNotEmpty() }
            if (manifestRomName != null) {
                put("rom_filename", manifestRomName)
            }
            put("rom_sha256", metadata.optString("rom_sha256", ""))
            put("rom_size", metadata.optLong("rom_size", 0L))
            put("mbc_type", metadata.optInt("mbc_type", 0))
            put("cgb_flag", metadata.optInt("cgb_flag", 0))
            put("has_battery", metadata.optBoolean("has_battery", false))
            put("has_rtc", metadata.optBoolean("has_rtc", false))
            put("abi_major", 1)
            put("abi_minor", 0)
            put("embedded_rom", false)
            put("compiler_backend", metadata.optString("backend", "libtcc"))
            put("baked_patches", metadata.optInt("patches_applied", 0))
            applyFieldsToManifest(this, customized)
            applyDisplayOverrideToManifest(this, existingDisplayOverride)
        }
        writeManifestAtomic(destDir, manifest)
        val installed = buildCartEntry(destDir, manifest)
        return if (originalRomName == null) installed else finishCartImport(installed)
    }

    /**
     * Update an installed cartridge's display title and/or custom artwork atomically.
     * Reusable by Milestone 18 per-game settings.
     */
    fun updateCartCustomization(
        cartId: String,
        customTitle: String?,
        artworkChange: ArtworkChange
    ): CartEntry? {
        val destDir = File(File(context.filesDir, "library"), sanitizeId(cartId))
        val destOps = FileDirectoryOps(destDir)
        if (!File(destDir, "cart.so").isFile || !RecoverableFileReplacer.exists(destOps, "manifest.json")) {
            return null
        }
        val manifest = readManifest(destDir)
        val existingFields = readCustomizationFields(manifest, destDir.name)
        val customized = CartCustomization.applyCustomization(
            ops = FileDirectoryOps(destDir),
            existing = existingFields,
            romHeaderTitle = existingFields.romTitle,
            customTitle = customTitle,
            artworkChange = artworkChange,
            nowMs = System.currentTimeMillis()
        )
        applyFieldsToManifest(manifest, customized)
        writeManifestAtomic(destDir, manifest)
        return buildCartEntry(destDir, manifest)
    }

    /**
     * Copy custom title and artwork from one installed cartridge to another
     * (e.g., after baking Game Genie patches into a new cart).
     */
    fun copyCartCustomization(
        fromCartId: String,
        toCartId: String,
        patchedTitle: Boolean = false
    ): CartEntry? {
        val libRoot = File(context.filesDir, "library")
        val srcDir = File(libRoot, sanitizeId(fromCartId))
        val dstDir = File(libRoot, sanitizeId(toCartId))
        if (!File(srcDir, "cart.so").isFile || !File(dstDir, "cart.so").isFile) {
            return null
        }

        val srcManifest = readManifest(srcDir)
        val srcFields = readCustomizationFields(srcManifest, srcDir.name)
        val srcDisplayOverride = readDisplayOverride(srcManifest)
        val dstManifest = readManifest(dstDir)
        val dstFields = readCustomizationFields(dstManifest, dstDir.name)

        val desiredTitle = if (patchedTitle) {
            CartCustomization.formatPatchedTitle(srcFields.title)
        } else {
            srcFields.title
        }

        val srcOps = FileDirectoryOps(srcDir)
        val dstOps = FileDirectoryOps(dstDir)
        val sameCart = srcDir.canonicalFile == dstDir.canonicalFile
        val hasArtwork = if (sameCart) {
            srcFields.artworkFile.isNotEmpty() &&
                RecoverableFileReplacer.exists(srcOps, srcFields.artworkFile)
        } else {
            val copied = srcFields.artworkFile.isNotEmpty() &&
                CartCustomization.copyArtwork(srcOps, dstOps, srcFields.artworkFile)
            if (!copied) {
                RecoverableFileReplacer.delete(dstOps, CartCustomization.ARTWORK_FILE_NAME)
            }
            copied
        }

        val updated = CartCustomizationFields(
            title = RomHeaderInspector.normalizeCustomTitle(desiredTitle, dstFields.romTitle),
            romTitle = dstFields.romTitle.ifBlank { srcFields.romTitle },
            artworkFile = if (hasArtwork) {
                if (sameCart) srcFields.artworkFile else CartCustomization.ARTWORK_FILE_NAME
            } else {
                ""
            },
            artworkFitMode = if (hasArtwork) srcFields.artworkFitMode else ArtworkFitMode.CROP,
            artworkUpdatedAt = if (sameCart) dstFields.artworkUpdatedAt else System.currentTimeMillis()
        )
        applyFieldsToManifest(dstManifest, updated)
        if (srcDisplayOverride != null) {
            applyDisplayOverrideToManifest(dstManifest, srcDisplayOverride)
        }
        writeManifestAtomic(dstDir, dstManifest)
        return buildCartEntry(dstDir, dstManifest)
    }

    /**
     * Read a single installed cartridge entry by ID without scanning SAF `bundles/`.
     * Falls back to scanning installed library manifests when a legacy/imported cart directory
     * name differs from its manifest `cart_id`.
     */
    fun getCartById(cartId: String, resolveRom: Boolean = true): CartEntry? {
        val dir = File(File(context.filesDir, "library"), sanitizeId(cartId))
        val ops = FileDirectoryOps(dir)
        if (File(dir, "cart.so").isFile && RecoverableFileReplacer.exists(ops, "manifest.json")) {
            return buildCartEntry(dir, readManifest(dir), resolveRom)
        }
        val safeTarget = sanitizeId(cartId)
        return installedCarts(resolveRom).firstOrNull {
            it.cartId == cartId || sanitizeId(it.cartId) == safeTarget
        }
    }

    /**
     * Persist or clear a cartridge's per-game display override atomically in `manifest.json`.
     */
    fun updateCartDisplayOverride(cartId: String, override: GameDisplayOverride?): CartEntry? {
        val destDir = File(File(context.filesDir, "library"), sanitizeId(cartId))
        val destOps = FileDirectoryOps(destDir)
        if (!File(destDir, "cart.so").isFile || !RecoverableFileReplacer.exists(destOps, "manifest.json")) {
            return null
        }
        val manifest = readManifest(destDir)
        applyDisplayOverrideToManifest(manifest, override)
        writeManifestAtomic(destDir, manifest)
        return buildCartEntry(destDir, manifest)
    }

    private fun copyAssetDir(assetPath: String, destDir: File) {
        val entries = context.assets.list(assetPath) ?: return
        destDir.mkdirs()
        for (name in entries) {
            val childAsset = "$assetPath/$name"
            val subEntries = context.assets.list(childAsset)
            val destFile = File(destDir, name)
            if (subEntries != null && subEntries.isNotEmpty()) {
                copyAssetDir(childAsset, destFile)
            } else {
                context.assets.open(childAsset).use { inp ->
                    FileOutputStream(destFile).use { out -> inp.copyTo(out) }
                }
            }
        }
    }

    fun listShaderPresets(): List<ShaderPresetEntry> {
        val shadersDir = File(context.filesDir, "shaders")
        val list = mutableListOf(
            ShaderPresetEntry("None (Sharp Nearest)", "", "")
        )
        val curated = listOf(
            "Sharp Shimmerless (Balanced)" to "sharp-shimmerless.slangp",
            "Pixellate (Linear Balanced)" to "pixellate.slangp",
            "Dot Matrix (Balanced)" to "dot-balanced.slangp",
            "LCD3x GBC (Balanced)" to "lcd3x-gbc-balanced.slangp",
            "Simple LCD DMG (Balanced)" to "simple-lcd-dmg-balanced.slangp",
            "Simple LCD GBC (Balanced)" to "simple-lcd-gbc-balanced.slangp",
            "Dot Matrix (Pixellate)" to "dot-pixellate.slangp",
            "LCD3x GBC (Pixellate)" to "lcd3x-gbc-pixellate.slangp",
            "Simple LCD DMG (Pixellate)" to "simple-lcd-dmg-pixellate.slangp",
            "Simple LCD GBC (Pixellate)" to "simple-lcd-gbc-pixellate.slangp",
            "DMG Dot Matrix" to "dmg-dot-matrix.slangp",
            "GB Pocket LCD" to "gb-pocket-lcd.slangp",
            "GBC Color + Grid" to "gbc-color-grid.slangp",
            "LCD Ghosting Only" to "lcd-ghosting.slangp"
        )
        for ((label, filename) in curated) {
            val f = File(shadersDir, filename)
            if (f.isFile) {
                list.add(ShaderPresetEntry(label, f.absolutePath, filename))
            }
        }
        return list
    }

    /**
     * Resolve a persisted shader preset preference (either a stable filename key or a legacy
     * absolute path) to its current extracted file path, or "" if unavailable.
     */
    fun resolveShaderPresetPath(savedValue: String, presets: List<ShaderPresetEntry> = listShaderPresets()): String {
        if (savedValue.isEmpty()) return ""
        val byExact = presets.firstOrNull { it.path == savedValue || it.key == savedValue }
        if (byExact != null) return byExact.path
        val fileName = File(savedValue).name
        if (fileName.isNotEmpty()) {
            val byName = presets.firstOrNull { it.key == fileName }
            if (byName != null) return byName.path
        }
        return if (File(savedValue).isFile) savedValue else ""
    }

    /**
     * Imports a user-picked `.rcb` zip bundle (cart.so + manifest.json) or standalone `.so`
     * into `filesDir/library/<cart_id>/` and resolves any matching external ROM from SAF `roms/`.
     */
    fun importBundleOrSo(uri: Uri, displayName: String): CartEntry {
        val libRoot = File(context.filesDir, "library").apply { mkdirs() }
        val lower = displayName.lowercase()

        if (lower.endsWith(".rcb") || lower.endsWith(".zip")) {
            val tempDir = File(context.cacheDir, "import_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                context.contentResolver.openInputStream(uri)?.use { rawIn ->
                    ZipInputStream(rawIn).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            if (!entry.isDirectory) {
                                val base = File(entry.name).name
                                if (base == "cart.so" || base == "manifest.json") {
                                    FileOutputStream(File(tempDir, base)).use { fos ->
                                        zis.copyTo(fos)
                                    }
                                }
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                } ?: error("Could not open selected bundle")

                val soFile = File(tempDir, "cart.so")
                val manifestFile = File(tempDir, "manifest.json")
                require(soFile.isFile) { "Bundle is missing cart.so" }

                val manifest = if (manifestFile.isFile) {
                    JSONObject(manifestFile.readText())
                } else {
                    JSONObject()
                }
                val cartId = sanitizeId(
                    manifest.optString("cart_id", displayName.substringBeforeLast('.'))
                )
                val destDir = File(libRoot, cartId).apply { mkdirs() }
                val destSo = File(destDir, "cart.so")
                soFile.copyTo(destSo, overwrite = true)

                if (!manifest.has("cart_id")) manifest.put("cart_id", cartId)
                if (!manifest.has("title")) manifest.put("title", cartId)
                if (!manifest.has("rom_filename")) manifest.put("rom_filename", displayName)
                File(destDir, "manifest.json").writeText(manifest.toString(2))

                return finishCartImport(buildCartEntry(destDir, manifest))
            } finally {
                tempDir.deleteRecursively()
            }
        } else {
            val cartId = sanitizeId(displayName.substringBeforeLast('.'))
            val destDir = File(libRoot, cartId).apply { mkdirs() }
            val destSo = File(destDir, "cart.so")
            context.contentResolver.openInputStream(uri)?.use { inp ->
                FileOutputStream(destSo).use { out -> inp.copyTo(out) }
            } ?: error("Could not open selected .so file")

            val manifest = JSONObject().apply {
                put("cart_id", cartId)
                put("title", displayName.substringBeforeLast('.'))
                put("rom_filename", displayName)
                put("embedded_rom", true)
            }
            File(destDir, "manifest.json").writeText(manifest.toString(2))
            return finishCartImport(buildCartEntry(destDir, manifest))
        }
    }

    /** Also imports any new `.rcb` bundles placed directly in SAF `bundles/`. */
    fun syncBundlesFromSaf() {
        val bundlesDir = getOrCreateSubdir("bundles") ?: return
        val libRoot = File(context.filesDir, "library").apply { mkdirs() }
        for (doc in bundlesDir.listFiles()) {
            val name = doc.name ?: continue
            if (!name.lowercase().endsWith(".rcb") && !name.lowercase().endsWith(".so")) continue
            val stemId = sanitizeId(name.substringBeforeLast('.'))
            val existing = File(File(libRoot, stemId), "cart.so")
            if (!existing.isFile) {
                runCatching { importBundleOrSo(doc.uri, name) }
                    .onFailure { Log.w(TAG, "Skipping SAF bundle '$name': ${it.message}") }
            }
        }
    }

    fun listInstalledCarts(): List<CartEntry> {
        syncBundlesFromSaf()
        return installedCarts()
    }

    private fun installedCarts(resolveRom: Boolean = true): List<CartEntry> {
        val libRoot = File(context.filesDir, "library")
        if (!libRoot.isDirectory) return emptyList()
        return libRoot.listFiles()
            ?.filter { it.isDirectory && File(it, "cart.so").isFile }
            ?.mapNotNull { dir ->
                buildCartEntry(dir, readManifest(dir), resolveRom)
            }
            ?.sortedBy { it.title.lowercase() }
            ?: emptyList()
    }

    private fun readManifest(dir: File): JSONObject {
        return runCatching {
            val bytes = RecoverableFileReplacer.read(FileDirectoryOps(dir), "manifest.json")
            if (bytes != null) JSONObject(String(bytes, Charsets.UTF_8)) else JSONObject()
        }.getOrDefault(JSONObject())
    }

    private fun readCustomizationFields(
        manifest: JSONObject,
        fallbackTitle: String
    ): CartCustomizationFields {
        val title = manifest.optString(CartCustomization.KEY_TITLE, fallbackTitle)
        val romTitle = manifest.optString(CartCustomization.KEY_ROM_TITLE, title).ifBlank { title }
        val artworkFile = manifest.optString(CartCustomization.KEY_ARTWORK_FILE, "")
        val fitMode = ArtworkFitMode.fromKey(
            manifest.optString(CartCustomization.KEY_ARTWORK_FIT, "")
        )
        val updatedAt = manifest.optLong(CartCustomization.KEY_ARTWORK_UPDATED_AT, 0L)
        return CartCustomizationFields(
            title = title,
            romTitle = romTitle,
            artworkFile = artworkFile,
            artworkFitMode = fitMode,
            artworkUpdatedAt = updatedAt
        )
    }

    private fun applyFieldsToManifest(manifest: JSONObject, fields: CartCustomizationFields) {
        manifest.put(CartCustomization.KEY_TITLE, fields.title)
        manifest.put(CartCustomization.KEY_ROM_TITLE, fields.romTitle)
        manifest.put(CartCustomization.KEY_ARTWORK_FILE, fields.artworkFile)
        manifest.put(CartCustomization.KEY_ARTWORK_FIT, fields.artworkFitMode.key)
        manifest.put(CartCustomization.KEY_ARTWORK_UPDATED_AT, fields.artworkUpdatedAt)
    }

    private fun readDisplayOverride(manifest: JSONObject): GameDisplayOverride? {
        val obj = manifest.optJSONObject(GameDisplaySettings.KEY_DISPLAY_OVERRIDE) ?: return null
        val scalingMode = GameDisplaySettings.sanitizeScalingMode(
            obj.optInt(GameDisplaySettings.KEY_SCALING_MODE, GameDisplaySettings.SCALE_ASPECT)
        )
        val cropAnchor = GameDisplaySettings.sanitizeCropAnchor(
            obj.optInt(GameDisplaySettings.KEY_CROP_ANCHOR, GameDisplaySettings.CROP_CENTER)
        )
        val shaderKey = obj.optString(GameDisplaySettings.KEY_SHADER_PRESET, "")
        return GameDisplayOverride(
            scalingMode = scalingMode,
            cropAnchor = cropAnchor,
            shaderPresetKey = shaderKey
        )
    }

    private fun applyDisplayOverrideToManifest(manifest: JSONObject, override: GameDisplayOverride?) {
        if (override == null) {
            manifest.remove(GameDisplaySettings.KEY_DISPLAY_OVERRIDE)
            return
        }
        val obj = JSONObject().apply {
            put(GameDisplaySettings.KEY_SCALING_MODE, GameDisplaySettings.sanitizeScalingMode(override.scalingMode))
            put(GameDisplaySettings.KEY_CROP_ANCHOR, GameDisplaySettings.sanitizeCropAnchor(override.cropAnchor))
            put(GameDisplaySettings.KEY_SHADER_PRESET, override.shaderPresetKey)
        }
        manifest.put(GameDisplaySettings.KEY_DISPLAY_OVERRIDE, obj)
    }

    private fun writeManifestAtomic(destDir: File, manifest: JSONObject) {
        val bytes = manifest.toString(2).toByteArray(Charsets.UTF_8)
        val ok = RecoverableFileReplacer.write(FileDirectoryOps(destDir), "manifest.json", bytes)
        if (!ok) {
            throw IOException("Failed to write manifest.json in '${destDir.name}'")
        }
    }

    private fun buildCartEntry(dir: File, manifest: JSONObject, resolveRom: Boolean = true): CartEntry {
        val cartId = manifest.optString("cart_id", dir.name)
        val title = manifest.optString("title", cartId)
        val romTitle = manifest.optString(CartCustomization.KEY_ROM_TITLE, title).ifBlank { title }
        val sha = manifest.optString("rom_sha256", "")
        val embedded = manifest.optBoolean("embedded_rom", true)
        val romPath = if (resolveRom && !embedded) findMatchingRomInSaf(dir, sha) else ""
        val artworkFile = manifest.optString(CartCustomization.KEY_ARTWORK_FILE, "")
        val artworkPath = if (artworkFile.isNotEmpty()) {
            val candidate = File(dir, File(artworkFile).name)
            if (candidate.isFile) candidate.absolutePath else ""
        } else {
            ""
        }
        val artworkFitMode = ArtworkFitMode.fromKey(
            manifest.optString(CartCustomization.KEY_ARTWORK_FIT, "")
        )
        val artworkVersion = manifest.optLong(CartCustomization.KEY_ARTWORK_UPDATED_AT, 0L)
        return CartEntry(
            cartId = cartId,
            title = title,
            soPath = File(dir, "cart.so").absolutePath,
            romPath = romPath,
            romSha256 = sha,
            embeddedRom = embedded,
            hasBattery = manifest.optBoolean("has_battery", false),
            cgbFlag = manifest.optInt("cgb_flag", 0),
            romTitle = romTitle,
            artworkPath = artworkPath,
            artworkFitMode = artworkFitMode,
            artworkVersion = artworkVersion,
            hasRtc = manifest.optBoolean("has_rtc", false),
            displayOverride = readDisplayOverride(manifest),
            originalRomName = manifest.optString("rom_filename", ""),
            catalogFlag = manifest.optInt("cgb_flag", -1).takeIf { it in 0..255 }
        )
    }

    private fun findMatchingRomInSaf(cartDir: File, expectedShaHex: String): String {
        val cachedRom = File(cartDir, "rom.gb")
        if (cachedRom.isFile && (expectedShaHex.isEmpty() || sha256Hex(cachedRom.readBytes()) == expectedShaHex)) {
            return cachedRom.absolutePath
        }
        val romsDir = getOrCreateSubdir("roms") ?: return ""
        for (doc in romsDir.listFiles()) {
            val name = doc.name?.lowercase() ?: continue
            if (!name.endsWith(".gb") && !name.endsWith(".gbc")) continue
            val bytes = context.contentResolver.openInputStream(doc.uri)?.use { it.readBytes() } ?: continue
            if (expectedShaHex.isEmpty() || sha256Hex(bytes) == expectedShaHex) {
                cachedRom.writeBytes(bytes)
                return cachedRom.absolutePath
            }
        }
        return ""
    }

    // Quick Save runs on a worker and shares Slot 0 with the manual dialog.
    @Synchronized
    fun writeStateSlot(
        cartId: String,
        slot: Int,
        stateBytes: ByteArray,
        thumbPngBytes: ByteArray?
    ): Boolean {
        val safeId = sanitizeId(cartId)
        val statesRoot = getOrCreateSubdir("states")
        if (statesRoot != null) {
            val cartDir = statesRoot.findFile(safeId)?.takeIf { it.isDirectory }
                ?: statesRoot.createDirectory(safeId)
                ?: return false
            return StateSlotStorage.write(safOps(cartDir), slot, stateBytes, thumbPngBytes)
        }
        val dir = File(File(context.filesDir, "fallback_states"), safeId).apply { mkdirs() }
        return StateSlotStorage.write(FileDirectoryOps(dir), slot, stateBytes, thumbPngBytes)
    }

    @Synchronized
    fun readStateSlot(cartId: String, slot: Int): ByteArray? {
        val safeId = sanitizeId(cartId)
        val statesRoot = getOrCreateSubdir("states")
        if (statesRoot != null) {
            val cartDir = statesRoot.findFile(safeId)?.takeIf { it.isDirectory } ?: return null
            return StateSlotStorage.read(safOps(cartDir), slot)
        }
        val dir = File(File(context.filesDir, "fallback_states"), safeId)
        return StateSlotStorage.read(FileDirectoryOps(dir), slot)
    }

    @Synchronized
    fun hasStateSlot(cartId: String, slot: Int): Boolean {
        val safeId = sanitizeId(cartId)
        val statesRoot = getOrCreateSubdir("states")
        if (statesRoot != null) {
            val cartDir = statesRoot.findFile(safeId)?.takeIf { it.isDirectory } ?: return false
            return StateSlotStorage.has(safOps(cartDir), slot)
        }
        val dir = File(File(context.filesDir, "fallback_states"), safeId)
        return StateSlotStorage.has(FileDirectoryOps(dir), slot)
    }

    internal fun loadMapSource(sha256: String, readRom: (String) -> ByteArray?): MapSource =
        synchronized(mapProfileLock) {
            MapSource.open(sha256, readRom, readProfile = { name ->
                val dir = getRootDocument()?.findFile(MAP_PROFILES)
                val file = dir?.findFile(name) ?: dir?.findFile(RecoverableFileReplacer.bakName(name))
                file?.let { context.contentResolver.openInputStream(it.uri) }
            }, saveCache = { name, bytes -> writeMapProfile(name, bytes) })
        }

    private fun writeMapProfile(name: String, bytes: ByteArray) {
        val dir = getOrCreateSubdir(MAP_PROFILES)
        check(dir != null && dir.name == MAP_PROFILES) {
            "Select a writable Data folder in Library settings and try again."
        }
        val ops = SafDirectoryOps(context, dir, MapProfile::readBytes)
        check(RecoverableFileReplacer.write(ops, name, bytes)) {
            "Could not save the map profile. Check the Data folder."
        }
    }

    internal fun importMapProfile(sha256: String, uri: Uri): Result<String> = runCatching {
        val bytes = context.contentResolver.openInputStream(uri)?.use { MapProfile.readBytes(it) }
            ?: throw IOException("Could not open the selected profile.")
        val profile = MapProfile.validate(sha256, bytes)
        synchronized(mapProfileLock) {
            writeMapProfile("${profile.romSha256}.json", bytes)
        }
        profile.game
    }

    fun readCheatsForCart(cartId: String): String {
        val safeId = sanitizeId(cartId)
        val target = resolveCheatTarget()
        val ops = when (target) {
            is SaveTarget.Unavailable -> return ""
            is SaveTarget.UnconfiguredInternal -> internalCheatOps()
            is SaveTarget.Saf -> target.ops
        }

        val sb = StringBuilder()
        val primaryBytes = RecoverableFileReplacer.read(ops, "$safeId.cht")
            ?: if (cartId != safeId) RecoverableFileReplacer.read(ops, "$cartId.cht") else null
        if (primaryBytes != null) {
            sb.append(String(primaryBytes, Charsets.UTF_8)).append('\n')
        }

        if (target is SaveTarget.Saf) {
            val cheatsRoot = getOrCreateSubdir("cheats")
            val subDir = cheatsRoot?.findFile(safeId)?.takeIf { it.isDirectory }
                ?: cheatsRoot?.findFile(cartId)?.takeIf { it.isDirectory }
            if (subDir != null) {
                for (doc in subDir.listFiles()) {
                    if (doc.isFile && doc.name?.lowercase()?.endsWith(".cht") == true) {
                        runCatching {
                            context.contentResolver.openInputStream(doc.uri)?.bufferedReader()?.use {
                                sb.append(it.readText()).append('\n')
                            }
                        }
                    }
                }
            }
        }
        return sb.toString()
    }

    /** List `.cht` files stored directly inside the SAF `cheats/` directory. */
    fun listSafCheatFiles(): List<SafRomEntry> {
        val cheatsDir = getOrCreateSubdir("cheats") ?: return emptyList()
        return cheatsDir.listFiles()
            .filter { doc ->
                val n = doc.name?.lowercase() ?: ""
                doc.isFile && n.endsWith(".cht")
            }
            .mapNotNull { doc -> doc.name?.let { SafRomEntry(it, doc.uri) } }
            .sortedBy { it.name.lowercase() }
    }

    /** Read up to `MAX_CHEAT_FILE_BYTES + 1` bytes from [uri] and validate as a GB/GBC `.cht` file. */
    fun previewCheatFile(uri: Uri, displayName: String): Result<ValidatedCheatFile> {
        val bytes = readBoundedBytes(uri, CheatFileValidator.MAX_CHEAT_FILE_BYTES + 1, displayName)
            .getOrElse { return Result.failure(it) }
        return CheatFileValidator.parseAndValidate(bytes, displayName)
    }

    /** Atomically persist validated `.cht` text for [cartId] to SAF `cheats/` or internal fallback. */
    fun writeValidatedCheatsForCart(
        cartId: String, cheats: ValidatedCheatFile, source: CatalogEntry? = null
    ): Result<Unit> = synchronized(cheatLock) {
        writeCheatFile(cartId, cheats, source)
    }

    private fun writeCheatFile(cartId: String, cheats: ValidatedCheatFile, source: CatalogEntry?): Result<Unit> {
        val target = resolveCheatTarget()
        val ops = when (target) {
            is SaveTarget.Unavailable -> return Result.failure(IOException(target.reason))
            is SaveTarget.UnconfiguredInternal -> internalCheatOps()
            is SaveTarget.Saf -> target.ops
        }
        val safeId = sanitizeId(cartId)
        if (source != null && (cheats.enabledCount != 0 || hasCheatFile(cartId, ops))) {
            return Result.failure(IOException("Remove existing cheats before assigning a catalog file."))
        }
        val ok = RecoverableFileReplacer.write(
            ops,
            "$safeId.cht",
            cheats.normalizedText.toByteArray(Charsets.UTF_8)
        )
        return if (ok) {
            prefs.edit().remove("cheat_removed|$safeId")
                .putString("cheat_source|$safeId", source?.let { "${it.source} • ${it.label}" } ?: "Manual import")
                .apply()
            Result.success(Unit)
        } else {
            Result.failure(IOException("Failed to write cheat file '$safeId.cht'."))
        }
    }

    /** Remove persisted `.cht` files for [cartId] from SAF `cheats/` or internal fallback. */
    fun removeCheatsForCart(cartId: String): Result<Boolean> = synchronized(cheatLock) {
        removeCheatFiles(cartId)
    }

    private fun removeCheatFiles(cartId: String): Result<Boolean> {
        val target = resolveCheatTarget()
        val ops = when (target) {
            is SaveTarget.Unavailable -> return Result.failure(IOException(target.reason))
            is SaveTarget.UnconfiguredInternal -> internalCheatOps()
            is SaveTarget.Saf -> target.ops
        }
        val safeId = sanitizeId(cartId)
        var removedAny = false

        val primaryName = "$safeId.cht"
        if (RecoverableFileReplacer.exists(ops, primaryName)) {
            RecoverableFileReplacer.delete(ops, primaryName)
            if (RecoverableFileReplacer.exists(ops, primaryName)) {
                return Result.failure(IOException("Failed to remove '$primaryName'."))
            }
            removedAny = true
        }
        if (cartId != safeId) {
            val rawName = "$cartId.cht"
            if (RecoverableFileReplacer.exists(ops, rawName)) {
                RecoverableFileReplacer.delete(ops, rawName)
                if (RecoverableFileReplacer.exists(ops, rawName)) {
                    return Result.failure(IOException("Failed to remove '$rawName'."))
                }
                removedAny = true
            }
        }

        if (target is SaveTarget.Saf) {
            val cheatsRoot = getOrCreateSubdir("cheats")
            val subDirs = listOfNotNull(
                cheatsRoot?.findFile(safeId)?.takeIf { it.isDirectory },
                if (cartId != safeId) cheatsRoot?.findFile(cartId)?.takeIf { it.isDirectory } else null
            )
            for (subDir in subDirs) {
                for (doc in subDir.listFiles()) {
                    if (doc.isFile && doc.name?.lowercase()?.endsWith(".cht") == true) {
                        if (runCatching { doc.delete() }.getOrDefault(false)) {
                            removedAny = true
                        }
                    }
                }
            }
        }
        prefs.edit().remove("cheat_source|$safeId").putBoolean("cheat_removed|$safeId", true).apply()
        return Result.success(removedAny)
    }

    fun inspectCartCheats(cartId: String): ValidatedCheatFile? =
        CheatFileValidator.summarizeText(readCheatsForCart(cartId))

    /** Determine expected battery SRAM size and RTC capability for [entry]. */
    fun inspectCartSaveSpec(entry: CartEntry): CartSaveSpec {
        val header = readCartRomHeader(entry)
        if (header != null) {
            val mbcType = header[0x0147].toInt() and 0xFF
            return CartSaveSpec(
                hasBattery = RomHeaderInspector.isBatteryMbc(mbcType),
                hasRtc = RomHeaderInspector.isRtcMbc(mbcType),
                expectedSramBytes = SaveTransferCodec.expectedSramBytesFromRomHeader(header)
            )
        }
        val existingSize = (readCartSaveForExport(entry) as? SaveReadResult.Loaded)?.bytes?.size
        return CartSaveSpec(
            hasBattery = entry.hasBattery,
            hasRtc = entry.hasRtc,
            expectedSramBytes = existingSize
        )
    }

    /** Read `<cartId>.sav` (falling back read-only to legacy `<romTitle>.sav` if missing). */
    fun readCartSaveForExport(entry: CartEntry): SaveReadResult {
        val primary = bridge.readSaveResult("${entry.cartId}.sav")
        if (primary is SaveReadResult.Missing &&
            entry.romTitle.isNotBlank() &&
            entry.romTitle != entry.cartId
        ) {
            val legacy = bridge.readSaveResult("${entry.romTitle}.sav")
            if (legacy !is SaveReadResult.Missing) {
                return legacy
            }
        }
        return primary
    }

    /** Export raw battery SRAM bytes for [entry] to [destUri]. Returns byte count written. */
    fun exportCartSaveToUri(entry: CartEntry, destUri: Uri): Result<Int> {
        val data = when (val read = readCartSaveForExport(entry)) {
            is SaveReadResult.Loaded -> read.bytes
            is SaveReadResult.Missing ->
                return Result.failure(IllegalStateException("No battery save exists yet for this cartridge."))
            is SaveReadResult.Failed ->
                return Result.failure(IOException(read.reason))
        }
        return runCatching {
            val wroteWithPfd = try {
                context.contentResolver.openFileDescriptor(destUri, "wt")?.use { pfd ->
                    FileOutputStream(pfd.fileDescriptor).use { fos ->
                        fos.write(data)
                        fos.flush()
                        pfd.fileDescriptor.sync()
                    }
                    true
                } ?: false
            } catch (_: UnsupportedOperationException) {
                false
            }
            if (!wroteWithPfd) {
                val stream = context.contentResolver.openOutputStream(destUri, "wt")
                    ?: throw IOException("Could not open destination file for writing.")
                stream.use { out ->
                    out.write(data)
                    out.flush()
                }
            }
            data.size
        }
    }

    /** Read and validate a candidate `.srm`/`.sav` import file without mutating existing saves. */
    fun prepareCartSaveImport(
        entry: CartEntry,
        srcUri: Uri,
        displayName: String
    ): Result<PreparedSaveImport> {
        val bytes = readBoundedBytes(srcUri, SaveTransferCodec.MAX_IMPORT_BYTES + 1, displayName)
            .getOrElse { return Result.failure(it) }
        return SaveTransferCodec.validateImport(bytes, inspectCartSaveSpec(entry), displayName)
    }

    /** Commit a validated battery save import atomically to `<cartId>.sav`. */
    fun commitCartSaveImport(entry: CartEntry, prepared: PreparedSaveImport): Result<Unit> {
        val target = resolveSaveTarget()
        val ops = when (target) {
            is SaveTarget.Unavailable -> return Result.failure(IOException(target.reason))
            is SaveTarget.UnconfiguredInternal -> internalSaveOps()
            is SaveTarget.Saf -> target.ops
        }
        val fileName = "${entry.cartId}.sav"
        val ok = synchronized(SafStorageBridge.batteryLock) {
            RecoverableFileReplacer.write(ops, fileName, prepared.sramBytes)
        }
        return if (ok) {
            resumeStore.invalidate(entry.cartId)
            enqueueSaveCopy(entry.cartId)
            Result.success(Unit)
        } else {
            Result.failure(IOException("Failed to write save file '$fileName'."))
        }
    }

    private fun readCartRomHeader(entry: CartEntry): ByteArray? {
        val libraryRom = File(File(context.filesDir, "library"), sanitizeId(entry.cartId))
            .resolve("rom.gb")
        val candidates = buildList {
            add(libraryRom)
            if (entry.romPath.isNotBlank()) add(File(entry.romPath))
        }
        for (file in candidates) {
            if (!file.isFile) continue
            val header = runCatching {
                file.inputStream().use { inp ->
                    val buf = ByteArray(RomHeaderInspector.MIN_HEADER_SIZE)
                    var total = 0
                    while (total < buf.size) {
                        val n = inp.read(buf, total, buf.size - total)
                        if (n <= 0) break
                        total += n
                    }
                    if (total == buf.size) buf else null
                }
            }.getOrNull()
            if (header != null) return header
        }
        return null
    }

    private fun readBoundedBytes(uri: Uri, maxBytes: Int, displayName: String): Result<ByteArray> =
        runCatching {
            val inp = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Could not open '$displayName'.")
            inp.use { stream ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (total < maxBytes) {
                    val toRead = minOf(buf.size, maxBytes - total)
                    val n = stream.read(buf, 0, toRead)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                }
                out.toByteArray()
            }
        }

    private fun safOps(dir: DocumentFile): RecoverableFileOps = SafDirectoryOps(context, dir)

    private class SafDirectoryOps(
        private val context: Context,
        private val dir: DocumentFile,
        private val readStream: (InputStream) -> ByteArray = { it.readBytes() }
    ) : MigrationDirectoryOps {
        // DocumentFile.findFile can report a failed listing as a missing file.
        // Catalog assignment needs positive evidence that no manual cheats exist.
        fun containsCheats(ids: Set<String>): Boolean {
            val columns = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            fun children(parent: Uri, visit: (String, String) -> Boolean): Boolean {
                val uri = DocumentsContract.buildChildDocumentsUriUsingTree(
                    parent, DocumentsContract.getDocumentId(parent)
                )
                checkNotNull(context.contentResolver.query(uri, columns, null, null, null)).use { cursor ->
                    check(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING))
                    check(cursor.extras.getString(DocumentsContract.EXTRA_ERROR) == null)
                    while (cursor.moveToNext()) {
                        if (visit(cursor.getString(0), cursor.getString(1))) return true
                    }
                }
                return false
            }
            return children(dir.uri) { name, documentId ->
                ids.any { id ->
                    name.equals("$id.cht", true) || name.equals("$id.cht.bak", true) ||
                        (name.equals(id, true) && children(
                            DocumentsContract.buildDocumentUriUsingTree(dir.uri, documentId)
                        ) { nested, _ -> nested.endsWith(".cht", true) })
                }
            }
        }

        private val childrenUri: Uri = DocumentsContract.buildChildDocumentsUriUsingTree(
            dir.uri, DocumentsContract.getDocumentId(dir.uri)
        )

        private fun findChildEntry(name: String): Pair<Uri, Long?>? {
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )
            return try {
                context.contentResolver.query(childrenUri, cols, null, null, null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        if (cursor.getString(0) == name) {
                            val docUri = DocumentsContract.buildDocumentUriUsingTree(dir.uri, cursor.getString(1))
                            val ts = if (!cursor.isNull(2)) cursor.getLong(2).takeIf { it > 0L } else null
                            return docUri to ts
                        }
                    }
                    null
                }
            } catch (_: Exception) {
                dir.findFile(name)?.let { it.uri to it.lastModified().takeIf { ts -> ts > 0L } }
            }
        }

        private fun findChildUri(name: String): Uri? = findChildEntry(name)?.first

        override fun listFiles(): List<String> =
            dir.listFiles().filter { it.isFile }.mapNotNull { it.name }.sorted()

        override fun listSubdirs(): List<String> =
            dir.listFiles().filter { it.isDirectory }.mapNotNull { it.name }.sorted()

        override fun subdir(name: String, create: Boolean): MigrationDirectoryOps? {
            val existing = dir.findFile(name)?.takeIf { it.isDirectory }
            val target = existing ?: if (create) dir.createDirectory(name) else null
            return target?.let { SafDirectoryOps(context, it) }
        }

        override fun lastModifiedMs(name: String): Long? = findChildEntry(name)?.second

        override fun deleteIfEmpty(): Boolean = false

        override fun exists(name: String): Boolean = findChildUri(name) != null

        override fun read(name: String): ByteArray? {
            val uri = findChildUri(name) ?: return null
            return context.contentResolver.openInputStream(uri)?.use(readStream)
        }

        override fun write(name: String, data: ByteArray): Boolean {
            return try {
                val uri = findChildUri(name)
                    ?: dir.createFile("application/octet-stream", name)?.uri
                    ?: return false
                context.contentResolver.openFileDescriptor(uri, "wt")?.use { pfd ->
                    FileOutputStream(pfd.fileDescriptor).use { fos ->
                        fos.write(data)
                        fos.flush()
                        pfd.fileDescriptor.sync()
                    }
                } ?: return false
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed writing SAF file '$name'", e)
                false
            }
        }

        override fun rename(fromName: String, toName: String): Boolean {
            val uri = findChildUri(fromName) ?: return false
            return try {
                DocumentsContract.renameDocument(context.contentResolver, uri, toName) != null
            } catch (_: Exception) {
                false
            }
        }

        override fun delete(name: String): Boolean {
            val uri = findChildUri(name) ?: return true
            return try {
                DocumentsContract.deleteDocument(context.contentResolver, uri)
            } catch (_: Exception) {
                false
            }
        }
    }

    private class FileDirectoryOps(
        private val dir: File,
        private val limit: Int = Int.MAX_VALUE
    ) : MigrationDirectoryOps {
        override fun listFiles(): List<String> =
            dir.listFiles()?.filter { it.isFile }?.map { it.name }?.sorted().orEmpty()

        override fun listSubdirs(): List<String> =
            dir.listFiles()?.filter { it.isDirectory }?.map { it.name }?.sorted().orEmpty()

        override fun subdir(name: String, create: Boolean): MigrationDirectoryOps? {
            val child = File(dir, name)
            return when {
                child.isDirectory -> FileDirectoryOps(child, limit)
                create && child.mkdirs() -> FileDirectoryOps(child, limit)
                else -> null
            }
        }

        override fun lastModifiedMs(name: String): Long? =
            File(dir, name).takeIf { it.isFile }?.lastModified()?.takeIf { it > 0L }

        override fun deleteIfEmpty(): Boolean {
            if (!dir.isDirectory) return true
            return if (dir.list().isNullOrEmpty()) dir.delete() else false
        }

        override fun exists(name: String): Boolean = File(dir, name).isFile

        override fun read(name: String): ByteArray? {
            val file = File(dir, name)
            if (!file.isFile || file.length() > limit) return null
            return runCatching { file.readBytes() }.getOrNull()
        }

        override fun write(name: String, data: ByteArray): Boolean {
            return try {
                dir.mkdirs()
                FileOutputStream(File(dir, name)).use { fos ->
                    fos.write(data)
                    fos.flush()
                    fos.fd.sync()
                }
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed writing internal file '$name'", e)
                false
            }
        }

        override fun rename(fromName: String, toName: String): Boolean {
            val src = File(dir, fromName)
            if (!src.isFile) return false
            val dst = File(dir, toName)
            return src.renameTo(dst)
        }

        override fun delete(name: String): Boolean {
            val file = File(dir, name)
            return !file.exists() || file.delete()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun sanitizeId(raw: String): String =
        raw.lowercase().replace(Regex("[^a-z0-9_-]+"), "_").trim('_').ifEmpty { "cart" }.take(60)
}
