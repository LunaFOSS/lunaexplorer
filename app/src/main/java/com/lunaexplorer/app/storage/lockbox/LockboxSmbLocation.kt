package com.lunaexplorer.app.storage.lockbox

import java.io.ByteArrayOutputStream
import java.net.URI
import okhttp3.HttpUrl

internal class LockboxSmbLocation private constructor(
    val host: String,
    val port: Int,
    val share: String,
    val folder: String,
    val url: String,
) {
    fun path(name: String): String = if (folder.isEmpty()) name else "$folder\\$name"

    companion object {
        fun parse(endpoint: String): LockboxSmbLocation = try {
            require(endpoint.encodeToByteArray(throwOnInvalidSequence = true).size <= 8192)
            require(endpoint.none { it.isISOControl() || it in "?#\\" })
            val url = URI(endpoint.replace(" ", "%20"))
            require(url.scheme == "smb" && url.rawUserInfo == null && url.rawAuthority != null &&
                !url.rawAuthority.endsWith(':') && '%' !in url.rawAuthority)
            val rawHost = requireNotNull(url.host).removeSurrounding("[", "]")
            val host = HttpUrl.Builder().scheme("https").host(rawHost).build().host
            if (':' !in host) {
                require(host.length <= 253 && host.equals(rawHost, ignoreCase = true))
                val labels = host.split('.')
                require(labels.all { it.length in 1..63 && !it.startsWith('-') && !it.endsWith('-') &&
                    it.all { c -> c in 'a'..'z' || c in '0'..'9' || c == '-' } })
                if (labels.last().all(Char::isDigit) || labels.last().matches(Regex("0x[0-9a-f]*"))) {
                    require(labels.size == 4 && labels.all { it.toIntOrNull()?.let { n -> n in 0..255 && n.toString() == it } == true })
                }
            }
            val port = if (url.port == -1) 445 else url.port
            require(port in 1..65535)
            val parts = url.rawPath.removePrefix("/").removeSuffix("/").split('/').map(::decode)
            require(!parts.first().equals("IPC$", true))
            val path = HttpUrl.Builder().scheme("https").host(host)
            parts.forEach { path.addPathSegment(it) }
            val address = if (':' in host) "[$host]" else host
            val canonical = "smb://" + address + (if (port == 445) "" else ":$port") +
                path.addPathSegment("").build().encodedPath
            require(canonical.length <= 8192)
            LockboxSmbLocation(host, port, parts.first(), parts.drop(1).joinToString("\\"), canonical)
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid SMB vault URL")
        }

        private fun decode(raw: String): String {
            val bytes = raw.encodeToByteArray(throwOnInvalidSequence = true)
            val decoded = ByteArrayOutputStream(bytes.size)
            var cursor = 0
            while (cursor < bytes.size) {
                val next = bytes[cursor++].toInt()
                if (next == '%'.code) {
                    val high = bytes[cursor++].toInt().toChar().digitToInt(16)
                    val low = bytes[cursor++].toInt().toChar().digitToInt(16)
                    decoded.write(high * 16 + low)
                } else decoded.write(next)
            }
            val value = decoded.toByteArray().decodeToString(throwOnInvalidSequence = true)
            require(validName(value) && !value.endsWith('.') && !value.startsWith("@GMT-", true))
            return value
        }

        private fun validName(name: String) = name.length in 1..255 && name == name.trim() &&
            name.none { it.isISOControl() || it in "/\\:*?\"<>|" }

        fun validAccount(name: String): Boolean {
            val parts = name.split('\\')
            return parts.size in 1..2 && parts.all { validName(it) && '@' !in it && ';' !in it }
        }
    }
}
