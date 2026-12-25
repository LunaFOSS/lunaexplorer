package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.nio.charset.CharacterCodingException
import kotlin.math.abs

data class PsdLayer @JvmOverloads constructor(
    val id: Int,
    val name: String,
    val visible: Boolean,
    val opacity: Int,
    val parentId: Int? = null,
    val folderInitiallyOpen: Boolean? = null,
    val blendMode: PsdBlendMode? = PsdBlendMode.NORMAL,
)

class PsdImage(val width: Int, val height: Int, val argb: IntArray, val approximate: Boolean = false)

class PsdDocument private constructor(
    private val bytes: PsdSource,
    private val header: PsdHeader,
    private val colors: PsdRange,
    private val resources: List<PsdResource>,
    private val layerInfo: PsdLayers,
    private val composite: PsdRange,
    checkCancelled: () -> Unit,
) {
    val width: Int get() = header.width
    val height: Int get() = header.height
    val largeDocument: Boolean get() = header.version == 2
    val layers: List<PsdLayer> = layerInfo.records.asReversed().filter { it.divider != 3 }.map(PsdRecord::layer)
    val canRenameLayers: Boolean get() = layerInfo.layout != null && layers.isNotEmpty()
    private val layerPreview = if (layerInfo.balancedFolders) {
        PsdLayerPreview.build(bytes, header, layerInfo.records, checkCancelled)
    } else null
    val visibilityPreviewIds: Set<Int> get() = layerPreview?.layerIds.orEmpty()
    val opacityPreviewIds: Set<Int> get() = visibilityPreviewIds
    val canPreviewLayerVisibility: Boolean get() = layerPreview != null

    private val hasSavedImage = resources.firstOrNull { it.id == VERSION_INFO }?.let {
        it.data.length >= 5 && bytes[it.data.start + 4].toInt() != 0
    } ?: true
    private val compositeRows by lazy {
        if (!hasSavedImage || composite.length <= 2) null
        else PsdRows(bytes, composite, header.version, width, height, header.depth, header.channels)
    }
    private val palette by lazy {
        if (header.mode == 2 && colors.length == 768) bytes.slice(colors) else byteArrayOf()
    }
    private val transparentIndex by lazy {
        resources.firstOrNull { it.id == TRANSPARENCY_INDEX }?.data?.takeIf { it.length == 2 }?.let {
            PsdInput(bytes, it.start, it.end).u16()
        }
    }
    private val profileResource = resources.firstOrNull { it.id == ICC_PROFILE }?.data
    private val colorProfile by lazy {
        profileResource?.takeIf { it.length in 132..MAX_PROFILE_BYTES }?.let { PsdColorProfile.decode(header.mode, bytes.slice(it)) }
    }
    @Volatile private var cachedComposite: PsdRows? = null
    private val colorChannels = header.savedColorChannels(colors.length)
    private val compositePlanes = colorChannels + if (header.hasCompositeAlpha(colorChannels, layerInfo.mergedAlpha)) 1 else 0
    val benefitsFromCompositeCache: Boolean
        get() = cachedComposite == null && colorChannels in 1..header.channels && compositeRows?.compression in 2..3
    private val grouped = layerInfo.records.any { it.divider != 0 }
    private val simpleLayers = header.mode == RGB && header.depth == 8 && width.toLong() * height <= MAX_EDIT_PIXELS &&
        layerInfo.complete && layers.isNotEmpty() &&
        layerInfo.records.all { it.simple || it.simpleDivider } &&
        layerInfo.records.sumOf { it.width.toLong() * it.height } <= MAX_LAYER_PIXELS &&
        (!grouped || layerPreview?.canRenderFullResolution == true)
    val editable: Boolean = simpleLayers && colors.length == 0 &&
        (profileResource == null || colorProfile != null) &&
        (header.channels == 3 || header.channels == 4 && layerInfo.mergedAlpha) &&
        resources.all { it.id in EDITABLE_RESOURCES && it.canReorder(layerInfo.records.size) }
    val canReorderLayers: Boolean get() = editable

    fun blendModesFor(id: Int): List<PsdBlendMode> = if (editable && layerInfo.records.getOrNull(id)?.simple == true) {
        PsdBlendMode.rasterModes
    } else emptyList()

    fun moveLayer(layers: List<PsdLayer>, id: Int, targetId: Int): List<PsdLayer> {
        if (!editsAllowed(layers) || id == targetId) return layers
        val from = layers.indexOfFirst { it.id == id }
        val to = layers.indexOfFirst { it.id == targetId }
        if (from < 0 || to < 0 || layers[from].parentId != layers[to].parentId) return layers
        val end = subtreeEnd(layers, from)
        val length = end - from
        val destination = if (from < to) subtreeEnd(layers, to) - length else to
        return layers.toMutableList().apply {
            subList(from, end).clear()
            addAll(destination, layers.subList(from, end))
        }
    }

    val thumbnailJpeg: ByteArray? get() = resources.firstOrNull { it.id == THUMBNAIL }?.let {
        jpegFromThumbnail(PsdInput(bytes, it.data.start, it.data.end))
    }

    fun renderLayerThumbnail(layerId: Int, maxDimension: Int = 64, checkCancelled: () -> Unit = {}): PsdImage? {
        require(maxDimension in 1..128)
        checkCancelled()
        val record = layerInfo.records.getOrNull(layerId) ?: return null
        return renderPsdLayerThumbnail(bytes, header, record, maxDimension, checkCancelled)?.displayColor(checkCancelled)
    }

    fun render(
        layers: List<PsdLayer> = this.layers,
        maxDimension: Int = 2048,
        checkCancelled: () -> Unit = {},
    ): PsdImage? {
        require(maxDimension in 1..4096)
        checkCancelled()
        val sampling = maxOf(1, (maxOf(width, height) - 1) / maxDimension + 1)
        val writable = editsAllowed(layers)
        if (layers == this.layers || renameEditsAllowed(layers)) {
            renderComposite(PsdRenderArea(0, 0, width, height, sampling), checkCancelled)?.let { return it }
            if (!simpleLayers) return layerPreview?.render(layers, sampling, checkCancelled)?.displayPreview(checkCancelled)
        } else {
            if (!writable) {
                check(layerPreviewAllowed(layers)) { "These PSD layers cannot be previewed" }
                return checkNotNull(layerPreview).render(layers, sampling, checkCancelled).displayPreview(checkCancelled)
            }
        }
        return renderEditable(layers, sampling, checkCancelled).displayPreview(checkCancelled)
    }

    fun renderRegion(left: Int, top: Int, width: Int, height: Int, layers: List<PsdLayer> = this.layers,
        sampling: Int = 1, checkCancelled: () -> Unit = {}): PsdImage? {
        require(left in 0 until this.width && top in 0 until this.height &&
            width in 1..(this.width - left) && height in 1..(this.height - top) && sampling >= 1)
        val area = PsdRenderArea(left, top, left + width, top + height, sampling)
        require(area.width.toLong() * area.height <= MAX_TILE_PIXELS)
        checkCancelled()
        val writable = editsAllowed(layers)
        if (layers == this.layers || renameEditsAllowed(layers)) {
            renderComposite(area, checkCancelled)?.let { return it }
        } else if (!writable) {
            check(layerPreviewAllowed(layers)) { "These PSD layers cannot be previewed" }
        }
        return layerPreview?.renderRegion(layers, area, checkCancelled, reorder = writable && orderChanged(layers))
            ?.displayPreview(checkCancelled)
    }

    fun withRenderedRows(layers: List<PsdLayer>, checkCancelled: () -> Unit,
        write: (readRows: (first: Int, count: Int) -> IntArray) -> Unit) {
        checkCancelled()
        val original = layers == this.layers || renameEditsAllowed(layers)
        val writable = !original && editsAllowed(layers)
        check(original || writable || layerPreviewAllowed(layers)) { "These PSD layers cannot be previewed" }
        val reorder = writable && orderChanged(layers)
        PsdStripCache().use { strips ->
            write { first, count ->
                checkCancelled()
                require(first in 0 until height && count in 1..(height - first) && count.toLong() * width <= MAX_TILE_PIXELS)
                val area = PsdRenderArea(0, first, width, first + count, 1)
                val saved = if (original) renderComposite(area, checkCancelled) else null
                saved?.argb ?: layerPreview?.renderRegion(layers, area, checkCancelled, reorder, strips)
                    ?.displayPreview(checkCancelled)?.argb ?: throw IOException("Full-resolution preview unavailable")
            }
        }
    }

    /** The caller owns the empty scratch channel and keeps it open after a successful cache. */
    @Synchronized fun prepareCompositeCache(channel: SeekableByteChannel, checkCancelled: () -> Unit = {}): Boolean {
        if (!benefitsFromCompositeCache) return false
        require(channel.size() == 0L)
        channel.position(0L)
        val output = DataOutputStream(Channels.newOutputStream(channel).buffered(64 * 1024))
        val rows = checkNotNull(compositeRows)
        if (!rows.writeRaw(output, compositePlanes, checkCancelled)) return false
        output.flush()
        checkCancelled()
        val raw = PsdChannelSource(channel)
        cachedComposite = PsdRows(raw, PsdRange(0, raw.size), header.version, width, height, header.depth, compositePlanes)
        return true
    }

    private fun renderComposite(area: PsdRenderArea, checkCancelled: () -> Unit): PsdImage? =
        (cachedComposite ?: compositeRows)?.let {
            renderPsdComposite(it, header, palette, layerInfo.mergedAlpha, transparentIndex, area, checkCancelled, colorProfile)
        }

    private fun PsdImage.displayColor(checkCancelled: () -> Unit): PsdImage {
        if (header.depth == 32) return this
        return colorProfile?.applyToRaster(this, checkCancelled) ?: this
    }

    private fun PsdImage.displayPreview(checkCancelled: () -> Unit): PsdImage {
        val image = displayColor(checkCancelled)
        return if (simpleLayers && (profileResource == null || colorProfile != null)) image
        else PsdImage(image.width, image.height, image.argb, approximate = true)
    }

    private fun renderEditable(layers: List<PsdLayer>, sampling: Int, checkCancelled: () -> Unit): PsdImage {
        if (!grouped) return renderPsdLayers(bytes, header, layerInfo.records, layers, sampling, checkCancelled)
        return checkNotNull(checkNotNull(layerPreview).renderRegion(
            layers, PsdRenderArea(0, 0, width, height, sampling), checkCancelled, reorder = orderChanged(layers),
        ))
    }

    fun write(layers: List<PsdLayer>, output: OutputStream, checkCancelled: () -> Unit = {}) {
        checkCancelled()
        if (renameEditsAllowed(layers)) {
            writeNames(layers, output, checkCancelled)
            return
        }
        check(editsAllowed(layers)) { "These PSD layers cannot be edited" }
        val merged = renderEditable(layers, 1, checkCancelled)
        val layersById = layers.associateBy(PsdLayer::id)
        val sourceRecords = if (orderChanged(layers)) recordsInOrder(layers) else layerInfo.records
        val records = sourceRecords.map { source ->
            checkCancelled()
            source to layerRecord(source, layersById[source.layer.id] ?: source.layer)
        }
        val infoLength = checkedLength(2 + records.sumOf { (original, record) ->
            record.size.toLong() + original.channels.sumOf { it.data.length.toLong() }
        })
        val paddedLength = checkedLength(infoLength.toLong() + (infoLength and 1))
        val writeResources = resources.filter { it.id != THUMBNAIL && it.id != LEGACY_THUMBNAIL }
        val resourcesLength = writeResources.sumOf { it.whole.length }
        val tailLength = maxOf(4, layerInfo.tail.length)
        val lengthBytes = if (largeDocument) 8 else 4
        val outerLength = checkedLength(lengthBytes + paddedLength.toLong() + tailLength)
        checkedLength(26L + 4 + colors.length + 4 + resourcesLength + lengthBytes + outerLength + 2 + width.toLong() * height * 4)

        val writer = DataOutputStream(output)
        bytes.writeRange(writer, PsdRange(0, 12))
        writer.writeShort(4)
        bytes.writeRange(writer, PsdRange(14, 26))
        writer.writeInt(colors.length)
        writeRange(writer, colors, checkCancelled)
        writer.writeInt(resourcesLength)
        writeResources.forEach { writeResource(writer, it, sourceRecords, checkCancelled) }
        if (largeDocument) {
            writer.writeLong(outerLength.toLong())
            writer.writeLong(paddedLength.toLong())
        } else {
            writer.writeInt(outerLength)
            writer.writeInt(paddedLength)
        }
        writer.writeShort(-records.size)
        records.forEach { (_, record) -> writer.write(record) }
        records.forEach { (record, _) -> record.channels.forEach { writeRange(writer, it.data, checkCancelled) } }
        if (paddedLength != infoLength) writer.writeByte(0)
        if (layerInfo.tail.length == 0) writer.writeInt(0) else writeRange(writer, layerInfo.tail, checkCancelled)
        writePsdComposite(writer, merged, checkCancelled)
    }

    private fun writeNames(edited: List<PsdLayer>, output: OutputStream, checkCancelled: () -> Unit) {
        val layout = checkNotNull(layerInfo.layout)
        val updates = mutableListOf<PsdReplacement>()
        for ((before, after) in layers.zip(edited).asReversed()) {
            checkCancelled()
            if (before.name != after.name) updates += layerNameUpdates(layerInfo.records[before.id], after.name)
        }
        if (updates.isEmpty()) {
            writeRange(output, PsdRange(0, bytes.size), checkCancelled)
            return
        }
        val newContentLength = checkedLength(layout.contentEnd.toLong() - layout.info.start +
            updates.sumOf { it.replacement.size.toLong() - it.range.length })
        val infoPadding = if (layout.alternate) layout.info.end - layout.contentEnd else newContentLength and 1
        val infoLength = checkedLength(newContentLength.toLong() + infoPadding)
        val externalPadding = if (layout.alternate) (-infoLength) and 3 else 0
        val paddedLength = infoLength.toLong() + externalPadding
        val growth = paddedLength - (layout.paddedEnd - layout.info.start)
        val outerLength = checkedLength(layout.outer.length + growth)
        checkedLength(bytes.size + growth)
        val sectionLengthBytes = if (largeDocument) 8 else 4
        val outerSize = lengthReplacement(layout.outer.start, sectionLengthBytes, outerLength)
        val infoSize = lengthReplacement(layout.info.start, sectionLengthBytes, infoLength)
        val padding = PsdReplacement(PsdRange(layout.contentEnd, layout.paddedEnd), ByteArray(infoPadding + externalPadding))
        writeReplaced(output, PsdRange(0, bytes.size), listOf(outerSize, infoSize) + updates + padding, checkCancelled)
    }

    private fun renameEditsAllowed(edited: List<PsdLayer>): Boolean = canRenameLayers && edited.size == layers.size &&
        edited.indices.all { index ->
            val before = layers[index]
            val after = edited[index]
            before == after || before == after.copy(name = before.name) && validLayerName(after.name)
        }

    private fun editsAllowed(edited: List<PsdLayer>): Boolean {
        if (!editable || edited.size != layers.size) return false
        val seen = HashSet<Int>()
        val folders = ArrayDeque<Int>()
        for (after in edited) {
            val record = layerInfo.records.getOrNull(after.id) ?: return false
            val before = record.layer
            if (record.divider == 3 || !seen.add(after.id) || after.parentId != before.parentId ||
                after.folderInitiallyOpen != before.folderInitiallyOpen || after.opacity !in 0..255 || !validLayerName(after.name) ||
                after.blendMode != before.blendMode && (!record.simple || after.blendMode !in PsdBlendMode.rasterModes)) return false
            while (folders.isNotEmpty() && folders.last() != after.parentId) folders.removeLast()
            if (folders.lastOrNull() != after.parentId) return false
            if (after.folderInitiallyOpen != null) folders.addLast(after.id)
        }
        return true
    }

    private fun orderChanged(edited: List<PsdLayer>): Boolean = edited.indices.any { edited[it].id != layers[it].id }

    private fun subtreeEnd(edited: List<PsdLayer>, start: Int): Int {
        val descendants = hashSetOf(edited[start].id)
        var end = start + 1
        while (end < edited.size && edited[end].parentId in descendants) {
            descendants.add(edited[end].id)
            end++
        }
        return end
    }

    private fun recordsInOrder(edited: List<PsdLayer>): List<PsdRecord> {
        val ends = mutableMapOf<Int, PsdRecord>()
        val folders = ArrayDeque<Int>()
        for (record in layerInfo.records.asReversed()) {
            if (record.divider == 3) ends[folders.removeLast()] = record
            if (record.layer.folderInitiallyOpen != null) folders.addLast(record.layer.id)
        }
        return buildList {
            for (layer in edited) {
                while (folders.isNotEmpty() && folders.last() != layer.parentId) add(ends.getValue(folders.removeLast()))
                add(layerInfo.records[layer.id])
                if (layer.folderInitiallyOpen != null) folders.addLast(layer.id)
            }
            while (folders.isNotEmpty()) add(ends.getValue(folders.removeLast()))
        }.asReversed()
    }

    private fun layerPreviewAllowed(edited: List<PsdLayer>): Boolean {
        val preview = layerPreview ?: return false
        return edited.size == layers.size && edited.indices.all { index ->
            val before = layers[index]
            val after = edited[index]
            before == after || (before.id in preview.layerIds && after.opacity in 0..255 &&
                before == after.copy(visible = before.visible, opacity = before.opacity))
        }
    }

    private fun layerRecord(record: PsdRecord, edit: PsdLayer): ByteArray {
        if (edit == record.layer) return bytes.slice(PsdRange(record.prefix.start, record.extra.end))
        val buffer = ByteArrayOutputStream()
        val writer = DataOutputStream(buffer)
        if (edit.blendMode == record.layer.blendMode) {
            bytes.writeRange(writer, record.prefix)
        } else {
            bytes.writeRange(writer, PsdRange(record.prefix.start, record.prefix.end - 4))
            writer.writeInt(checkNotNull(edit.blendMode).code)
        }
        writer.writeByte(edit.opacity)
        writer.writeByte(bytes[record.prefix.end + 1].toInt())
        writer.writeByte(if (edit.visible) record.flags and 0xfd else record.flags or 2)
        writer.writeByte(bytes[record.prefix.end + 3].toInt())
        val extra = PsdRange(record.extra.start - 4, record.extra.end)
        val updates = if (edit.name == record.layer.name) emptyList() else layerNameUpdates(record, edit.name)
        writeReplaced(writer, extra, updates)
        return buffer.toByteArray()
    }

    private fun layerNameUpdates(record: PsdRecord, name: String): List<PsdReplacement> = buildList {
        val pascal = pascalName(name)
        val unicode = unicodeNameBlock(name)
        val originalNames = record.tags.filter { it.first == LAYER_NAME }.map { it.second }
        val extraLength = checkedLength(record.extra.length.toLong() + pascal.size - record.pascalName.length +
            unicode.size - originalNames.sumOf { it.length })
        add(lengthReplacement(record.extra.start, 4, extraLength))
        add(PsdReplacement(record.pascalName, pascal))
        if (originalNames.isEmpty()) {
            add(PsdReplacement(PsdRange(record.tagEnd, record.tagEnd), unicode))
        } else {
            add(PsdReplacement(originalNames.first(), unicode))
            for (range in originalNames.drop(1)) add(PsdReplacement(range, byteArrayOf()))
        }
    }

    private fun writeReplaced(output: OutputStream, source: PsdRange, updates: List<PsdReplacement>,
        checkCancelled: () -> Unit = {}) {
        var position = source.start
        for ((range, replacement) in updates) {
            writeRange(output, PsdRange(position, range.start), checkCancelled)
            output.write(replacement)
            position = range.end
        }
        writeRange(output, PsdRange(position, source.end), checkCancelled)
    }

    private fun writeResource(writer: DataOutputStream, resource: PsdResource, records: List<PsdRecord>,
        checkCancelled: () -> Unit) {
        val body = resource.data
        if (resource.id == VERSION_INFO && body.length >= 5) {
            writeRange(writer, PsdRange(resource.whole.start, body.start + 4), checkCancelled)
            writer.writeByte(1)
            writeRange(writer, PsdRange(body.start + 5, resource.whole.end), checkCancelled)
        } else if (resource.id == ACTIVE_LAYER && body.length == 2) {
            val previous = PsdInput(bytes, body.start, body.end).u16()
            val index = records.indexOfFirst { it.layer.id == previous }
            writeRange(writer, PsdRange(resource.whole.start, body.start), checkCancelled)
            writer.writeShort(if (index >= 0) index else previous)
        } else if (body.length > 0 && (resource.id == LINK_GROUPS || resource.id == GROUPS_ENABLED)) {
            val stride = if (resource.id == LINK_GROUPS) 2 else 1
            writeRange(writer, PsdRange(resource.whole.start, body.start), checkCancelled)
            records.forEach {
                val start = body.start + it.layer.id * stride
                bytes.writeRange(writer, PsdRange(start, start + stride))
            }
            writeRange(writer, PsdRange(body.end, resource.whole.end), checkCancelled)
        } else {
            writeRange(writer, resource.whole, checkCancelled)
        }
    }

    private fun writeRange(output: OutputStream, range: PsdRange, checkCancelled: () -> Unit) =
        bytes.writeRange(output, range, checkCancelled)

    companion object {
        const val MAX_LAYER_NAME_LENGTH = 4096

        fun read(bytes: ByteArray, checkCancelled: () -> Unit = {}): PsdDocument = read(PsdMemorySource(bytes), checkCancelled)

        /** The caller keeps the channel open for the document's lifetime. */
        fun read(channel: SeekableByteChannel, checkCancelled: () -> Unit = {}): PsdDocument =
            read(PsdChannelSource(channel), checkCancelled)

        private fun read(bytes: PsdSource, checkCancelled: () -> Unit): PsdDocument {
            checkCancelled()
            val input = PsdInput(bytes)
            val header = input.header()
            val colors = input.range(input.length())
            val resourcesInput = input.section()
            val resources = readResources(resourcesInput, checkCancelled)
            val layerInput = input.section(wide = header.version == 2)
            val layers = readLayers(layerInput, header, checkCancelled)
            return PsdDocument(bytes, header, colors, resources, layers, input.range(input.remaining), checkCancelled)
        }

        fun thumbnailJpeg(input: InputStream, checkCancelled: () -> Unit = {}): ByteArray? {
            val stream = DataInputStream(input)
            checkCancelled()
            PsdInput(PsdMemorySource(ByteArray(26).also(stream::readFully))).header()
            val colorLength = stream.readInt()
            if (colorLength !in 0..MAX_RESOURCE_SCAN) return null
            stream.skipExactly(colorLength)
            val size = stream.readInt()
            if (size < 0) throw IOException("Invalid PSD image resources")
            var remaining = minOf(size, MAX_RESOURCE_SCAN - colorLength)
            while (remaining >= 12) {
                checkCancelled()
                if (stream.readInt() != RESOURCE_SIGNATURE) return null
                val id = stream.readUnsignedShort()
                val nameLength = stream.readUnsignedByte()
                val nameBytes = (nameLength + 2) and -2
                if (nameBytes > remaining - 10) return null
                stream.skipExactly(nameBytes - 1)
                val length = stream.readInt()
                remaining -= 10 + nameBytes
                if (length !in 0..remaining) return null
                if (id == THUMBNAIL && length in 30..MAX_THUMBNAIL_BYTES + 28) {
                    val data = ByteArray(length)
                    stream.readFully(data)
                    return jpegFromThumbnail(PsdInput(PsdMemorySource(data)))
                }
                val padding = length and 1
                if (padding > remaining - length) return null
                stream.skipExactly(length + padding)
                remaining -= length + padding
            }
            return null
        }
    }
}

private fun DataInputStream.skipExactly(count: Int) {
    var remaining = count
    while (remaining > 0) {
        val skipped = skipBytes(remaining)
        if (skipped == 0) {
            readByte()
            remaining--
        } else remaining -= skipped
    }
}

private fun PsdInput.header(): PsdHeader {
    if (i32() != 0x38425053) throw IOException("Invalid PSD signature")
    val version = u16()
    if (version !in 1..2) throw IOException("Unsupported PSD version")
    skip(6)
    val channels = u16()
    val height = i32()
    val width = i32()
    val depth = u16()
    val mode = u16()
    val maxDimension = if (version == 1) 30_000 else 300_000
    if (width !in 1..maxDimension || height !in 1..maxDimension || channels !in 1..56 ||
        depth != 1 && depth != 8 && depth != 16 && depth != 32) throw IOException("Invalid PSD image size")
    return PsdHeader(version, width, height, channels, depth, mode)
}

private fun readResources(input: PsdInput, checkCancelled: () -> Unit): List<PsdResource> = buildList {
    while (input.remaining >= 12) {
        checkCancelled()
        if (size == MAX_RESOURCES) throw IOException("Too many PSD image resources")
        val start = input.position
        if (input.i32() != RESOURCE_SIGNATURE) throw IOException("Invalid PSD image resource")
        val id = input.u16()
        val name = input.u8()
        input.skip(((name + 2) and -2) - 1)
        val data = input.range(input.length())
        input.skip(data.length and 1)
        add(PsdResource(id, PsdRange(start, input.position), data))
    }
    if (input.remaining != 0) throw IOException("Truncated PSD image resources")
}

private fun jpegFromThumbnail(input: PsdInput): ByteArray? {
    if (input.remaining !in 30..MAX_THUMBNAIL_BYTES + 28 || input.i32() != 1) return null
    val width = input.i32()
    val height = input.i32()
    if (width !in 1..2048 || height !in 1..2048) return null
    input.skip(8)
    val size = input.i32()
    if (input.u16() != 24 || input.u16() != 1 || size !in 2..input.remaining) return null
    val range = input.range(size)
    if (input.bytes[range.start].toInt() != -1 || input.bytes[range.start + 1].toInt() != -40) return null
    return input.bytes.slice(range)
}

private fun readLayers(input: PsdInput, header: PsdHeader, checkCancelled: () -> Unit): PsdLayers {
    if (input.remaining == 0) return PsdLayers(emptyList(), false)
    val version = header.version
    val outer = PsdRange(input.position, input.end)
    val main = input.section(wide = version == 2)
    val tail = PsdRange(input.position, input.end)
    val global = readLayerTail(input, header, checkCancelled)
    val alternate = global.alternate
    val info = alternate?.input ?: main
    if (info.remaining < 2) return PsdLayers(emptyList(), false)
    val infoRange = PsdRange(info.position, info.end)
    val hasMainLayers = main.remaining >= 2 && PsdInput(main.bytes, main.position, main.end).i16() != 0
    val count = info.i16()
    if (abs(count) > MAX_LAYERS) return PsdLayers(emptyList(), count < 0)
    return try {
        val records = List(abs(count)) { index ->
            checkCancelled()
            readLayer(info, version, index)
        }.map { (record, lengths) ->
            checkCancelled()
            val channels = lengths.map { (id, length) -> PsdChannel(id, info.range(length)) }
            record.copy(channels = channels, simple = record.simple && channels.all {
                val channel = PsdInput(info.bytes, it.data.start, it.data.end)
                when (channel.u16()) {
                    0 -> channel.remaining.toLong() in record.width.toLong() * record.height..record.width.toLong() * record.height + 1
                    in 1..3 -> channel.remaining > 0
                    else -> false
                }
            })
        }
        val hasPadding = info.remaining <= 3 && info.allZero()
        val grouped = groupLayerRecords(records, checkCancelled)
        val complete = hasPadding && alternate == null && global.visualSafe && grouped != null
        val renameSafe = hasPadding && global.complete && grouped != null && records.all { it.completeExtra } &&
            if (alternate == null) global.layerBlocks == 0 else global.layerBlocks == 1 && !hasMainLayers
        val layout = if (renameSafe) PsdLayerLayout(outer, infoRange, info.position, alternate?.paddedEnd ?: info.end,
            alternate = alternate != null) else null
        PsdLayers(grouped ?: records, count < 0, complete, tail, balancedFolders = grouped != null, layout = layout)
    } catch (_: IOException) {
        PsdLayers(emptyList(), count < 0)
    }
}

private fun groupLayerRecords(records: List<PsdRecord>, checkCancelled: () -> Unit): List<PsdRecord>? {
    val folders = ArrayDeque<Int>()
    val ordered = records.asReversed().map { record ->
        checkCancelled()
        if (record.divider == 3) {
            if (folders.isEmpty()) return null
            folders.removeLast()
            record
        } else {
            val layer = record.layer
            val parent = folders.lastOrNull()
            if (layer.folderInitiallyOpen != null) folders.addLast(layer.id)
            if (parent == null) record else record.copy(layer = layer.copy(parentId = parent))
        }
    }
    return ordered.asReversed().takeIf { folders.isEmpty() }
}

private fun readLayerTail(input: PsdInput, header: PsdHeader, checkCancelled: () -> Unit): PsdLayerTail {
    val key = when (header.depth) {
        16 -> tagCode("Lr16")
        32 -> tagCode("Lr32")
        else -> tagCode("Layr")
    }
    val tail = PsdInput(input.bytes, input.position, input.end)
    if (tail.remaining == 0) return PsdLayerTail(complete = true, visualSafe = true)
    var alternate: PsdLayerBlock? = null
    var layerBlocks = 0
    return try {
        val maskLength = tail.length()
        tail.skip(maskLength)
        var visualSafe = maskLength == 0
        var tags = 0
        while (tail.remaining >= 12) {
            checkCancelled()
            if (++tags > MAX_RESOURCES) throw IOException("Too many PSD global layer properties")
            val signature = tail.i32()
            if (signature != RESOURCE_SIGNATURE && signature != 0x38423634) throw IOException("Invalid PSD global layer property")
            val tag = tail.i32()
            val section = tail.section(wide = header.version == 2 && tag in WIDE_LAYER_TAGS)
            val padding = tail.layerTagPadding((-section.remaining) and 3)
            if (tag in LAYER_INFO_TAGS && section.remaining != 0) layerBlocks++
            if (tag == key && alternate == null && section.remaining >= 2) {
                alternate = PsdLayerBlock(section, tail.position + padding)
            }
            val displayMask = tag == FILTER_MASK && section.remaining == 12 &&
                (signature == RESOURCE_SIGNATURE || header.version == 2)
            val editableTag = displayMask || signature == RESOURCE_SIGNATURE && tag in EDITABLE_GLOBAL_TAGS
            if (!editableTag || padding != (section.remaining and 1)) visualSafe = false
            tail.skip(padding)
        }
        val complete = tail.remaining <= 3 && tail.allZero()
        PsdLayerTail(alternate, layerBlocks, complete = complete, visualSafe = complete && visualSafe)
    } catch (_: IOException) {
        PsdLayerTail(alternate, layerBlocks)
    }
}

private fun readLayer(input: PsdInput, version: Int, index: Int): Pair<PsdRecord, List<Pair<Int, Int>>> {
    val start = input.position
    val top = input.i32()
    val left = input.i32()
    val bottom = input.i32()
    val right = input.i32()
    val channels = input.u16()
    if (channels > 56) throw IOException("Invalid PSD layer channels")
    val lengths = List(channels) { input.i16() to input.length(wide = version == 2) }
    if (input.i32() != RESOURCE_SIGNATURE) throw IOException("Invalid PSD layer blend")
    val blend = input.i32()
    val prefix = PsdRange(start, input.position)
    val opacity = input.u8()
    val clipping = input.u8()
    val flags = input.u8()
    input.skip(1)
    val extra = input.section()
    val extraRange = PsdRange(extra.position, extra.end)
    val mask = extra.range(extra.length())
    val ranges = extra.section()
    val defaultRanges = ranges.remaining % 4 == 0 && ranges.remaining <= 5 * 8 &&
        List(ranges.remaining / 4) { ranges.i32() }.all { it == 0x0000ffff }
    val nameStart = extra.position
    val nameLength = extra.u8()
    var name = extra.legacyName(nameLength)
    val expectedNamePadding = (-nameLength - 1) and 3
    val namePadding = extra.layerTagPadding(expectedNamePadding)
    extra.skip(namePadding)
    val pascalName = PsdRange(nameStart, extra.position)
    var divider = 0
    var groupBlend = blend
    var hasNestedDivider = false
    var fillOpacity = 255
    var supported = namePadding == expectedNamePadding
    val tags = buildList {
        while (extra.remaining >= 12) {
            if (size == MAX_LAYER_TAGS) throw IOException("Too many PSD layer properties")
            val tagStart = extra.position
            val signature = extra.i32()
            val key = extra.i32()
            if (signature != RESOURCE_SIGNATURE && signature != 0x38423634) throw IOException("Invalid PSD layer property")
            val tag = extra.section(wide = version == 2 && key in WIDE_LAYER_TAGS)
            val expectedPadding = tag.remaining and 1
            val padding = extra.layerTagPadding(expectedPadding)
            extra.skip(padding)
            supported = supported && padding == expectedPadding
            when (key) {
                LAYER_NAME -> {
                    val unicode = tag.unicodeName()
                    if (unicode == null) supported = false else name = unicode
                }
                0x6c736374, 0x6c73646b -> {
                    if (tag.remaining < 4) supported = false
                    else if (key == 0x6c73646b || !hasNestedDivider) {
                        hasNestedDivider = key == 0x6c73646b
                        divider = tag.i32()
                        if (tag.remaining >= 8) {
                            val signature = tag.i32()
                            val mode = tag.i32()
                            if (signature == RESOURCE_SIGNATURE) groupBlend = mode else supported = false
                        }
                        if (tag.remaining == 4 && tag.i32() != 0) supported = false
                        if (tag.remaining != 0) supported = false
                    }
                }
                0x694f7061 -> {
                    if (tag.remaining > 0) fillOpacity = tag.u8() else supported = false
                    supported = supported && fillOpacity == 255
                }
                0x6b6e6b6f -> supported = supported && tag.remaining > 0 && tag.u8() == 0
                0x73686d64 -> supported = supported && tag.safeLayerMetadata()
                0x66787270 -> supported = supported && tag.remaining == 16
                else -> supported = supported && key in EDITABLE_LAYER_TAGS
            }
            add(key to PsdRange(tagStart, extra.position))
        }
    }
    val width = right.toLong() - left
    val height = bottom.toLong() - top
    val ids = lengths.map { it.first }.toSet()
    val completeExtra = extra.remaining <= 3 && extra.allZero()
    val supportedRaster = supported && completeExtra && extraRange.length <= MAX_LAYER_EXTRA &&
        mask.length == 0 && defaultRanges && clipping == 0 && validLayerName(name)
    val mode = PsdBlendMode.fromCode(if (divider == 0) blend else groupBlend)
    val simple = supportedRaster && flags and 0x10 == 0 && mode in PsdBlendMode.rasterModes && divider == 0 &&
        width in 1..30_000 && height in 1..30_000 &&
        (ids == setOf(0, 1, 2) || ids == setOf(-1, 0, 1, 2)) && lengths.size == ids.size &&
        lengths.all { it.second >= 2 }
    val simpleDivider = supportedRaster && divider in 1..3 && (mode == PsdBlendMode.NORMAL || mode == PsdBlendMode.PASS_THROUGH) &&
        width == 0L && height == 0L && lengths.all { it.second <= 2 }
    val initiallyOpen = when (divider) {
        1 -> true
        2 -> false
        else -> null
    }
    val layer = PsdLayer(index, name, flags and 2 == 0, opacity, folderInitiallyOpen = initiallyOpen, blendMode = mode)
    return PsdRecord(layer, left, top, right, bottom, flags, prefix, extraRange, pascalName, tags, divider, simple,
        if (divider == 0) blend else groupBlend, clipping != 0, fillOpacity, mask,
        tagEnd = extra.position, completeExtra = completeExtra, simpleDivider = simpleDivider) to lengths
}

private fun PsdInput.safeLayerMetadata(): Boolean {
    if (remaining < 4) return false
    val count = i32()
    if (count !in 0..MAX_LAYER_TAGS) return false
    return try {
        repeat(count) {
            if (i32() != RESOURCE_SIGNATURE || i32() != CUSTOM_METADATA) return false
            skip(4)
            skip(length())
        }
        remaining <= 3 && allZero()
    } catch (_: IOException) {
        false
    }
}

private fun PsdInput.layerTagPadding(expected: Int): Int {
    if (hasLayerTag(expected)) return expected
    // Some writers omit padding before the next tagged block.
    for (offset in 0..minOf(3, remaining)) {
        if (offset > 0 && bytes[position + offset - 1].toInt() != 0) break
        if (hasLayerTag(offset)) return offset
    }
    return minOf(expected, remaining)
}

private fun PsdInput.hasLayerTag(offset: Int): Boolean {
    if (remaining - offset < 12) return false
    val signature = PsdInput(bytes, position + offset, end).i32()
    return signature == RESOURCE_SIGNATURE || signature == 0x38423634
}

private fun PsdInput.legacyName(length: Int): String {
    val name = bytes.slice(range(length))
    return try {
        name.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        buildString(length) {
            for (byte in name) {
                val value = byte.toInt() and 255
                append(if (value < 128) value.toChar() else MAC_ROMAN_HIGH[value - 128])
            }
        }
    }
}

private fun macRomanName(name: String): ByteArray = ByteArray(minOf(name.length, 255)) { index ->
    val character = name[index]
    if (character.code in 32..126) character.code.toByte()
    else {
        val high = MAC_ROMAN_HIGH.indexOf(character)
        if (high >= 0) (high + 128).toByte() else '?'.code.toByte()
    }
}

private fun validLayerName(name: String): Boolean =
    name.length <= PsdDocument.MAX_LAYER_NAME_LENGTH && Charsets.UTF_16BE.newEncoder().canEncode(name)

private fun pascalName(name: String): ByteArray {
    val legacy = macRomanName(name)
    return ByteArray((legacy.size + 4) and -4).also {
        it[0] = legacy.size.toByte()
        legacy.copyInto(it, 1)
    }
}

private fun unicodeNameBlock(name: String): ByteArray {
    val count = name.length
    val length = (4 + count * 2 + 3) and -4
    return ByteBuffer.allocate(12 + length)
        .putInt(RESOURCE_SIGNATURE).putInt(LAYER_NAME).putInt(length).putInt(count)
        .also { buffer -> name.forEach { buffer.putChar(it) } }.array()
}

private fun checkedLength(length: Long): Int {
    if (length !in 0..Int.MAX_VALUE.toLong()) throw IOException("PSD edit exceeds the file size limit")
    return length.toInt()
}

private fun lengthReplacement(start: Int, bytes: Int, length: Int): PsdReplacement =
    PsdReplacement(PsdRange(start - bytes, start), ByteBuffer.allocate(bytes).putInt(bytes - 4, length).array())

private fun PsdInput.unicodeName(): String? {
    if (remaining < 4) return null
    val count = i32()
    if (count !in 0..PsdDocument.MAX_LAYER_NAME_LENGTH + 1 || count > remaining / 2) return null
    val range = range(count * 2)
    return try {
        Charsets.UTF_16BE.newDecoder().decode(ByteBuffer.wrap(bytes.slice(range)))
            .toString().removeSuffix("\u0000")
    } catch (_: CharacterCodingException) {
        null
    }
}

private data class PsdLayers(
    val records: List<PsdRecord>,
    val mergedAlpha: Boolean,
    val complete: Boolean = false,
    val tail: PsdRange = PsdRange(0, 0),
    val balancedFolders: Boolean = true,
    val layout: PsdLayerLayout? = null,
)

private data class PsdLayerLayout(
    val outer: PsdRange,
    val info: PsdRange,
    val contentEnd: Int,
    val paddedEnd: Int,
    val alternate: Boolean,
)

private data class PsdLayerBlock(val input: PsdInput, val paddedEnd: Int)

private data class PsdLayerTail(
    val alternate: PsdLayerBlock? = null,
    val layerBlocks: Int = 0,
    val complete: Boolean = false,
    val visualSafe: Boolean = false,
)

private data class PsdReplacement(val range: PsdRange, val replacement: ByteArray)

private data class PsdResource(val id: Int, val whole: PsdRange, val data: PsdRange) {
    fun canReorder(layerCount: Int): Boolean = when (id) {
        ACTIVE_LAYER -> data.length == 2
        LINK_GROUPS -> data.length == 0 || data.length == layerCount * 2
        GROUPS_ENABLED -> data.length == 0 || data.length == layerCount
        else -> true
    }
}

internal data class PsdHeader(val version: Int, val width: Int, val height: Int, val channels: Int, val depth: Int, val mode: Int)

internal data class PsdChannel(val id: Int, val data: PsdRange)

internal data class PsdRecord(
    val layer: PsdLayer,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val flags: Int,
    val prefix: PsdRange,
    val extra: PsdRange,
    val pascalName: PsdRange,
    val tags: List<Pair<Int, PsdRange>>,
    val divider: Int,
    val simple: Boolean,
    val blend: Int,
    val clipped: Boolean,
    val fillOpacity: Int,
    val mask: PsdRange,
    val tagEnd: Int,
    val completeExtra: Boolean,
    val simpleDivider: Boolean,
    val channels: List<PsdChannel> = emptyList(),
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

internal class PsdInput(val bytes: PsdSource, start: Int = 0, val end: Int = bytes.size) {
    var position = start
        private set
    val remaining: Int get() = end - position

    fun u8(): Int {
        if (remaining == 0) throw IOException("Truncated PSD")
        return bytes[position++].toInt() and 255
    }

    fun u16(): Int = (u8() shl 8) or u8()
    fun i16(): Int = u16().toShort().toInt()
    fun i32(): Int = (u16() shl 16) or u16()

    fun length(wide: Boolean = false): Int {
        if (wide && i32() != 0) throw IOException("PSD section is too large")
        return i32().also { if (it < 0) throw IOException("PSD section is too large") }
    }

    fun section(wide: Boolean = false): PsdInput {
        val data = range(length(wide))
        return PsdInput(bytes, data.start, data.end)
    }

    fun range(size: Int): PsdRange {
        val start = position
        skip(size)
        return PsdRange(start, position)
    }

    fun skip(size: Int) {
        if (size !in 0..remaining) throw IOException("Truncated PSD")
        position += size
    }

    fun allZero(): Boolean = (position until end).all { bytes[it].toInt() == 0 }
}

internal data class PsdRange(val start: Int, val end: Int) {
    val length: Int get() = end - start
}

private const val RESOURCE_SIGNATURE = 0x3842494d
private const val ACTIVE_LAYER = 1024
private const val LINK_GROUPS = 1026
private const val LEGACY_THUMBNAIL = 1033
private const val THUMBNAIL = 1036
private const val ICC_PROFILE = 1039
private const val VERSION_INFO = 1057
private const val TRANSPARENCY_INDEX = 1047
private const val GROUPS_ENABLED = 1072
private const val LAYER_NAME = 0x6c756e69
private const val CUSTOM_METADATA = 0x63757374
private const val FILTER_MASK = 0x464d736b
internal const val RGB = 3
private const val MAX_LAYERS = 1024
private const val MAX_RESOURCES = 4096
private const val MAX_LAYER_TAGS = 128
private const val MAC_ROMAN_HIGH =
    "\u00c4\u00c5\u00c7\u00c9\u00d1\u00d6\u00dc\u00e1\u00e0\u00e2\u00e4\u00e3\u00e5\u00e7\u00e9\u00e8" +
    "\u00ea\u00eb\u00ed\u00ec\u00ee\u00ef\u00f1\u00f3\u00f2\u00f4\u00f6\u00f5\u00fa\u00f9\u00fb\u00fc" +
    "\u2020\u00b0\u00a2\u00a3\u00a7\u2022\u00b6\u00df\u00ae\u00a9\u2122\u00b4\u00a8\u2260\u00c6\u00d8" +
    "\u221e\u00b1\u2264\u2265\u00a5\u00b5\u2202\u2211\u220f\u03c0\u222b\u00aa\u00ba\u03a9\u00e6\u00f8" +
    "\u00bf\u00a1\u00ac\u221a\u0192\u2248\u2206\u00ab\u00bb\u2026\u00a0\u00c0\u00c3\u00d5\u0152\u0153" +
    "\u2013\u2014\u201c\u201d\u2018\u2019\u00f7\u25ca\u00ff\u0178\u2044\u20ac\u2039\u203a\ufb01\ufb02" +
    "\u2021\u00b7\u201a\u201e\u2030\u00c2\u00ca\u00c1\u00cb\u00c8\u00cd\u00ce\u00cf\u00cc\u00d3\u00d4" +
    "\uf8ff\u00d2\u00da\u00db\u00d9\u0131\u02c6\u02dc\u00af\u02d8\u02d9\u02da\u00b8\u02dd\u02db\u02c7"
private const val MAX_LAYER_EXTRA = 32 * 1024
private const val MAX_EDIT_PIXELS = 8_000_000
private const val MAX_TILE_PIXELS = 4L * 1024 * 1024
private const val MAX_LAYER_PIXELS = 24_000_000
private const val MAX_RESOURCE_SCAN = 4 * 1024 * 1024
private const val MAX_THUMBNAIL_BYTES = 512 * 1024
private const val MAX_PROFILE_BYTES = 2 * 1024 * 1024
private val EDITABLE_LAYER_TAGS = listOf("lyid", "lyvr", "lnsr", "lclr", "lspf", "clbl", "infx").map(::tagCode).toSet()
private val EDITABLE_GLOBAL_TAGS = listOf("Patt", "Pat2", "Pat3", "Anno", "pths", "cinf").map(::tagCode).toSet()
private val LAYER_INFO_TAGS = listOf("Layr", "Lr16", "Lr32").map(::tagCode).toSet()
private val WIDE_LAYER_TAGS = listOf("LMsk", "Lr16", "Lr32", "Layr", "Mt16", "Mt32", "Mtrn", "Alph", "FMsk", "lnk2",
    "FEid", "FXid", "PxSD").map(::tagCode).toSet()
private val EDITABLE_RESOURCES = setOf(1005, 1006, 1008, 1010, 1011, 1013, 1016, 1020, 1024, 1026, 1028, 1032, 1033,
    1034, 1035, 1036, 1037, 1039, 1040, 1041, 1042, 1044, 1045, 1049, 1050, 1053, 1054, 1057, 1058, 1059, 1060, 1061,
    1062, 1064, 1069, 1071, 1072, 1073, 1074, 1082, 1083, 1084, 1085, 1088, 10000)

private fun tagCode(name: String): Int = name.fold(0) { code, character -> code shl 8 or character.code }
