package com.recompboy

import com.recompboy.storage.FolderSetupGate
import com.recompboy.storage.FolderSetupPolicy
import com.recompboy.storage.InternalDataInventory
import org.junit.Assert.*
import org.junit.Test

class FolderSetupPolicyTest {

    @Test
    fun freshInstallWithoutDataFolderRequiresFirstRunWizard() {
        val gate = FolderSetupPolicy.evaluate(
            dataUriConfigured = false,
            dataAccessible = false,
            dataUnavailableReason = null,
            internalInventory = InternalDataInventory()
        )
        assertEquals(FolderSetupGate.RequireFirstRunWizard(InternalDataInventory()), gate)
    }

    @Test
    fun upgradeWithoutDataFolderCarriesInternalInventoryIntoWizard() {
        val inv = InternalDataInventory(saveFiles = 2, stateFiles = 4, cheatFiles = 1)
        val gate = FolderSetupPolicy.evaluate(
            dataUriConfigured = false,
            dataAccessible = false,
            dataUnavailableReason = null,
            internalInventory = inv
        )
        assertEquals(FolderSetupGate.RequireFirstRunWizard(inv), gate)
    }

    @Test
    fun configuredAndAccessibleDataFolderWithNoFallbackIsReady() {
        val gate = FolderSetupPolicy.evaluate(
            dataUriConfigured = true,
            dataAccessible = true,
            dataUnavailableReason = null,
            internalInventory = InternalDataInventory()
        )
        assertEquals(FolderSetupGate.Ready, gate)
    }

    @Test
    fun configuredDataFolderWithLeftoverInternalFilesOffersMigrationOncePerSession() {
        val inv = InternalDataInventory(saveFiles = 1, stateFiles = 0, cheatFiles = 2)
        val first = FolderSetupPolicy.evaluate(
            dataUriConfigured = true,
            dataAccessible = true,
            dataUnavailableReason = null,
            internalInventory = inv,
            migrationPromptDismissedThisSession = false
        )
        assertEquals(FolderSetupGate.OfferPendingMigration(inv), first)

        val dismissed = FolderSetupPolicy.evaluate(
            dataUriConfigured = true,
            dataAccessible = true,
            dataUnavailableReason = null,
            internalInventory = inv,
            migrationPromptDismissedThisSession = true
        )
        assertEquals(FolderSetupGate.Ready, dismissed)

        val afterMigration = FolderSetupPolicy.evaluate(
            dataUriConfigured = true,
            dataAccessible = true,
            dataUnavailableReason = null,
            internalInventory = InternalDataInventory(),
            migrationPromptDismissedThisSession = false
        )
        assertEquals(FolderSetupGate.Ready, afterMigration)
    }

    @Test
    fun configuredDataFolderWithRevokedAccessRequiresReconnectGate() {
        val inv = InternalDataInventory(saveFiles = 1)
        val gate = FolderSetupPolicy.evaluate(
            dataUriConfigured = true,
            dataAccessible = false,
            dataUnavailableReason = "Save folder access was revoked.",
            internalInventory = inv
        )
        assertEquals(
            FolderSetupGate.RequireReconnectData("Save folder access was revoked.", inv),
            gate
        )

        val fallbackMsg = FolderSetupPolicy.evaluate(
            dataUriConfigured = true,
            dataAccessible = false,
            dataUnavailableReason = "  ",
            internalInventory = InternalDataInventory()
        )
        assertTrue(fallbackMsg is FolderSetupGate.RequireReconnectData)
        assertTrue((fallbackMsg as FolderSetupGate.RequireReconnectData).reason.isNotBlank())
    }
}
