package com.lunaexplorer.app.ui

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.lunaexplorer.app.storage.lockbox.MemoryLockboxStore
import com.lunaexplorer.app.storage.lockbox.NativeLockbox
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class LockboxQueryTest {
    @Test fun `folder and name filters quote operators and keep modified labels literal`() {
        assumeTrue(System.getProperty("os.name") == "Linux")
        val folder = "Photos) OR (Travel"
        val name = "a \"cat\".jpg"
        val limits = LockboxLimits(folder = folder, name = name)
        val query = lockboxExpression("ext:jpg OR ext:pdf", mapOf("modified:today" to LockboxMatch.ALL), limits)
        NativeLockbox(MemoryLockboxStore()).use { vault ->
            vault.open("test-password".encodeToByteArray(), true)
            fun add(path: String, tag: String = "modified:today") =
                vault.add(path, 0, byteArrayOf().inputStream(), listOf(tag))
            add("$folder/x/$name")
            add("$folder/other.jpg")
            add("$folder/$name", "other")
            add("Photos/$name")
            assertEquals(listOf("$folder/x/$name"), vault.search(query).map { it.path })
            assertEquals(listOf("$folder/x/$name"), vault.search(lockboxExpression(
                """folder="Photos) OR (Travel" name="a \"cat\".jpg"""",
                mapOf("modified:today" to LockboxMatch.ALL), LockboxLimits())).map { it.path })
        }
    }

    @Test fun `query completion and visual filters respect quoted fields and UTC date boundaries`() {
        for (word in listOf("folder=\"cats or dogs", "name=\"foo (", "ext=\"snow", "modified:>=2025")) {
            assertNull(lockboxCompletion(TextFieldValue(word, TextRange(word.length))))
        }
        assertTrue(LockboxLimits(from = "2024-02-29", through = "2024-02-29").valid())
        assertFalse(LockboxLimits(from = "2025-02-29").valid())
        assertFalse(LockboxLimits(from = "2025-05-04", through = "2025-05-01").valid())
        assertFalse(LockboxLimits(folder = "Trips/../Cats").valid())
        assertFalse(LockboxLimits(folder = "Trips/HEAD.LLB").valid())
        assertFalse(LockboxLimits(name = "Trips/Cats").valid())
        assertTrue(LockboxLimits(folder = "Trips/ Cats ", name = " 猫 ").valid())
        val tag = "雪".repeat(1365) + "a"
        assertEquals(listOf(tag), lockboxTagList(tag))
        assertThrows(IllegalArgumentException::class.java) { lockboxTagList(tag + "a") }
    }

    @Test fun `literal labels in filters and raw queries cannot change the search operators`() {
        assumeTrue(System.getProperty("os.name") == "Linux")
        val label = """a") OR (b\c"""
        val tags = linkedMapOf(label to LockboxMatch.ALL, "blue sky" to LockboxMatch.ANY,
            "series_(雪)" to LockboxMatch.ANY, "-night" to LockboxMatch.NOT)
        val query = lockboxExpression("""tag=":)" OR tag="a(\"b"""", tags, LockboxLimits(extensions = "jpg"))
        NativeLockbox(MemoryLockboxStore()).use { vault ->
            vault.open("test-password".encodeToByteArray(), true)
            fun add(name: String, vararg tags: String) = vault.add(name, 0, byteArrayOf().inputStream(), tags.toList())
            add("a.jpg", ":)", label, "blue sky")
            add("b.jpg", "a(\"b", label, "series_(雪)")
            add("wrong.png", ":)", label, "blue sky")
            add("missing.jpg", ":)", "blue sky")
            add("separate.jpg", ":)", label, "blue", "sky")
            add("excluded.jpg", ":)", label, "blue sky", "-night")
            assertEquals(listOf("a.jpg", "b.jpg"), vault.search(query).map { it.path })
        }
    }

    @Test fun `tag input preserves significant spaces and old spellings and rejects malformed quotes`() {
        val typed = """winter tag=" blue sky " example_(series) tag="a\"b\\c" "quoted" a\b : )"""
        assertEquals(listOf("winter", " blue sky ", "example_(series)", "a\"b\\c", "\"quoted\"", "a\\b", ":", ")"),
            lockboxTagList(typed))
        assertNotEquals(lockboxTagLabel(" blue sky "), lockboxTagLabel("blue sky"))
        assertNotEquals(lockboxTagLabel(" blue sky "), lockboxTagLabel("\" blue sky \""))
        for (bad in listOf("tag=\"\"", "tag=\"unfinished", "tag=\"a\"b", "tag=\"b\\q\"", "tag=\"c\n\"", "a\u001cb")) {
            assertThrows(IllegalArgumentException::class.java) { lockboxTagList(bad) }
        }
        val filters = mapOf("blue sky" to LockboxMatch.ALL)
        for (bad in listOf("tag=\"unterminated", """tag="a\") OR (b""", """tag="a)") | (b""")) {
            assertThrows(IllegalArgumentException::class.java) { lockboxExpression(bad, filters, LockboxLimits()) }
        }
    }

    @Test fun `comma separated tags retain internal spaces and ignore padding and empty fields`() {
        val comma = LockboxTagSeparator.COMMA
        assertEquals(listOf("tag_a", "tag_b", "tag_c"), lockboxTagList("tag_a, tag_b, tag_c", comma))
        assertEquals(listOf("tag a", "tag  b", "tag c"), lockboxTagList(" , tag a,tag  b ,,\n tag c, ", comma))
        assertEquals(listOf("cat,fox", "blue", "sky"), lockboxTagList("cat,fox blue sky"))
        assertEquals(listOf("cat", "fox blue sky"), lockboxTagList("cat,fox blue sky", comma))
        assertEquals(listOf(" blue, sky ", "a\"b\\c", "夜"),
            lockboxTagList("""tag=" blue, sky " , tag="a\"b\\c",夜""", comma))
        assertTrue(lockboxTagList("  ", comma).isEmpty())
        for (bad in listOf(", , ", "cat,tag=\"\"", "tag=\"x\" y", "tag=\"x", "tag=\"x\\q\"", "tag\nname",
            "cat," + "雪".repeat(1366))) {
            assertThrows(IllegalArgumentException::class.java) { lockboxTagList(bad, comma) }
        }
    }

    @Test fun `comma completion replaces the current phrase and quotes literal commas`() {
        val comma = LockboxTagSeparator.COMMA
        fun completion(input: String, cursor: Int = input.length) =
            lockboxCompletion(TextFieldValue(input, TextRange(cursor)), query = false, separator = comma)
        val input = "cat, blue stone, night sky"
        val current = requireNotNull(completion(input, "cat, blue s".length))
        assertEquals("blue s", current.prefix)
        val replaced = current.complete(input, "blue sky")
        assertEquals("cat, blue sky, night sky", replaced.text)
        assertEquals("cat, blue sky".length, replaced.selection.start)
        val partial = """cat, tag="blue, s"""
        val quoted = requireNotNull(completion(partial))
        assertEquals("blue, s", quoted.prefix)
        val completed = quoted.complete(partial, "blue, sky")
        assertEquals("""cat, tag="blue, sky", """, completed.text)
        assertEquals(listOf("cat", "blue, sky"), lockboxTagList(completed.text, comma))
        assertNull(completion(completed.text))
        val query = TextFieldValue("cat,fox", TextRange(7))
        assertEquals("cat,fox", lockboxCompletion(query)?.prefix)
    }

    @Test fun `completion understands escaped quotes and spaces and preserves surrounding operators`() {
        val prefix = """-(tag="a\"b l"""
        val field = TextFieldValue("""$prefix) | rest" | snow)""", TextRange(prefix.length))
        val completion = requireNotNull(lockboxCompletion(field))
        assertEquals("a\"b l", completion.prefix)
        assertEquals("""-(tag="a\"b \\ (blue)" | snow)""", completion.complete(field.text, "a\"b \\ (blue)").text)
        val input = """cat tag="blue s"""
        val editor = TextFieldValue(input, TextRange(input.length))
        val edit = requireNotNull(lockboxCompletion(editor, query = false))
        assertEquals("blue s", edit.prefix)
        assertEquals(listOf("cat", "blue sky"), lockboxTagList(edit.complete(input, "blue sky").text))
        val bare = TextFieldValue("-ser", TextRange(4))
        assertEquals("""-tag="series_(雪)" """, requireNotNull(lockboxCompletion(bare)).complete(bare.text, "series_(雪)").text)
    }

    @Test fun `typed alternatives are intersected with every visual group and reserved names stay literal`() {
        assumeTrue(System.getProperty("os.name") == "Linux")
        val tags = linkedMapOf("AND" to LockboxMatch.ALL, "OR" to LockboxMatch.ANY, "ext:pdf" to LockboxMatch.ANY,
            "tag:private" to LockboxMatch.NOT)
        val bounds = LockboxLimits(".jpg, png", "1KB", "1KiB")
        val query = lockboxExpression("winter OR spring", tags, bounds)
        NativeLockbox(MemoryLockboxStore()).use { vault ->
            vault.open("test-password".encodeToByteArray(), true)
            fun add(name: String, season: String, vararg extra: String, size: Int = 1000) {
                vault.add(name, size.toLong(), ByteArray(size).inputStream(), listOf(season) + extra)
            }
            add("a.JPG", "winter", "AND", "OR")
            add("b.png", "spring", "AND", "ext:pdf", size = 1024)
            add("excluded.jpg", "winter", "AND", "OR", "tag:private")
            add("small.png", "winter", "AND", "ext:pdf", size = 999)
            add("wrong.pdf", "spring", "AND", "OR")
            add("missing.jpg", "winter", "AND")
            assertEquals(listOf("a.JPG", "b.png"), vault.search(query).map { it.path })
        }
    }

    @Test fun `partial expressions and filter values cannot escape their groups`() {
        val limits = LockboxLimits(extensions = "jpg")
        assertThrows(IllegalArgumentException::class.java) { lockboxExpression("snow) OR (sand", emptyMap(), limits) }
        assertFalse(LockboxLimits(extensions = "jpg)|(-pdf").valid())
        assertFalse(LockboxLimits(minSize = "1KiB", maxSize = "1KB").valid())
        assertFalse(LockboxLimits(minSize = "1.1MiB").valid())
        assertFalse(LockboxLimits(maxSize = "18446744073709551616").valid())
        assertFalse(LockboxLimits(minTags = "2", maxTags = "1").valid())
        assertFalse(LockboxLimits(maxTags = "65536").valid())
        assertTrue(LockboxLimits(minSize = "0", maxSize = "1tib", minTags = "0", maxTags = "0").valid())
    }

    @Test fun `completion replaces the current token and keeps operators and neighbors`() {
        fun complete(query: String, caret: Int, tag: String): String {
            val field = TextFieldValue(query, TextRange(caret))
            return requireNotNull(lockboxCompletion(field)).complete(query, tag).text
        }
        assertEquals("-(tag:OR|spring) cat", complete("-(Olive|spring) cat", 3, "OR"))
        assertEquals("cat -tag:ext:pdf ", complete("cat -ext", 8, "ext:pdf"))
        val editor = TextFieldValue("cat ext", TextRange(7))
        assertEquals("cat ext:pdf ", requireNotNull(lockboxCompletion(editor, query = false)).complete(editor.text, "ext:pdf").text)
        assertEquals(listOf("art:猫", "artist", "ART"), lockboxSuggestions(
            mapOf("ART" to 38, "art:猫" to 4, "artist" to 1, "heart" to 99), "art"))
    }
}
