package com.lunaexplorer.app.storage

import android.content.pm.PackageManager
import android.graphics.Bitmap
import com.lunaexplorer.core.ApkPreviewReader
import com.lunaexplorer.core.ApkReport
import com.lunaexplorer.core.ApkSection
import com.lunaexplorer.core.BudgetedReads
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.FileTypes
import com.lunaexplorer.core.ReadBudget
import com.lunaexplorer.core.isVaultEntry
import java.nio.channels.SeekableByteChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal object ApkPreview {
    private fun bundle(entry: Entry) = entry.name.substringAfterLast('.', "").lowercase() in FileTypes.bundles

    suspend fun details(entry: Entry, reads: BudgetedReads, packages: PackageManager): ApkReport? = withContext(Dispatchers.IO) {
        if (entry.ref.isVaultEntry) return@withContext null
        val budget = ReadBudget(8L shl 20, coroutineContext::ensureActive)
        val info = reads.openChannel(entry.ref, budget)?.bufferedForNetworkReads(budget)?.use {
            ApkPreviewReader.inspect(it, bundle(entry), budget::checkCancelled)
        } ?: return@withContext null
        ensureActive()
        val comparison = PackageMetadata.installedFacts(packages, info.packageName, info.versionCode)
        ApkReport(info.sections + ApkSection("On this device", comparison), emptyList())
    }

    fun icon(entry: Entry, channel: SeekableByteChannel, sizePx: Int, checkCancelled: () -> Unit): Bitmap? {
        if (entry.ref.isVaultEntry) return null
        return try {
            ApkPreviewReader.icon(channel, bundle(entry), checkCancelled) { resources, reference ->
                ApkIconRenderer(resources, sizePx.coerceIn(1, 512), checkCancelled).render(reference)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            checkCancelled()
            null
        }
    }
}
