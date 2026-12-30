package com.lunaexplorer.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.NorthWest
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

private val examples = listOf(
    "snow night" to "Require both tags. You can also write snow AND night.",
    "snow OR ice" to "Match either tag. The | operator also means OR.",
    "snow -night" to "Exclude files tagged night.",
    "(snow | ice) -night" to "Group alternatives. AND takes priority over OR.",
    "-(draft OR archived)" to "Exclude a whole group.",
    "artist:lee rating:safe" to "Namespaces are part of the exact tag. Choose your own.",
    "ext:jpg | ext:png" to "Match the final extension, ignoring ASCII case. Omit the dot.",
    "folder=\"Family trips/2025\"" to "Include this vault folder and its subfolders.",
    "name=\"Snow day.jpg\"" to "Match this exact filename in any folder.",
    "modified:>=2025-01-01 modified:<2026-01-01" to "Compare UTC dates. Files without a recorded date do not match.",
    "size:>=2MiB size:<10MB" to "Compare sizes with =, <, <=, > or >=. Use whole numbers in bytes, KB–TB or KiB–TiB.",
    "size:0" to "Match an exact number of bytes.",
    "tag:OR tag:ext:pdf" to "Use tag: for literal AND, OR or tags beginning with ext:, size:, modified: or tag:.",
    "tag=\"series_(雪)\" -tag=\"blue sky\"" to "Match exact labels with spaces or punctuation. Spaces inside quotes count.",
    "tag=\"a\\\"b\\\\c\"" to "Use \\\" for a quote and \\\\ for a backslash inside a quoted label.",
)

@Composable
internal fun ColumnScope.LockboxSyntax(back: () -> Unit, tryQuery: (String) -> Unit) {
    ToolBar("Search syntax", back)
    FastLazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(start = 16.dp, end = 24.dp, bottom = 24.dp)) {
        item {
            Text("Tags are exact and case-sensitive. Leave the query empty to browse all files in this vault.")
            SettingsSectionHeading("Browse tags")
            Text("All requires every selected tag. Any requires at least one of its tags. Not excludes each selected tag. Tap a choice again to remove it.")
            Spacer(Modifier.height(8.dp))
            Text("In results counts tags on matching files. Filters narrow the whole query by type, size, tag count, folder, name or date.")
            SettingsSectionHeading("Examples")
            Text("Tap an example to replace the current query and filters.", style = MaterialTheme.typography.bodySmall)
        }
        items(examples) { (query, note) ->
            Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Use example") { tryQuery(query) }.padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(query, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.primary)
                    Text(note, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium)
                }
                Icon(Icons.Outlined.NorthWest, null, Modifier.padding(start = 12.dp))
            }
            HorizontalDivider()
        }
        item {
            SettingsSectionHeading("Limits")
            Text("Up to 64 KiB, 256 tokens and 16 levels of parentheses, including filters. Each tag can use up to 4,096 UTF-8 bytes.")
        }
    }
}
