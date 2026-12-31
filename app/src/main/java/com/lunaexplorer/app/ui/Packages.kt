package com.lunaexplorer.app.ui

import android.app.Application
import android.content.Intent
import com.lunaexplorer.app.AppGraph
import com.lunaexplorer.app.storage.ApkPreview
import com.lunaexplorer.app.storage.AppFilter
import com.lunaexplorer.app.storage.InstalledApp
import com.lunaexplorer.app.storage.PackageBundle
import com.lunaexplorer.core.ApkReport
import com.lunaexplorer.core.BudgetedReads
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.NonClosing
import com.lunaexplorer.core.OperationRequest
import com.lunaexplorer.core.OperationType
import com.lunaexplorer.core.PathAddressable
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Packages(
    private val application: Application,
    private val graph: AppGraph,
    private val scope: CoroutineScope,
    private val resolver: PathResolver,
    private val message: (String) -> Unit,
    private val reload: () -> Unit,
) {

    fun isPackage(entry: Entry) = graph.installer.isPackage(entry)
    fun canInstall() = graph.installer.canInstall()
    fun requestInstallPermission() = start(graph.installer.unknownSourcesIntent())

    suspend fun inspect(entry: Entry): PackageBundle = graph.installer.inspect(entry)

    internal fun remotePackage(entry: Entry): Boolean = !entry.ref.isVaultEntry && !entry.directory &&
        Capability.READ in entry.capabilities && isPackage(entry) &&
        Feature.NETWORK in graph.providers.provider(entry.ref).features

    internal suspend fun remoteReport(entry: Entry): ApkReport? {
        if (!remotePackage(entry)) return null
        val reads = graph.providers.provider(entry.ref) as? BudgetedReads ?: return null
        return ApkPreview.details(entry, reads, application.packageManager)
    }

    suspend fun manifestOf(entry: Entry): String = graph.installer.manifestOf(entry)

    suspend fun manifestOf(app: InstalledApp): String =
        graph.installer.manifestOfFile(requireNotNull(app.sourceDir) { "This app has no readable base APK" })

    suspend fun packageNameOf(entry: Entry): String? = withContext(Dispatchers.IO) {
        resolver.pathOf(entry.ref)?.let { graph.installer.packageOfFile(it) }
    }

    fun installedVersionOf(packageName: String) = graph.installer.installedVersion(packageName)

    fun install(
        entry: Entry,
        parts: Set<String>,
        onStatus: (String) -> Unit,
        onFinished: (Boolean, String) -> Unit,
    ) {
        scope.launch {
            // Register before committing so the installation confirmation broadcast has a receiver.
            val receiver = graph.installer.observe(
                onPrompt = { intent -> start(intent) },
                onFinished = { ok, text ->
                    message(text)
                    onFinished(ok, text)
                    if (ok) reload()
                },
            )
            try {
                graph.installer.install(entry, parts, onStatus)
            } catch (error: Exception) {
                onFinished(false, error.message ?: "The package could not be installed")
            } finally {
                scope.launch {
                    delay(120_000)
                    graph.installer.stopObserving(receiver)
                }
            }
        }
    }

    fun listApps(filter: AppFilter): Flow<List<InstalledApp>> = graph.apps.list(filter)

    suspend fun appDetail(packageName: String) = graph.apps.detail(packageName)

    fun launchable(packageName: String): Any? = graph.apps.launchIntent(packageName)

    fun launch(packageName: String) = start(graph.apps.launchIntent(packageName))
    fun openSettings(packageName: String) = start(graph.apps.settingsIntent(packageName))
    fun openStore(packageName: String) = start(graph.apps.storeIntent(packageName))
    fun uninstall(packageName: String) = start(graph.apps.uninstallIntent(packageName))

    private fun start(intent: Intent?) {
        if (intent == null) { message("This app has nothing to open"); return }
        try {
            application.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            message("Nothing on this device can handle that")
        }
    }

    fun extract(app: InstalledApp, destination: NodeRef, verify: Boolean, onDone: (String?) -> Unit) {
        scope.launch {
            var failure: String? = null
            try {
                val id = queueExtraction(app, destination, verify)
                val rows = graph.database.queue.first { queue ->
                    queue.none { it.id == id && (it.status == "QUEUED" || it.status == "RUNNING") }
                }
                val result = checkNotNull(rows.find { it.id == id }) { "Extraction result is unavailable" }
                check(result.status == "SUCCEEDED") { result.results.lastOrNull() ?: result.detail }
                message("Extracted ${app.label}")
                reload()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                failure = "Could not extract ${app.label}: " +
                    (error.message?.takeIf { it.isNotBlank() } ?: error::class.java.simpleName)
                message(failure)
            } finally {
                onDone(failure)
            }
        }
    }

    private suspend fun queueExtraction(app: InstalledApp, destination: NodeRef, verify: Boolean): String = withContext(Dispatchers.IO) {
        val provider = graph.providers.provider(destination)
        val folder = provider.stat(destination)
        require(folder.directory && Capability.CREATE in folder.capabilities) { "This folder is read-only" }
        val path = (provider as? PathAddressable)?.pathOf(destination)
        require(path == null || !graph.incoming.ownsDirectory(path)) { "Choose a folder outside Luna’s temporary files" }
        val all = graph.apps.componentsOf(app)
        // Unreadable splits are skipped; the rest is still exported.
        val components = all.filter { (_, path) -> File(path).canRead() }
        check(components.isNotEmpty()) { "None of ${app.label}'s ${all.size} package files could be read" }
        val safeLabel = app.label.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { app.packageName }
        val version = app.versionName?.replace(Regex("[^A-Za-z0-9._-]"), "") ?: app.versionCode.toString()
        val bundle = components.size > 1
        val name = "$safeLabel-$version.${if (bundle) "xapk" else "apk"}"
        val mime = if (bundle) "application/octet-stream" else "application/vnd.android.package-archive"
        val request = OperationRequest(type = OperationType.COPY, destination = destination, name = name, verify = verify)
        graph.incoming.withGeneratedPackage(mime, graph.database::pendingSources, enqueue = { source ->
            graph.queue.enqueue(request.copy(sources = listOf(source)), "Extract ${app.label}")
        }) { output ->
            if (bundle) writeBundle(app, components, output, coroutineContext::ensureActive)
            else File(components.single().second).inputStream().use { it.copyTo(output) }
        }
        request.id
    }

    private fun writeBundle(app: InstalledApp, components: List<Pair<String, String>>, output: OutputStream,
        cancel: () -> Unit) {
        val buffer = ByteArray(128 * 1024)
        ZipOutputStream(NonClosing(output)).use { zip ->
            for ((name, path) in components) {
                File(path).inputStream().use { source ->
                    fun copy(write: (ByteArray, Int, Int) -> Unit) {
                        while (true) {
                            cancel()
                            val count = source.read(buffer)
                            if (count < 0) break
                            write(buffer, 0, count)
                        }
                    }
                    val entry = ZipEntry(name)
                    // A stored base supports range reads. ZipOutputStream needs its CRC before the header.
                    if (name == "base.apk") {
                        val checksum = CRC32()
                        copy(checksum::update)
                        entry.method = ZipEntry.STORED
                        entry.size = source.channel.position()
                        entry.compressedSize = entry.size
                        entry.crc = checksum.value
                        source.channel.position(0)
                    }
                    zip.putNextEntry(entry)
                    copy(zip::write)
                    zip.closeEntry()
                }
            }
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(bundleManifest(app, components).toByteArray())
            zip.closeEntry()
        }
    }

    /** manifest.json of the XAPK layout. */
    private fun bundleManifest(app: InstalledApp, components: List<Pair<String, String>>): String {
        val splits = components.filter { it.first != "base.apk" }
            .joinToString(",") { """{"file":"${it.first}","id":"${it.first.removeSuffix(".apk")}"}""" }
        return """{"package_name":"${app.packageName}","name":"${app.label.replace("\"", "")}",""" +
            """"version_code":"${app.versionCode}","version_name":"${app.versionName ?: ""}",""" +
            """"split_apks":[$splits]}"""
    }
}
