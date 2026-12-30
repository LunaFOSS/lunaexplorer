package com.lunaexplorer.app.ui

import androidx.compose.ui.window.SecureFlagPolicy
import com.lunaexplorer.app.model.*
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.StorageRoot
import org.junit.Assert.*
import org.junit.Test

class VaultScreenshotsTest {
    @Test fun overlayReferencesProtectBothScreenshotsAndLockDismissal() {
        val selected = Entry(second, "private", false)
        for (overlay in listOf(
            Overlay.Terminal(first, listOf(selected)),
            Overlay.Terminal(second),
            Overlay.VersionHistory(second, "private"),
            Overlay.FileTags(listOf(selected)),
            Overlay.Drop(emptyList(), second, "private"),
            Overlay.CompareFolders(first, "one", second, "two"),
        )) {
            val state = BrowserState(overlay = overlay)
            val policy = VaultScreenshots(allowed = first.provider)
            assertTrue(policy.secureBrowser(state))
            assertTrue(policy.protectRecents(state))
            assertTrue(overlay.referencesFile { it.provider == second.provider })
            assertFalse(overlay.referencesFile { it.provider == "unrelated" })
        }
    }

    private val first = NodeRef("vault-first", "a")
    private val second = NodeRef("vault-second", "b")
    private fun location(ref: NodeRef) = Location(listOf(Crumb(ref, "private folder")))

    @Test fun `a mounted vault in a parked tab leaves the ordinary browser and its overview visible`() {
        val local = NodeRef("local", "home")
        val plain = BrowserTab(history = listOf(location(local)))
        val vault = BrowserTab(history = listOf(location(first)))
        val state = BrowserState(screen = Screen.BROWSER, tabs = listOf(plain, vault), activeTabId = plain.id,
            roots = listOf(StorageRoot(first, "Work vault")), view = View.Folder(local, listingRef = local))
        val policy = VaultScreenshots()
        assertFalse(policy.secureBrowser(state))
        assertFalse(policy.protectRecents(state))
        assertEquals("Work vault", policy.concealedTitle(vault.location, state.roots))
        val inside = state.copy(activeTabId = vault.id, view = View.Folder(first, listingRef = first))
        assertTrue(policy.secureBrowser(inside))
        assertTrue(VaultScreenshots(allowed = first.provider).protectRecents(inside))
        assertTrue(policy.secureBrowser(state.copy(view = View.Folder(local, listingRef = first))))
        assertFalse(policy.protectRecents(state))
    }

    @Test fun `a temporary grant can show its own vault while protecting mixed windows and other locations`() {
        val tab = BrowserTab(history = listOf(location(first)))
        val state = BrowserState(screen = Screen.BROWSER, tabs = listOf(tab), activeTabId = tab.id)
        val screenshots = VaultScreenshots(allowed = state.screenshotVault)
        assertFalse(screenshots.secureBrowser(state))
        assertNull(screenshots.concealedTitle(location(first), emptyList()))
        assertEquals("Vault", screenshots.concealedTitle(location(second), emptyList()))
        assertEquals(SecureFlagPolicy.SecureOn, screenshots.dialog(second.provider))
        assertTrue(screenshots.secureBrowser(state.copy(view = View.Folder(first, listingRef = second))))
        val clipboard = Clipboard(listOf(Entry(second, "clip", false)), move = true)
        assertTrue(screenshots.secureBrowser(state.copy(clipboard = clipboard)))
        assertNull(state.showing(Screen.HOME).screenshotVault)
        assertTrue(VaultScreenshots().secureBrowser(state))
        assertFalse(VaultScreenshots(block = false).secureBrowser(state.copy(clipboard = clipboard)))
    }

    @Test fun `an interrupted vault report can be captured after its vault locks`() {
        val report = QueueItem("transfer", "Vault operation", "INTERRUPTED", artifacts = listOf(first))
        val state = BrowserState(overlay = Overlay.Queue, operations = listOf(report))
        assertTrue(VaultScreenshots(unlockedVaults = setOf(first.provider)).secureBrowser(state))
        assertFalse(VaultScreenshots().secureBrowser(state))
        val closed = VaultScreenshots(unlockedVaults = setOf(second.provider))
        assertFalse(closed.secureBrowser(state))
        assertFalse(closed.protectRecents(state))
    }

    @Test fun `a vault destination protects rename conflicts even with local or absent sources`() {
        for (source in listOf(null, NodeRef("local", "private"))) {
            val job = QueueItem("transfer", "Vault operation", "CONFLICT",
                conflicts = listOf(ConflictRow(source, name = "private.pdf")), conflictVaults = setOf(first.provider))
            val state = BrowserState(overlay = Overlay.Queue, operations = listOf(job))
            assertTrue(VaultScreenshots().secureBrowser(state))
            assertTrue(VaultScreenshots(allowed = second.provider).protectRecents(state))
            assertFalse(VaultScreenshots(allowed = first.provider).secureBrowser(state))
        }
    }

    @Test fun `a vault conflict that still displays a filename stays protected`() {
        val report = QueueItem("transfer", "Vault operation", "CONFLICT", conflicts = listOf(ConflictRow(first, name = "private.pdf")))
        val state = BrowserState(overlay = Overlay.Queue, operations = listOf(report))
        assertTrue(VaultScreenshots().secureBrowser(state))
        assertTrue(VaultScreenshots().protectRecents(state))
    }
}
