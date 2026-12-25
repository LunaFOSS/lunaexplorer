package com.lunaexplorer.app.ui

import android.app.Activity
import android.net.Uri
import android.provider.DocumentsContract
import android.view.WindowManager.LayoutParams
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.storage.LocalRoot
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.RootKind
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class ExternalFileDragTest {
    @get:Rule val temporary = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication() as LunaApplication
    private val graph get() = app.graph
    private lateinit var shared: File
    private lateinit var privateFiles: File

    @Before fun roots() {
        shared = temporary.newFolder("shared")
        privateFiles = temporary.newFolder("private")
        graph.additionalRoots = listOf(LocalRoot("external", "External", shared, RootKind.INTERNAL),
            LocalRoot("private", "Private", privateFiles, RootKind.APP))
    }

    private suspend fun entry(name: String, parent: File = shared): Entry {
        val file = File(parent, name).apply { writeText(name) }
        val ref = requireNotNull(graph.local.referenceTo(file.absolutePath))
        return graph.providers.provider(ref).stat(ref)
    }

    @Test fun `single and multi-file drags offer typed content URIs in selection order without hover names`() = runBlocking {
        val first = entry("private name #1.txt")
        val second = entry("last image.png")
        for (files in listOf(listOf(first), listOf(second, first))) {
            val clip = requireNotNull(externalDragClip(app, graph, files))
            assertEquals(files.size, clip.itemCount)
            files.forEachIndexed { index, file ->
                assertFalse(clip.description.label.toString().contains(file.name))
                assertTrue(clip.description.hasMimeType(file.mimeType))
                val item = clip.getItemAt(index)
                assertNull(item.text)
                val uri = requireNotNull(item.uri)
                assertEquals("content", uri.scheme)
                assertEquals("${app.packageName}.files", uri.authority)
                val bytes = requireNotNull(app.contentResolver.openInputStream(uri)).use { it.readBytes() }
                assertEquals(file.name, bytes.decodeToString())
            }
        }
    }

    @Test fun `an ineligible item keeps the whole selection inside Luna`() = runBlocking {
        val visible = entry("ordinary.txt")
        val privateItem = entry("credentials", privateFiles)
        val backing = entry("vault.luna")
        graph.providers.reserveVaultBacking(File(shared, backing.name))
        try {
            val blocked = listOf(privateItem, backing, visible.copy(directory = true), visible.copy(link = true),
                visible.copy(capabilities = emptySet()), visible.copy(ref = NodeRef("vault-secret", "private")),
                visible.copy(ref = NodeRef(graph.insideArchives.id, "archived")),
                visible.copy(ref = NodeRef(graph.incoming.id, "incoming")))
            for (restricted in blocked) assertNull(externalDragClip(app, graph, listOf(visible, restricted)))
            assertNull(externalDragClip(app, graph, listOf(visible.copy(ref = NodeRef("vault-expired", "opaque")))))
        } finally {
            graph.providers.releaseVaultBacking(File(shared, backing.name))
        }
    }

    @Test fun `a document drag passes on the exact document but never a Luna grant`() = runBlocking {
        val file = entry("note.txt")
        fun doc(authority: String): Uri =
            DocumentsContract.buildDocumentUriUsingTree(DocumentsContract.buildTreeDocumentUri(authority, "root"), "note")
        fun selected(uri: Uri) = listOf(file.copy(ref = NodeRef(graph.saf.id, uri.toString())))
        val document = doc("example.documents")
        val clip = requireNotNull(externalDragClip(app, graph, selected(document)))
        assertEquals(document, clip.getItemAt(0).uri)
        assertNull(externalDragClip(app, graph, selected(doc("${app.packageName}.documents"))))
        assertNull(externalDragClip(app, graph, selected(doc("0@${app.packageName}.stream"))))
    }

    @Test fun `the source must belong to a visible unprotected window`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val window = controller.get().window
            assertTrue(window.decorView.permitsFileDrag())
            window.addFlags(LayoutParams.FLAG_SECURE)
            assertFalse(window.decorView.permitsFileDrag())
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
