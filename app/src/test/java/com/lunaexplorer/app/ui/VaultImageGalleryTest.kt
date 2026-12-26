package com.lunaexplorer.app.ui

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.ViewerKind
import com.lunaexplorer.app.storage.MountedFileVault
import com.lunaexplorer.app.storage.cryptomator.CryptomatorStorageProvider
import com.lunaexplorer.app.storage.cryptomator.LocalCryptomatorStore
import com.lunaexplorer.app.storage.cryptomator.RemoteVaultConnection
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificate
import com.lunaexplorer.app.storage.cryptomator.WebDavTlsIdentity
import com.lunaexplorer.app.storage.cryptomator.serveWebDavVault
import com.lunaexplorer.core.BudgetedReads
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.ReadBudget
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(LocalVaultTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VaultImageGalleryTest : RobolectricBrowserUiTest() {
    private fun seedVault(directory: File, stills: Boolean) = runBlocking {
        val provider = CryptomatorStorageProvider.open(LocalCryptomatorStore(directory),
            "fixture password".encodeToByteArray(), true, "Pictures", directory)
        try {
            val root = provider.roots().single().ref
            repeat(5) { index ->
                val name = if (stills || index == 2) "picture$index.png" else "picture$index.gif"
                val entry = provider.create(root, name, directory = false)
                provider.openWrite(entry.ref).use { output ->
                    if (stills || index == 2) {
                        val random = Random(123)
                        val width = if (stills) 64 else 2048
                        val bitmap = Bitmap.createBitmap(width, width * 3 / 4, Bitmap.Config.ARGB_8888)
                        try {
                            val row = IntArray(bitmap.width)
                            repeat(bitmap.height) { y ->
                                for (x in row.indices) row[x] = random.nextInt() or 0xff000000.toInt()
                                bitmap.setPixels(row, 0, row.size, 0, y, row.size, 1)
                            }
                            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                        } finally { bitmap.recycle() }
                    } else output.write(GifFramesFixture.twoFrames)
                }
            }
        } finally { provider.lockAll() }
    }

    private fun browsePictures(onRead: (NodeRef, ByteArray) -> Unit,
        preload: ((NodeRef, ByteArray) -> Unit)? = null, test: (List<Entry>) -> Unit) {
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true))
        awaitListing()
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread { model.setPreferences(model.state.value.preferences.copy(thumbnails = false)) }
        val directory = fixture.directory.resolve("Pictures").apply { mkdir() }
        seedVault(directory, stills = preload != null)
        val identity = WebDavTlsIdentity()
        serveWebDavVault(identity, directory = directory).use { server ->
            val certificate = WebDavCertificate(server.origin, identity.certificate, "Test certificate")
            val connection = RemoteVaultConnection.WebDav(server.url, "reader", "server-secret", certificate)
            val root = runBlocking {
                fixture.graph.fileVaults.openRemote(connection, fixture.directory, "fixture password".encodeToByteArray(),
                    create = false).root
            }
            val graph = fixture.graph
            val vault = graph.providers.provider(root.ref) as MountedFileVault
            val budgeted = vault as BudgetedReads
            graph.providers.register(object : MountedFileVault by vault, BudgetedReads by budgeted {
                override suspend fun openRead(ref: NodeRef) = observe(ref, vault.openRead(ref), onRead)
                override suspend fun openRead(ref: NodeRef, budget: ReadBudget) =
                    observe(ref, budgeted.openRead(ref, budget), preload ?: onRead)

                private fun observe(ref: NodeRef, input: InputStream, record: (NodeRef, ByteArray) -> Unit): InputStream {
                    return object : FilterInputStream(input) {
                        private var first = true
                        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                            val count = super.read(bytes, offset, length)
                            if (first && count > 0) {
                                record(ref, bytes)
                                first = false
                            }
                            return count
                        }
                    }
                }
            })
            try {
                compose.runOnUiThread { model.navigateRoot(root) }
                awaitCondition("Vault pictures listed", 15_000) {
                    model.state.value.listingRef == root.ref && model.state.value.entries.size == 5
                }
                val pictures = model.state.value.entries
                // Scrypt and fixture generation leave garbage that can suppress optional preloading.
                if (preload != null) System.gc()
                compose.runOnUiThread { model.showOverlay(Overlay.Viewer(pictures.first(), ViewerKind.IMAGE)) }
                test(pictures)
            } finally {
                graph.providers.register(vault)
                graph.fileVaults.lock(vault.id)
            }
        }
    }

    @Test fun onlyOneNeighborIsPreloadedAndSwipingBackChangesDirection() {
        val opened = CopyOnWriteArrayList<NodeRef>()
        val ahead = CopyOnWriteArrayList<Pair<NodeRef, ByteArray>>()
        browsePictures({ ref, _ -> opened.add(ref) }, { ref, bytes -> ahead.add(ref to bytes) }) { pictures ->
            fun loaded(index: Int, next: List<Int>) {
                awaitCondition("Viewing $index with neighbor ${next.last()}", 15_000) {
                    compose.onAllNodesWithContentDescription(pictures[index].name).fetchSemanticsNodes().isNotEmpty() &&
                        ahead.size >= next.size && ahead.last().second.all { it == 0.toByte() }
                }
                assertEquals(next.map { pictures[it].ref }, ahead.map { it.first })
            }
            loaded(0, listOf(1))
            val window = compose.onNode(isDialog())
            window.performTouchInput {
                down(Offset(width * .9f, center.y))
                moveBy(Offset(-width * .2f, 0f))
                moveBy(Offset(-width * .5f, 0f))
            }
            val neighbor = compose.onNodeWithContentDescription(pictures[1].name)
            awaitCondition("Neighbor visible during drag", 5_000) { neighbor.isDisplayed() }
            compose.mainClock.autoAdvance = false
            try {
                window.performTouchInput { up() }
                // Waiting for idle would miss a single loading frame when the pager settles.
                repeat(60) {
                    compose.mainClock.advanceTimeByFrame()
                    neighbor.assertIsDisplayed()
                }
            } finally { compose.mainClock.autoAdvance = true }
            loaded(1, listOf(1, 2))
            compose.onNodeWithContentDescription(pictures[1].name).performTouchInput { swipeLeft() }
            loaded(2, listOf(1, 2, 3))
            assertEquals(listOf(pictures[0].ref), opened.toList())
            compose.onNodeWithContentDescription(pictures[2].name).performTouchInput { swipeRight() }
            loaded(1, listOf(1, 2, 3, 0))
            assertEquals(listOf(pictures[0].ref, pictures[1].ref), opened.toList())
        }
    }

    @Test fun aPreloadedNeighborCannotCrossAMountReplacement() {
        val opened = CopyOnWriteArrayList<NodeRef>()
        val ahead = CopyOnWriteArrayList<ByteArray>()
        browsePictures({ ref, _ -> opened.add(ref) }, { _, bytes -> ahead.add(bytes) }) { pictures ->
            awaitCondition("Neighbor decoded", 15_000) { ahead.isNotEmpty() && ahead.first().all { it == 0.toByte() } }
            // Both mounts use the same provider ID, even if Compose misses the brief locked state.
            val registry = fixture.graph.providers
            val previous = registry.provider(pictures.first().ref) as MountedFileVault
            val budgeted = previous as BudgetedReads
            registry.register(object : MountedFileVault by previous, BudgetedReads by budgeted {})
            compose.onNodeWithContentDescription(pictures[0].name).performTouchInput { swipeLeft() }
            awaitCondition("New mount supplied its own picture", 15_000) { pictures[1].ref in opened }
        }
    }

    @Suppress("DEPRECATION")
    @Test fun memoryPressureDiscardsTheNeighborAndKeepsTheActiveImageUsable() {
        val opened = CopyOnWriteArrayList<NodeRef>()
        val ahead = CopyOnWriteArrayList<ByteArray>()
        browsePictures({ ref, _ -> opened.add(ref) }, { _, bytes -> ahead.add(bytes) }) { pictures ->
            awaitCondition("Neighbor decoded", 15_000) { ahead.isNotEmpty() && ahead.first().all { it == 0.toByte() } }
            compose.runOnUiThread { compose.activity.application.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) }
            compose.onNodeWithContentDescription(pictures[0].name).performTouchInput { swipeLeft() }
            awaitCondition("Second picture shown", 15_000) {
                compose.onAllNodesWithContentDescription(pictures[1].name).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(pictures.take(2).map { it.ref }, opened.toList())
            assertEquals(1, ahead.size)
        }
    }

    @Test fun reversingDirectionDoesNotWaitForAStalledPreloadAndDiscardsItsBytes() {
        val opened = CopyOnWriteArrayList<NodeRef>()
        val ahead = CopyOnWriteArrayList<ByteArray>()
        val resume = CountDownLatch(1)
        browsePictures({ ref, _ -> opened.add(ref) }, { _, bytes ->
            ahead.add(bytes)
            if (ahead.size == 3) check(resume.await(30, TimeUnit.SECONDS))
        }) { pictures ->
            try {
                repeat(2) { index ->
                    awaitCondition("Loading neighbor of $index", 15_000) { ahead.size == index + 1 }
                    compose.onNodeWithContentDescription(pictures[index].name).performTouchInput { swipeLeft() }
                }
                awaitCondition("Fourth picture loading", 15_000) { ahead.size == 3 }
                for (index in 2 downTo 1) {
                    compose.onNodeWithContentDescription(pictures[index].name).performTouchInput { swipeRight() }
                    awaitCondition("Picture ${index - 1} available", 10_000) {
                        compose.onAllNodesWithContentDescription(pictures[index - 1].name).fetchSemanticsNodes().isNotEmpty()
                    }
                }
                assertEquals(listOf(pictures[0].ref, pictures[1].ref, pictures[0].ref), opened.toList())
            } finally { resume.countDown() }
            awaitCondition("Cancelled bytes cleared", 5_000) { ahead[2].all { it == 0.toByte() } }
        }
    }

    @Test fun swipingVaultImagesSkipsOversizedPreloadsAndKeepsFramesAvailable() {
        val reads = CopyOnWriteArrayList<Pair<NodeRef, ByteArray>>()
        browsePictures({ ref, bytes -> reads.add(ref to bytes) }) { pictures ->
            assertTrue(pictures.single { it.name.endsWith(".png") }.size!! > 8L * 1024 * 1024)
            for ((index, picture) in pictures.withIndex()) {
                val still = picture.name.endsWith(".png")
                awaitCondition("Showing ${picture.name}", 15_000) {
                    compose.onAllNodesWithContentDescription(picture.name).fetchSemanticsNodes().isNotEmpty() &&
                        compose.onAllNodesWithContentDescription(if (still) "Edit photo" else "Frames").fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(pictures.take(index + 1).map { it.ref }, reads.map { it.first })
                assertEquals(picture.size, reads.last().second.size.toLong())
                awaitCondition("Unused decrypted images cleared", 5_000) {
                    reads.take(if (still) index + 1 else index).all { (_, bytes) -> bytes.all { it == 0.toByte() } }
                }
                for (other in pictures) if (other != picture) {
                    compose.onNodeWithContentDescription(other.name).assertDoesNotExist()
                }
                if (index < pictures.lastIndex) {
                    compose.onNodeWithContentDescription(picture.name).performTouchInput { swipeLeft() }
                }
            }
            val viewer = ShadowDialog.getLatestDialog() as OnBackPressedDispatcherOwner
            compose.onNodeWithContentDescription("Frames").performClick()
            awaitText("2 frames")
            compose.runOnUiThread { viewer.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithContentDescription(pictures.last().name).assertIsDisplayed()
            assertEquals(pictures.size, reads.size)
        }
    }

    @Test fun swipingPastAStalledReadLoadsOnlyTheFinalPictureAfterCleanup() {
        val reads = CopyOnWriteArrayList<Pair<NodeRef, ByteArray>>()
        val resume = CountDownLatch(1)
        browsePictures({ ref, bytes ->
            reads.add(ref to bytes)
            if (reads.size == 1) check(resume.await(20, TimeUnit.SECONDS))
        }) { pictures ->
            try {
                awaitCondition("First image loading", 10_000) { reads.isNotEmpty() }
                repeat(2) { index ->
                    compose.onNode(isDialog()).performTouchInput { swipeLeft() }
                    awaitText("${index + 2} of 5")
                }
                assertEquals(1, reads.size)
            } finally { resume.countDown() }
            awaitCondition("Third picture shown", 15_000) {
                compose.onAllNodesWithContentDescription(pictures[2].name).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(listOf(pictures.first().ref, pictures[2].ref), reads.map { it.first })
            assertTrue(reads.first().second.all { it == 0.toByte() })
        }
    }
}
