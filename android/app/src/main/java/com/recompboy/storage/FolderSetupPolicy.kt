package com.recompboy.storage

sealed class FolderSetupGate {
    data object Ready : FolderSetupGate()
    data class RequireFirstRunWizard(val internalInventory: InternalDataInventory) : FolderSetupGate()
    data class RequireReconnectData(
        val reason: String,
        val internalInventory: InternalDataInventory
    ) : FolderSetupGate()
    data class OfferPendingMigration(val internalInventory: InternalDataInventory) : FolderSetupGate()
}

/**
 * Pure-Kotlin startup gating policy for the mandatory Data folder setup wizard,
 * revoked-grant reconnect gate, and leftover internal fallback migration prompt.
 */
object FolderSetupPolicy {
    private const val DEFAULT_RECONNECT_REASON =
        "Your configured Data folder is no longer accessible. Reconnect or choose a Data folder to continue."

    fun evaluate(
        dataUriConfigured: Boolean,
        dataAccessible: Boolean,
        dataUnavailableReason: String?,
        internalInventory: InternalDataInventory,
        migrationPromptDismissedThisSession: Boolean = false
    ): FolderSetupGate {
        if (!dataUriConfigured) {
            return FolderSetupGate.RequireFirstRunWizard(internalInventory)
        }
        if (!dataAccessible) {
            return FolderSetupGate.RequireReconnectData(
                reason = dataUnavailableReason?.takeIf { it.isNotBlank() } ?: DEFAULT_RECONNECT_REASON,
                internalInventory = internalInventory
            )
        }
        if (!internalInventory.isEmpty && !migrationPromptDismissedThisSession) {
            return FolderSetupGate.OfferPendingMigration(internalInventory)
        }
        return FolderSetupGate.Ready
    }
}
