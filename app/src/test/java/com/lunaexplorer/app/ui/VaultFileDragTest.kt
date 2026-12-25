package com.lunaexplorer.app.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.net.Uri
import android.view.View
import com.lunaexplorer.app.storage.ExternalStreamLeases
import com.lunaexplorer.app.storage.LocalRoot
import com.lunaexplorer.app.storage.LocalStorageProvider
import com.lunaexplorer.app.storage.VaultShares
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.ProviderRegistry
import java.io.FileNotFoundException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VaultFileDragTest {
    @get:Rule val temporary = TemporaryFolder()
    private val vault by lazy { LocalStorageProvider(listOf(LocalRoot("vault", "Vault", temporary.root)), id = "vault-test") }
    private var now = 0L
    private val shares by lazy { VaultShares(RuntimeEnvironment.getApplication(), ProviderRegistry(listOf(vault)), now = { now }) }

    private suspend fun file(name: String): Entry {
        val file = temporary.newFile(name).apply { writeText("secret") }
        return vault.stat(requireNotNull(vault.referenceTo(file.path)))
    }

    @Test fun `a single gesture hands off a mixed selection in order with opaque read-only vault grants`(): Unit = runBlocking {
        val first = file("private one.txt")
        val second = file("private two.txt")
        val ordinary = first.copy(ref = NodeRef("local", "visible"), name = "other.txt")
        val publicUri = Uri.parse("content://public.files/other.txt")
        val drag = VaultFileDrag(shares, listOf(first, ordinary, second))
        drag.prepare(ClipData.newRawUri("Files", publicUri))
        lateinit var clip: ClipData
        try {
            assertTrue(drag.start({ error("Already delivered") }) { data, flags ->
                clip = data
                assertTrue(flags and View.DRAG_FLAG_GLOBAL != 0)
                assertTrue(flags and View.DRAG_FLAG_GLOBAL_URI_READ != 0)
                assertEquals(0, flags and (View.DRAG_FLAG_GLOBAL_URI_WRITE or View.DRAG_FLAG_GLOBAL_PERSISTABLE_URI_PERMISSION
                    or View.DRAG_FLAG_GLOBAL_PREFIX_URI_PERMISSION))
                true
            })
            assertFalse(drag.start({}) { _, _ -> error("The same grant cannot start another drag") })
            assertEquals(3, clip.itemCount)
            assertEquals("Luna files", clip.description.label.toString())
            assertTrue(requireNotNull(clip.description.extras).getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
            assertEquals(publicUri, clip.getItemAt(1).uri)
            val one = requireNotNull(clip.getItemAt(0).uri)
            val two = requireNotNull(clip.getItemAt(2).uri)
            assertNull(clip.getItemAt(0).text)
            assertEquals(1, one.pathSegments.size)
            assertFalse(one.toString().contains("private"))
            assertFalse(one.toString().contains(vault.id))
            drag.ended(true)
            drag.cancel()
            assertEquals(first.ref, shares.entry(one).ref)
            assertEquals(second.ref, shares.entry(two).ref)
            shares.revokeMount(vault.id)
            assertThrows(FileNotFoundException::class.java) { shares.entry(one) }
            assertThrows(FileNotFoundException::class.java) { shares.entry(two) }
        } finally {
            drag.cancel()
            shares.revokeMount(vault.id)
        }
    }

    @Test fun `failed starts rejected drops and dismissal revoke the grants immediately`() = runBlocking {
        val entry = file("item.txt")
        for (outcome in listOf("fail", "reject", "dismiss")) {
            val drag = VaultFileDrag(shares, listOf(entry))
            drag.prepare(null)
            lateinit var grant: Uri
            var cancelled = false
            val started = drag.start({ cancelled = true }) { data, _ ->
                grant = requireNotNull(data.getItemAt(0).uri)
                outcome != "fail"
            }
            assertEquals(outcome != "fail", started)
            if (outcome == "reject") drag.ended(false)
            if (outcome == "dismiss") drag.cancel()
            assertEquals(outcome == "dismiss", cancelled)
            assertThrows(FileNotFoundException::class.java) { shares.entry(grant) }
        }
    }

    @Test fun `expired or locked grants cannot start a drag`() = runBlocking {
        val entry = file("secret.txt")
        for (locked in listOf(true, false)) {
            val drag = VaultFileDrag(shares, listOf(entry))
            drag.prepare(null)
            if (locked) shares.revokeMount(vault.id) else now += ExternalStreamLeases.HANDOFF_TIMEOUT_MS
            assertFalse(drag.start({}) { _, _ -> error("Invalid grant reached Android") })
        }
    }

    @Test fun `a changed file fails the whole selection before a drag is available`() {
        val entries = runBlocking { listOf(file("one"), file("two")) }
        temporary.root.resolve("two").writeText("replaced data")
        val drag = VaultFileDrag(shares, entries)
        assertThrows(FileNotFoundException::class.java) { runBlocking { drag.prepare(null) } }
        assertFalse(drag.start({}) { _, _ -> error("Partial selection reached Android") })
    }
}
