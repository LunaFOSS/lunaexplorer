package com.lunaexplorer.app.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.net.Uri
import android.os.Looper
import android.os.PersistableBundle
import android.view.DragAndDropPermissions
import android.view.DragEvent
import android.view.View as AndroidView
import android.view.ViewGroup
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.*
import com.lunaexplorer.app.storage.FakeShareProvider
import com.lunaexplorer.core.Capability
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowActivity

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class BrowserDragUiTest : RobolectricBrowserUiTest() {
    @Implements(Activity::class)
    class DropActivity : ShadowActivity() {
        var granted = true
        val grants = mutableListOf<DropGrant>()

        @Implementation fun requestDragAndDropPermissions(event: DragEvent): DragAndDropPermissions? {
            check(event.action == DragEvent.ACTION_DROP)
            if (!granted) return null
            return Shadow.newInstanceOf(DragAndDropPermissions::class.java).also {
                grants.add(Shadow.extract<DropGrant>(it))
            }
        }
    }

    @Implements(DragAndDropPermissions::class)
    class DropGrant {
        var releases = 0
        @Implementation fun release() { releases++ }
    }

    private fun externalDrop(clip: ClipData, point: Offset): Boolean {
        assertTrue(sendDrag(DragEvent.ACTION_DRAG_STARTED, Offset.Zero, null, clip))
        sendDrag(DragEvent.ACTION_DRAG_LOCATION, point, null, clip)
        val accepted = sendDrag(DragEvent.ACTION_DROP, point, null, clip)
        sendDrag(DragEvent.ACTION_DRAG_ENDED, Offset.Zero, null, clip)
        return accepted
    }

    @Test
    @Config(shadows = [DropActivity::class, DropGrant::class])
    fun externalFilesDropIntoThePointedFolderAndReleasePermissionAfterReview() {
        awaitListing()
        val activity = Shadow.extract<DropActivity>(compose.activity)
        val destination = File(fixture.directory, "alpha")
        FakeShareProvider.reset()
        Robolectric.buildContentProvider(FakeShareProvider::class.java).create(FakeShareProvider.AUTHORITY)
        val files = listOf("one.txt", "two.txt")
        val uris = files.map { Uri.parse("content://${FakeShareProvider.AUTHORITY}/$it") }
        compose.runOnUiThread {
            for ((uri, name) in uris.zip(files)) {
                shadowOf(compose.activity.contentResolver).registerInputStreamSupplier(uri) {
                    ByteArrayInputStream("data:$name".toByteArray())
                }
            }
        }
        val clip = ClipData.newRawUri("files", uris.first()).apply { addItem(ClipData.Item(uris.last())) }
        assertTrue(externalDrop(clip, centreOf("alpha")))
        awaitText("Save 2 files")
        assertEquals(0, activity.grants.single().releases)
        assertFalse(File(destination, files.first()).exists())
        compose.onNode(hasText("Save") and hasAnyAncestor(isDialog())).performClick()
        awaitCondition("The full batch is copied to the pointed folder", 30_000) {
            files.all { File(destination, it).isFile } && fixture.graph.database.queue.value.any { it.status == "SUCCEEDED" }
        }
        for (name in files) assertEquals("data:$name", File(destination, name).readText())
        assertEquals(1, activity.grants.single().releases)
    }

    @Test
    @Config(shadows = [DropActivity::class, DropGrant::class])
    fun droppingOverAFileTargetsItsFolderAndCancelReleasesTheGrant() {
        awaitListing()
        val activity = Shadow.extract<DropActivity>(compose.activity)
        FakeShareProvider.reset()
        Robolectric.buildContentProvider(FakeShareProvider::class.java).create(FakeShareProvider.AUTHORITY)
        val uri = Uri.parse("content://${FakeShareProvider.AUTHORITY}/from-elsewhere.txt")
        compose.runOnUiThread {
            shadowOf(compose.activity.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(byteArrayOf(1)) }
        }
        val clip = ClipData.newRawUri("file", uri)
        assertTrue(externalDrop(clip, centreOf("beta.txt")))
        awaitText("Save as")
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        compose.waitForIdle()
        assertEquals(1, activity.grants.single().releases)
        assertTrue(fixture.graph.database.queue.value.isEmpty())
    }

    @Test
    @Config(shadows = [DropActivity::class, DropGrant::class])
    fun droppingOnAnInactiveTabUsesThatExactFolder() {
        awaitListing()
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val original = model.state.value.activeTabId
        val folder = File(fixture.directory, "alpha")
        compose.runOnUiThread { model.newTab(); model.goTo(folder.absolutePath) }
        awaitCondition("Second tab loaded the target folder", 10_000) {
            model.state.value.activeTabId != original && model.state.value.directoryPath == folder.absolutePath &&
                model.state.value.dropHere != null
        }
        val target = requireNotNull(model.state.value.dropHere).ref
        compose.runOnUiThread { model.selectTab(original) }
        awaitText("beta.txt")
        FakeShareProvider.reset()
        Robolectric.buildContentProvider(FakeShareProvider::class.java).create(FakeShareProvider.AUTHORITY)
        val uri = Uri.parse("content://${FakeShareProvider.AUTHORITY}/on-tab.txt")
        assertTrue(externalDrop(ClipData.newRawUri("file", uri), centreOfTab("alpha")))
        awaitText("Save as")
        assertEquals(target, model.state.value.incomingDropDestination?.first?.ref)
        assertEquals(original, model.state.value.activeTabId)
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
    }

    @Test
    @Config(shadows = [DropActivity::class, DropGrant::class])
    fun dropsWithoutPermissionAndMixedNonFileBatchesAreRejected() {
        awaitListing()
        val activity = Shadow.extract<DropActivity>(compose.activity)
        val clip = ClipData.newRawUri("file", Uri.parse("content://${FakeShareProvider.AUTHORITY}/one.txt"))
        val point = centreOf("alpha")
        activity.granted = false
        assertFalse(externalDrop(clip, point))
        activity.granted = true
        clip.description.extras = PersistableBundle().apply { putInt("jumboSelection-size", 3000) }
        assertFalse(externalDrop(clip, point))
        clip.description.extras = PersistableBundle()
        clip.addItem(ClipData.Item(Uri.parse("file:///not-shared")))
        assertFalse(externalDrop(clip, point))
        assertTrue(activity.grants.isEmpty())
        assertTrue(fixture.graph.database.queue.value.isEmpty())
    }

    // Compose registers drag interests at drag start, before the rows of the opened tab exist.
    @Test
    @Config(qualifiers = "w393dp-h852dp-xhdpi")
    fun aDragHeldOverATabOpensItAndCanThenBeDroppedIntoAFolderInsideIt() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val here = requireNotNull(viewModel.state.value.directoryPath)
        assertTrue(File(here, "there/inner").mkdirs())

        compose.runOnUiThread { viewModel.newTab(); viewModel.goTo("$here/there") }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            viewModel.state.value.tabs.size == 2 && viewModel.state.value.entries.any { it.name == "inner" }
        }
        val inner = viewModel.state.value.entries.first { it.name == "inner" }
        val first = viewModel.state.value.tabs.first().id
        compose.runOnUiThread { viewModel.selectTab(first) }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            viewModel.state.value.activeTabId == first &&
                viewModel.state.value.entries.any { it.name == "beta.txt" }
        }
        val carried = viewModel.state.value.entries.first { it.name == "beta.txt" }
        val payload = LunaDrag(listOf(carried))

        assertTrue("Nothing accepted the drag at all",
            sendDrag(DragEvent.ACTION_DRAG_STARTED, Offset.Zero, payload))
        sendDrag(DragEvent.ACTION_DRAG_LOCATION, centreOfTab("there"), payload)
        letTheDwellElapse()
        assertNotEquals("The tab the drag was held over must open",
            first, viewModel.state.value.activeTabId)
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("inner").fetchSemanticsNodes().isNotEmpty()
        }

        val over = centreOf("inner")
        sendDrag(DragEvent.ACTION_DRAG_LOCATION, over, payload)
        sendDrag(DragEvent.ACTION_DROP, over, payload)

        awaitCondition("Writable destination checked", 10_000) { viewModel.state.value.overlay is Overlay.Drop }
        val overlay = viewModel.state.value.overlay
        assertTrue("A drop into the folder the tab revealed must land: $overlay", overlay is Overlay.Drop)
        overlay as Overlay.Drop
        assertEquals("inner", overlay.title)
        assertEquals(inner.ref, overlay.destination)
        assertEquals(listOf(carried.ref), overlay.entries.map { it.ref })
    }

    @Test
    @Config(qualifiers = "w393dp-h852dp-xhdpi")
    fun aDragPassingOverATabDoesNotOpenIt() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val here = requireNotNull(viewModel.state.value.directoryPath)
        assertTrue(File(here, "there/inner").mkdirs())
        compose.runOnUiThread { viewModel.newTab(); viewModel.goTo("$here/there") }
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.tabs.size == 2 }
        val first = viewModel.state.value.tabs.first().id
        compose.runOnUiThread { viewModel.selectTab(first) }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            viewModel.state.value.activeTabId == first &&
                viewModel.state.value.entries.any { it.name == "beta.txt" }
        }
        val payload = LunaDrag(listOf(viewModel.state.value.entries.first { it.name == "beta.txt" }))

        sendDrag(DragEvent.ACTION_DRAG_STARTED, Offset.Zero, payload)
        sendDrag(DragEvent.ACTION_DRAG_LOCATION, centreOfTab("there"), payload)
        sendDrag(DragEvent.ACTION_DRAG_LOCATION, centreOf("beta.txt"), payload)
        letTheDwellElapse()

        assertEquals("Passing over a tab must not open it", first, viewModel.state.value.activeTabId)
    }

    @Test
    fun aReadOnlySourceOffersCopyWithoutChangingTheRememberedMove() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val file = viewModel.state.value.entries.first { it.name == "gamma.txt" }
        compose.runOnUiThread { viewModel.rememberForSession(dropAction = DropAction.MOVE) }
        val payload = LunaDrag(listOf(file.copy(capabilities = setOf(Capability.READ))))
        assertTrue(sendDrag(DragEvent.ACTION_DRAG_STARTED, Offset.Zero, payload))
        val over = centreOf("alpha")
        sendDrag(DragEvent.ACTION_DRAG_LOCATION, over, payload)
        assertTrue(sendDrag(DragEvent.ACTION_DROP, over, payload))
        awaitCondition("Writable destination checked", 10_000) { viewModel.state.value.overlay is Overlay.Drop }
        compose.onNode(hasText("Copy") and hasAnyAncestor(isDialog())).assertIsEnabled()
        compose.onNode(hasText("Move") and hasAnyAncestor(isDialog())).assertDoesNotExist()
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        assertEquals(DropAction.MOVE, viewModel.state.value.dropAction)
    }

    // Section headers occupy list positions, so a visible list index is not an entry index.
    @Test
    @Config(qualifiers = "w393dp-h852dp-xhdpi")
    fun aDropLandsInTheRowUnderThePointerWhenHeadersShareTheList() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread {
            viewModel.setPreferences(viewModel.state.value.preferences.copy(sections = true))
        }
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.sections.isNotEmpty() }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("A").fetchSemanticsNodes().isNotEmpty()
        }
        val alpha = viewModel.state.value.entries.first { it.name == "alpha" }
        val carried = viewModel.state.value.entries.first { it.name == "gamma.txt" }
        val payload = LunaDrag(listOf(carried))

        assertTrue("Nothing accepted the drag at all",
            sendDrag(DragEvent.ACTION_DRAG_STARTED, Offset.Zero, payload))
        val over = centreOf("alpha")
        sendDrag(DragEvent.ACTION_DRAG_LOCATION, over, payload)
        sendDrag(DragEvent.ACTION_DROP, over, payload)

        awaitCondition("Writable destination checked", 10_000) { viewModel.state.value.overlay is Overlay.Drop }
        val overlay = viewModel.state.value.overlay
        assertTrue("The row under the pointer must be the destination: $overlay", overlay is Overlay.Drop)
        overlay as Overlay.Drop
        assertEquals("alpha", overlay.title)
        assertEquals(alpha.ref, overlay.destination)
    }

    @Test
    @Config(qualifiers = "w393dp-h852dp-xhdpi")
    fun aDropOnASectionHeaderLandsInTheFolderOnScreen() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread {
            viewModel.setPreferences(viewModel.state.value.preferences.copy(sections = true))
        }
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.sections.isNotEmpty() }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("A").fetchSemanticsNodes().isNotEmpty()
        }
        val destination = requireNotNull(viewModel.state.value.location).ref
        val carried = viewModel.state.value.entries.first { it.name == "gamma.txt" }
        val payload = LunaDrag(listOf(carried))

        sendDrag(DragEvent.ACTION_DRAG_STARTED, Offset.Zero, payload)
        val onHeader = compose.onNodeWithText("A").fetchSemanticsNode().boundsInRoot.center
        sendDrag(DragEvent.ACTION_DRAG_LOCATION, onHeader, payload)
        sendDrag(DragEvent.ACTION_DROP, onHeader, payload)

        val overlay = viewModel.state.value.overlay
        assertTrue("A header behaves like the space around the rows: $overlay", overlay is Overlay.Drop)
        overlay as Overlay.Drop
        assertEquals(destination, overlay.destination)
    }

    @Test
    @Config(qualifiers = "w393dp-h852dp-xhdpi")
    fun aDropOnTheSpaceAroundTheRowsLandsInTheFolderOnScreen() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val here = requireNotNull(viewModel.state.value.directoryPath)
        assertTrue(File(here, "there").mkdirs())
        File(here, "there/only.txt").writeText("x")

        compose.runOnUiThread { viewModel.newTab(); viewModel.goTo("$here/there") }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            viewModel.state.value.tabs.size == 2 && viewModel.state.value.entries.any { it.name == "only.txt" }
        }
        val destination = requireNotNull(viewModel.state.value.location).ref
        val first = viewModel.state.value.tabs.first().id
        compose.runOnUiThread { viewModel.selectTab(first) }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            viewModel.state.value.activeTabId == first &&
                viewModel.state.value.entries.any { it.name == "beta.txt" }
        }
        val carried = viewModel.state.value.entries.first { it.name == "beta.txt" }
        val payload = LunaDrag(listOf(carried))

        sendDrag(DragEvent.ACTION_DRAG_STARTED, Offset.Zero, payload)
        sendDrag(DragEvent.ACTION_DRAG_LOCATION, centreOfTab("there"), payload)
        letTheDwellElapse()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            compose.onAllNodesWithText("only.txt").fetchSemanticsNodes().isNotEmpty()
        }

        val below = compose.onNodeWithText("only.txt").fetchSemanticsNode().boundsInRoot
            .let { Offset(it.center.x, it.bottom + 300f) }
        sendDrag(DragEvent.ACTION_DRAG_LOCATION, below, payload)
        sendDrag(DragEvent.ACTION_DROP, below, payload)

        val overlay = viewModel.state.value.overlay
        assertTrue("Empty space must mean the folder it is the space of: $overlay", overlay is Overlay.Drop)
        overlay as Overlay.Drop
        assertEquals("there", overlay.title)
        assertEquals(destination, overlay.destination)
    }

    @Test
    @Config(qualifiers = "w393dp-h852dp-xhdpi")
    fun aTabShowingAToolScreenNeitherOpensUnderADragNorTakesOne() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        val here = requireNotNull(viewModel.state.value.directoryPath)
        assertTrue(File(here, "there").mkdirs())
        compose.runOnUiThread { viewModel.newTab(); viewModel.goTo("$here/there") }
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.tabs.size == 2 }
        compose.runOnUiThread { viewModel.showScreen(Screen.STORAGE) }
        compose.waitUntil(10_000) { compose.waitForIdle(); viewModel.state.value.screen == Screen.STORAGE }

        val first = viewModel.state.value.tabs.first().id
        compose.runOnUiThread { viewModel.selectTab(first) }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            viewModel.state.value.screen == Screen.BROWSER &&
                viewModel.state.value.entries.any { it.name == "beta.txt" }
        }
        val payload = LunaDrag(listOf(viewModel.state.value.entries.first { it.name == "beta.txt" }))

        sendDrag(DragEvent.ACTION_DRAG_STARTED, Offset.Zero, payload)
        val tool = centreOfTab(Screen.STORAGE.title)
        sendDrag(DragEvent.ACTION_DRAG_LOCATION, tool, payload)
        letTheDwellElapse()
        assertEquals("A tab with nowhere in it to let go must not open under a drag",
            first, viewModel.state.value.activeTabId)

        sendDrag(DragEvent.ACTION_DROP, tool, payload)
        assertNull("Nor take the drop into a folder nobody can see", viewModel.state.value.overlay)
    }

    // Robolectric cannot start a WindowManager drag, so the liftDrag hook records the request.
    @Test
    fun aSearchResultIsADragHandleAndLiftsOnlyOnceTheFingerHasTravelled() {
        awaitListing()
        val viewModel = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread { viewModel.search("beta", "ALL", null, null, null) }
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            viewModel.state.value.view is View.Search && viewModel.state.value.entries.any { it.name == "beta.txt" }
        }

        val lifted = mutableListOf<List<String>>()
        liftDrag = { _, _, _, payload -> lifted += payload.entries.map { it.name } }
        try {
            compose.onNodeWithText("beta.txt").performTouchInput {
                down(center); advanceEventTime(1_000); moveBy(Offset(2f, 0f)); advanceEventTime(16); up()
            }
            compose.waitForIdle()
            assertEquals("A press that barely moved picks the row out without carrying it",
                emptyList<List<String>>(), lifted)
            assertEquals("Which it must still have done", 1, viewModel.state.value.selected.size)

            compose.onNodeWithText("beta.txt").performTouchInput {
                down(center); advanceEventTime(1_000); moveBy(Offset(60f, 0f)); advanceEventTime(16); up()
            }
            compose.waitForIdle()
            assertEquals("Travelling far enough carries the result itself",
                listOf(listOf("beta.txt")), lifted)
        } finally {
            liftDrag = platformDrag
        }
    }

    /** The hover delay runs on the main looper, which the Compose clock does not advance. */
    private fun letTheDwellElapse() {
        compose.mainClock.advanceTimeBy(1_500)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_500))
        compose.waitForIdle()
    }

    private fun centreOf(text: String): Offset =
        compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.center

    /** The topmost visible match is the tab; the path bar and file rows sit below it. */
    private fun centreOfTab(text: String): Offset = compose.onAllNodes(hasText(text))
        .fetchSemanticsNodes()
        // Exclude off-screen drawer nodes and nodes without layout coordinates.
        .filter { it.boundsInRoot.left >= 0f && it.boundsInRoot.width > 0f }
        .minBy { it.boundsInRoot.top }.boundsInRoot.center

    /**
     * Builds a DragEvent by reflection and hands it to Compose's registered listener.
     * Robolectric provides neither a DragEvent factory nor WindowManager drag support.
     */
    private fun sendDrag(action: Int, at: Offset, payload: Any?,
        clip: ClipData = ClipData.newPlainText("Luna", "drag")): Boolean {
        fun find(view: AndroidView): AndroidView? = when {
            view.javaClass.simpleName == "AndroidComposeView" -> view
            view is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) }
            else -> null
        }
        val composeView = requireNotNull(find(compose.activity.window.decorView)) { "No Compose view" }
        val info = requireNotNull(AndroidView::class.java.getDeclaredField("mListenerInfo")
            .apply { isAccessible = true }.get(composeView)) { "Nothing is listening for drags" }
        val listener = info.javaClass.getDeclaredField("mOnDragListener")
            .apply { isAccessible = true }.get(info) as AndroidView.OnDragListener
        // Arguments follow the parameter types: DragEvent.obtain gained a flags argument between
        // the Android versions this suite runs against.
        val obtain = DragEvent::class.java.declaredMethods
            .filter { it.name == "obtain" }.maxBy { it.parameterCount }.apply { isAccessible = true }
        var floats = 0
        val arguments = obtain.parameterTypes.mapIndexed { index, type ->
            when {
                index == 0 -> action
                type == Float::class.javaPrimitiveType -> if (floats++ < 2) (if (floats == 1) at.x else at.y) else 0f
                type == Int::class.javaPrimitiveType -> 0
                type == Boolean::class.javaPrimitiveType -> false
                type == Any::class.java -> payload
                type == ClipDescription::class.java -> clip.description
                type == ClipData::class.java -> if (action == DragEvent.ACTION_DROP) clip else null
                else -> null
            }
        }
        val event = obtain.invoke(null, *arguments.toTypedArray()) as DragEvent
        val accepted = compose.runOnUiThread { listener.onDrag(composeView, event) }
        compose.waitForIdle()
        return accepted
    }
}
