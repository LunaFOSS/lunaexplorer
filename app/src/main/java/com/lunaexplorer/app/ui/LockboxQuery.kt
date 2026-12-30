package com.lunaexplorer.app.ui

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.lunaexplorer.core.Entry
import java.time.LocalDate
import java.time.format.DateTimeParseException

internal enum class LockboxMatch(val label: String) { ALL("Require"), ANY("Any"), NOT("Exclude") }

internal enum class LockboxOrder(val label: String) {
    PATH("Path"), NAME("Name"), NEWEST("Newest first"), OLDEST("Oldest first"),
    LARGEST("Largest first"), SMALLEST("Smallest first");

    fun sort(files: List<Pair<String, Entry>>): List<Pair<String, Entry>> = when (this) {
        PATH -> files
        NAME -> files.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.second.name })
        NEWEST -> files.sortedWith(compareBy(nullsLast(reverseOrder<Long>())) { it.second.modified })
        OLDEST -> files.sortedWith(compareBy(nullsLast(naturalOrder<Long>())) { it.second.modified })
        LARGEST -> files.sortedByDescending { it.second.size }
        SMALLEST -> files.sortedBy { it.second.size }
    }
}

private val extensionSeparator = Regex("[,\\s]+")
private val sizeValue = Regex("([0-9]+)([kmgt]i?b|b)?", RegexOption.IGNORE_CASE)
private val multiplier = mapOf(
    "" to 1L, "b" to 1L, "kb" to 1_000L, "mb" to 1_000_000L, "gb" to 1_000_000_000L, "tb" to 1_000_000_000_000L,
    "kib" to (1L shl 10), "mib" to (1L shl 20), "gib" to (1L shl 30), "tib" to (1L shl 40),
)

private fun sizeInBytes(value: String): ULong? {
    val match = sizeValue.matchEntire(value) ?: return null
    val scale = multiplier[match.groupValues[2].lowercase()]?.toULong() ?: return null
    val amount = match.groupValues[1].toULongOrNull() ?: return null
    return if (amount <= ULong.MAX_VALUE / scale) amount * scale else null
}

internal fun validLockboxPath(path: String): Boolean {
    if (path.length > 16384 || path.encodeToByteArray().size > 16384 || path.any(Char::isISOControl)) return false
    return path.splitToSequence('/').all {
        it.isNotEmpty() && it != "." && it != ".." && !it.equals("head.llb", ignoreCase = true) &&
            it.encodeToByteArray().size <= 1024
    }
}

private fun validDate(date: String): Boolean {
    if (date.isEmpty()) return true
    if (date.length != 10) return false
    return try {
        LocalDate.parse(date)
        true
    } catch (_: DateTimeParseException) {
        false
    }
}

internal data class LockboxLimits(
    val extensions: String = "",
    val minSize: String = "",
    val maxSize: String = "",
    val minTags: String = "",
    val maxTags: String = "",
    val name: String = "",
    val folder: String = "",
    val from: String = "",
    val through: String = "",
) {
    private fun suffixes() = extensions.split(extensionSeparator).filter { it.isNotEmpty() }
        .map { it.removePrefix(".") }.distinct()

    fun valid(): Boolean {
        if (name.isNotEmpty() && ('/' in name || !validLockboxPath(name))) return false
        if (folder.isNotEmpty() && !validLockboxPath(folder)) return false
        if (!validDate(from) || !validDate(through) || through.isNotEmpty() && from > through) return false
        val suffixes = suffixes()
        if (extensions.isNotBlank() && suffixes.size !in 1..100) return false
        if (suffixes.any { ext -> ext.isEmpty() || ext.startsWith('-') || ext.encodeToByteArray().size > 1024 ||
                ext.any { it in ":.\\/()|<>=" || it.isWhitespace() || it.isISOControl() } }) return false
        val lower = if (minSize.isEmpty()) 0uL else sizeInBytes(minSize) ?: return false
        val upper = if (maxSize.isEmpty()) ULong.MAX_VALUE else sizeInBytes(maxSize) ?: return false
        if (lower > upper) return false
        fun count(value: String) = value.takeIf { it.all { c -> c in '0'..'9' } }?.toIntOrNull()
        val first = if (minTags.isEmpty()) 0 else count(minTags) ?: return false
        val last = if (maxTags.isEmpty()) 65535 else count(maxTags) ?: return false
        return first in 0..65535 && last in first..65535
    }

    fun predicates(): List<String> = buildList {
        val extensions = suffixes()
        if (extensions.isNotEmpty()) add(extensions.joinToString(" | ", "(", ")") { "ext:$it" })
        if (name.isNotEmpty()) add("name=" + name.quotedTag())
        if (folder.isNotEmpty()) add("folder=" + folder.quotedTag())
        if (from.isNotEmpty()) add("modified:>=$from")
        if (through.isNotEmpty()) add("modified:<=$through")
        if (minSize.isNotEmpty()) add("size:>=$minSize")
        if (maxSize.isNotEmpty()) add("size:<=$maxSize")
    }

    fun countLabel(): String? = when {
        minTags.isEmpty() && maxTags.isEmpty() -> null
        maxTags == "0" -> "Untagged"
        minTags == "1" && maxTags.isEmpty() -> "Tagged"
        maxTags.isEmpty() -> "Tags ≥ $minTags"
        minTags.isEmpty() -> "Tags ≤ $maxTags"
        else -> "Tags $minTags–$maxTags"
    }

    override fun toString() = "LockboxLimits"
}

internal enum class LockboxTagSeparator { SPACE, COMMA }

private const val QUOTED_TAG = "tag=\""
private val quotedFields = listOf("name=\"", "folder=\"", "ext=\"")

private fun String.quotedTag() = "\"" + replace("\\", "\\\\").replace("\"", "\\\"") + "\""

private fun String.needsTagQuotes() = firstOrNull()?.isWhitespace() == true ||
    lastOrNull()?.isWhitespace() == true || '"' in this || '\\' in this

internal fun lockboxTagLabel(tag: String) = if (tag.needsTagQuotes()) tag.quotedTag() else tag

internal fun lockboxLiteral(tag: String, query: Boolean = true) = when {
    tag.startsWith('-') || tag.startsWith(':') || tag.endsWith(':') || "::" in tag ||
        tag.any { it.isWhitespace() || it in "()|<>=\"" || it == '\\' } -> "tag=" + tag.quotedTag()
    query && (tag == "OR" || tag == "AND" || tag.startsWith("tag:") ||
        tag.startsWith("ext:") || tag.startsWith("size:") || tag.startsWith("modified:")) -> "tag:$tag"
    else -> tag
}

// Match Rust char::is_whitespace, including NEL but excluding the ASCII information separators.
private fun Char.tokenSpace() = this == '\u0085' || isWhitespace() && this !in '\u001c'..'\u001f'

// Only a field prefix at a token boundary opens a quoted literal.
private inline fun String.lockboxTokens(query: Boolean, typing: Boolean = false, commas: Boolean = false,
    visit: (Int, Int, Boolean) -> Unit) {
    var i = 0
    while (i < length) {
        val start = i
        if (this[i].tokenSpace() || commas && this[i] == ',') {
            i++
            continue
        }
        val quote = when {
            startsWith(QUOTED_TAG, start) -> QUOTED_TAG
            query -> quotedFields.firstOrNull { startsWith(it, start) }
            else -> null
        }
        when {
            quote != null -> {
                i += quote.length
                while (i < length && this[i] != '"') {
                    if (this[i] == '\\') {
                        if (!typing) require(i + 1 < length && this[i + 1] in "\"\\")
                        if (i + 1 < length) i++
                    }
                    i++
                }
                if (i < length) i++ else require(typing)
                if (commas) {
                    while (i < length && this[i].tokenSpace()) i++
                    if (!typing && i < length) require(this[i] == ',')
                } else if (!typing && i < length) require(this[i].tokenSpace() || query && this[i] in "()|")
            }
            commas -> while (i < length && this[i] != ',') i++
            query && this[i] in "()|-" -> i++
            else -> while (i < length && !this[i].tokenSpace() && !(query && this[i] in "()|")) i++
        }
        var end = i
        if (commas && !typing) while (end > start && this[end - 1].tokenSpace()) end--
        visit(start, end, quote != null)
    }
}

private fun String.tagText(start: Int, end: Int, quoted: Boolean): String {
    if (!quoted) return substring(start, end)
    return buildString {
        var i = start + QUOTED_TAG.length
        while (i < end && this@tagText[i] != '"') {
            if (this@tagText[i] == '\\' && i + 1 < end) i++
            append(this@tagText[i++])
        }
    }
}

internal fun lockboxTagList(input: String, separator: LockboxTagSeparator = LockboxTagSeparator.SPACE): List<String> = buildList {
    input.lockboxTokens(query = false, commas = separator == LockboxTagSeparator.COMMA) { start, end, quoted ->
        val tag = input.tagText(start, end, quoted)
        require(size < 65535 && tag.encodeToByteArray().size in 1..4096 && tag.none { it.isISOControl() })
        add(tag)
    }
    // A blank replacement clears tags. A paste containing only commas must not.
    require(isNotEmpty() || input.all { it.tokenSpace() })
}

internal fun lockboxExpression(raw: String, tags: Map<String, LockboxMatch>, limits: LockboxLimits): String {
    require(limits.valid())
    val terms = ArrayList<String>()
    val any = ArrayList<String>()
    for ((tag, mode) in tags) {
        val literal = lockboxLiteral(tag)
        when (mode) {
            LockboxMatch.ALL -> terms.add(literal)
            LockboxMatch.ANY -> any.add(literal)
            LockboxMatch.NOT -> terms.add("-$literal")
        }
    }
    if (any.isNotEmpty()) terms.add(any.joinToString(" | ", "(", ")"))
    terms.addAll(limits.predicates())
    if (terms.isEmpty()) return raw
    if (raw.isNotBlank()) {
        // The free-form expression must stay inside its own group, even with an unmatched closing parenthesis.
        var depth = 0
        raw.lockboxTokens(query = true) { start, _, _ ->
            when (raw[start]) {
                '(' -> depth++
                ')' -> require(--depth >= 0)
            }
        }
        require(depth == 0)
        terms.add(0, "($raw)")
    }
    return terms.joinToString(" ")
}

internal class LockboxCompletion(private val start: Int, private val end: Int, val prefix: String,
    private val query: Boolean, private val commas: Boolean) {
    fun complete(input: String, tag: String): TextFieldValue {
        val literal = when {
            !commas -> lockboxLiteral(tag, query)
            ',' in tag || tag.needsTagQuotes() -> "tag=" + tag.quotedTag()
            else -> tag
        }
        val replacement = literal + when {
            end < input.length -> ""
            commas -> ", "
            else -> " "
        }
        return TextFieldValue(input.replaceRange(start, end, replacement), TextRange(start + replacement.length))
    }
}

internal fun lockboxCompletion(input: TextFieldValue, query: Boolean = true,
    separator: LockboxTagSeparator = LockboxTagSeparator.SPACE): LockboxCompletion? {
    if (!input.selection.collapsed) return null
    val commas = !query && separator == LockboxTagSeparator.COMMA
    val text = input.text
    val cursor = input.selection.start
    text.lockboxTokens(query, typing = true, commas = commas) { start, end, quoted ->
        if (cursor <= start) return null
        if (cursor <= end) {
            if (query && text[start] in "()|-") return null
            if (query && quoted && !text.startsWith(QUOTED_TAG, start)) return null
            val word = text.tagText(start, cursor, quoted)
            if (query && !quoted && (word.startsWith("modified:") || word.startsWith("size:") || word.startsWith("ext:"))) return null
            val prefix = if (query && !quoted) word.removePrefix("tag:") else word
            return if (prefix.isEmpty()) null else LockboxCompletion(start, end, prefix, query, commas)
        }
    }
    return null
}

internal fun lockboxSuggestions(counts: Map<String, Int>, prefix: String): List<String> {
    if (prefix.isEmpty()) return emptyList()
    val best = mutableListOf<String>()
    val order = compareByDescending<String> { it.startsWith(prefix) }.thenByDescending { counts[it] }.thenBy { it }
    for (tag in counts.keys) {
        if (!tag.startsWith(prefix, ignoreCase = true)) continue
        val index = best.binarySearch(tag, order).inv()
        if (index in 0..7) {
            best.add(index, tag)
            if (best.size > 8) best.removeAt(8)
        }
    }
    return best
}
