package com.lunaexplorer.app.storage.lockbox

import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader
import javax.xml.parsers.SAXParserFactory
import okhttp3.HttpUrl
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler

private const val LIST_LIMIT = 256L * 1024 * 1024
private const val TOKEN_LIMIT = 64 * 1024
private val XML_DECLARATION = Regex(
    """<\?xml\s+version\s*=\s*["']1\.0["'](?:\s+encoding\s*=\s*["'](?i:utf-8)["'])?(?:\s+standalone\s*=\s*["'](?:yes|no)["'])?\s*\?>"""
)

private fun invalid(): Nothing = throw LockboxException(LockboxException.CORRUPT)
private fun tooLarge(): Nothing = throw LockboxException(LockboxException.TOO_LARGE)

// Reject declarations before the parser can resolve entities, and bound its token buffer.
private class InventoryInput(stream: InputStream, private val check: () -> Unit) : FilterInputStream(stream) {
    var bytes = 0L
        private set
    private var token = 0
    private var afterOpen = false
    private var declaration: StringBuilder? = null

    private fun inspect(value: Int) {
        if (++bytes > LIST_LIMIT) tooLarge()
        if (afterOpen && value == '!'.code) invalid()
        if (afterOpen && value == '?'.code) {
            if (bytes != 2L) invalid()
            declaration = StringBuilder("<")
        }
        declaration?.let {
            if (it.length >= 512) tooLarge()
            it.append(value.toChar())
            if (value == '>'.code) {
                if (!XML_DECLARATION.matches(it)) invalid()
                declaration = null
            }
        }
        afterOpen = value == '<'.code
        if (afterOpen) token = 0
        if (++token > TOKEN_LIMIT) tooLarge()
    }

    override fun read(): Int {
        check()
        return super.read().also { if (it != -1) inspect(it) }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        check()
        val count = super.read(buffer, offset, length)
        for (index in offset until offset + count) inspect(buffer[index].toInt() and 255)
        return count
    }
}

internal fun webDavInventory(folder: HttpUrl, stream: InputStream, length: Long,
    check: () -> Unit, accept: (String, Long, String) -> Unit) {
    if (length > LIST_LIMIT) tooLarge()
    val input = InventoryInput(stream, check)
    val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
    val handler = DavInventory(folder, accept)
    parser.entityResolver = handler
    parser.errorHandler = handler
    parser.contentHandler = handler
    parser.parse(InputSource(InputStreamReader(input, Charsets.UTF_8.newDecoder())))
    if (length >= 0 && input.bytes != length) invalid()
}

private class DavInventory(folder: HttpUrl, private val accept: (String, Long, String) -> Unit) : DefaultHandler() {
    private val origin = folder.toString().removeSuffix(folder.encodedPath)
    private val base = folder.encodedPath.removeSuffix("/")
    private val stack = ArrayList<String>(7)
    private val text = StringBuilder()
    private var rootSeen = false
    private var name: String? = null
    private var objectName: String? = null
    private var isFolder: Boolean? = null
    private var size: Long? = null
    private var tag: String? = null
    private var propSeen = false
    private var propertySeen = false
    private var statusSeen = false
    private var missingAllowed = false

    override fun error(e: SAXParseException) = invalid()
    override fun fatalError(e: SAXParseException) = invalid()
    override fun resolveEntity(publicId: String?, systemId: String?): InputSource = invalid()
    override fun processingInstruction(target: String?, data: String?) = invalid()
    override fun skippedEntity(name: String?) = invalid()

    override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
        if (uri != "DAV:" || attributes.length != 0) invalid()
        val parent = stack.lastOrNull()
        when (localName) {
            "multistatus" -> if (parent != null) invalid()
            "response" -> {
                if (parent != "multistatus") invalid()
                name = null
                objectName = null
                isFolder = null
                size = null
                tag = null
            }
            "href" -> if (parent != "response" || name != null) invalid()
            "propstat" -> {
                if (parent != "response" || name == null) invalid()
                propSeen = false
                propertySeen = false
                statusSeen = false
                missingAllowed = objectName == null
            }
            "prop" -> {
                if (parent != "propstat" || propSeen) invalid()
                propSeen = true
            }
            "resourcetype" -> {
                if (parent != "prop" || isFolder != null) invalid()
                propertySeen = true
                missingAllowed = false
                isFolder = false
            }
            "collection" -> {
                if (parent != "resourcetype" || isFolder != false) invalid()
                isFolder = true
            }
            "getcontentlength", "getetag" -> {
                if (parent != "prop") invalid()
                propertySeen = true
            }
            "status" -> {
                if (parent != "propstat" || !propSeen || !propertySeen || statusSeen) invalid()
                statusSeen = true
            }
            else -> invalid()
        }
        stack.add(localName)
    }

    override fun characters(chars: CharArray, start: Int, length: Int) {
        when (stack.lastOrNull()) {
            "href", "getetag", "getcontentlength", "status" -> {
                if (text.length + length > TOKEN_LIMIT) tooLarge()
                text.append(chars, start, length)
            }
            else -> for (index in start until start + length) if (chars[index] !in " \t\n\r") invalid()
        }
    }

    override fun endElement(uri: String, localName: String, qName: String) {
        if (stack.removeAt(stack.lastIndex) != localName) invalid()
        when (localName) {
            "href" -> target(text.toString())
            "getetag" -> {
                if (tag != null) invalid()
                if (text.isNotEmpty()) missingAllowed = false
                tag = text.toString()
            }
            "getcontentlength" -> {
                if (size != null) invalid()
                if (text.isNotEmpty()) missingAllowed = false
                size = if (objectName == null) 0L else {
                    if (text.any { it !in '0'..'9' }) invalid()
                    text.toString().toLongOrNull() ?: invalid()
                }
            }
            "status" -> {
                val status = text.toString().trim().split(WHITESPACE, limit = 3)
                if (status.size < 2 || status[0] !in PROTOCOLS ||
                    status[1] != "200" && !(missingAllowed && status[1] == "404")) invalid()
            }
            "propstat" -> if (!statusSeen) invalid()
            "response" -> {
                val child = name ?: invalid()
                val directory = isFolder ?: invalid()
                val objectId = objectName
                when {
                    child.isEmpty() -> {
                        if (rootSeen || !directory) invalid()
                        rootSeen = true
                    }
                    objectId != null -> {
                        if (directory) invalid()
                        accept(objectId, size ?: invalid(), tag ?: invalid())
                    }
                    directory && (child == LOCKBOX_HEAD || child == PROBE) -> invalid()
                }
            }
        }
        text.setLength(0)
    }

    override fun endDocument() {
        if (!rootSeen || stack.isNotEmpty()) invalid()
    }

    // Only inspect raw paths. Resolving a server-provided URL can normalize traversal or switch origin.
    private fun target(href: String) {
        val path = href.removePrefix(origin)
        if (path.isEmpty() || !path.startsWith(base)) invalid()
        val suffix = path.substring(base.length)
        if (suffix == "" || suffix == "/") {
            name = ""
            return
        }
        if (!suffix.startsWith('/')) invalid()
        val child = suffix.substring(1).removeSuffix("/")
        if (child.isEmpty() || child == "." || child == ".." ||
            child.any { it !in '0'..'9' && it !in 'a'..'z' && it !in 'A'..'Z' && it !in "-._~!$&'()*+,;=:@" }) invalid()
        name = child
        if (child.length == 64 && child.all { it in '0'..'9' || it in 'a'..'f' }) objectName = child
        if (suffix.endsWith('/') && (objectName != null || child == LOCKBOX_HEAD || child == PROBE)) invalid()
    }

    private companion object {
        const val PROBE = ".llb-conditions"
        val PROTOCOLS = setOf("HTTP/1.0", "HTTP/1.1", "HTTP/2", "HTTP/2.0")
        val WHITESPACE = Regex("[ \\t\\r\\n]+")
    }
}
