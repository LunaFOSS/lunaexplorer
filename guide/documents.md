# Documents, code and data

[Luna Explorer](../README.md) · [User guide](../GUIDE.md) · [All chapters](../GUIDE.md#chapters) · [Find a task](../GUIDE.md#find-a-task)

[Opening files](#opening-files) · [PDF viewer and editor](#pdf-viewer-and-editor) · [Markdown and RTF](#markdown-and-rtf) · [EPUB and Office](#epub-and-office-documents)

[Text and code](#text-and-code-editors) · [JSON](#json-editor) · [SQLite](#sqlite-databases) · [Hex](#hex-viewer)

## Opening files

Tap a file to see the viewers Luna suggests and the installed apps that can open it. For example, a Markdown file can open as a formatted document or as editable source. If the choice you want is missing, try **All viewers**. Use **Open as** to try another file type when the extension is missing or misleading. Tap **Actual** to undo that choice. Changing the type here leaves the file’s contents and name alone.

<p align="center">
  <a href="../.github/images/open-file.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/open-file.png">
    <img src="../.github/images/open-file.png" width="32%" alt="Suggested Luna viewers for Field notes.md, including Markdown, text, code and hex"></picture></a>
  <a href="../.github/images/all-viewers.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/all-viewers.png">
    <img src="../.github/images/all-viewers.png" width="32%" alt="All viewers expanded to show additional ways to open Field notes.md"></picture></a>
  <a href="../.github/images/open-as.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/open-as.png">
    <img src="../.github/images/open-as.png" width="32%" alt="Open as with Markdown selected and alternative file types available"></picture></a>
</p>

- To keep a choice, check **Always for** before selecting the viewer or app. The label shows which extension the choice covers. For a file without an extension Luna uses its media type.
- To make a one-time exception, select a single file and choose **Open** from the selection actions. To forget a choice, open **Settings → Files and folders → Default apps** and tap **Reset** beside it. **Reset all** clears the list.
- [Settings → Open with Luna](android.md#choose-which-viewers-android-offers) controls the opposite direction. Choose which Luna viewers other apps can offer for their attachments. Choose **Save with Luna Explorer** in Android’s chooser to keep a file without opening it first.

Other built-in tools open [images and media](media.md), [archives](operations.md#archives), [app packages](android.md#inspect-or-install-a-downloaded-package) and [checksum manifests](operations.md#properties-and-checksums). If you want to look inside an EPUB package, try **All viewers → Archive browser**.

In a viewer, check **⋮** for actions such as **File info**, **Share** and **Rename** on the current file. You can [rearrange the file viewer menu](settings.md#explorer-actions) separately from the browser’s selection menu. The available commands depend on the file type, storage permissions and whether an edit is in progress. In an [encrypted vault](vaults.md#file-vaults), Luna keeps the list to internal viewers that can work within the vault’s protections. The book and Office reader, database viewer and archive browser are unavailable there. [Sharing a decrypted copy](vaults.md#sharing-vault-files) requires separate approval.

## PDF viewer and editor

[Find text](#find-and-copy-text) · [Editor](#open-the-editor) · [Annotations](#annotate-and-review-a-pdf) · [Text and redaction](#correct-text-or-redact-a-region) · [Forms and signatures](#fill-and-sign-forms) · [Pages and merging](#organize-pages-and-merge-pdfs) · [Bookmarks](#bookmarks-and-document-properties) · [Saving](#save-a-pdf) · [OCR](#searchable-pdfs-and-ocr)

Open a PDF and tap the page counter to jump to a page. Pinch or use the zoom buttons to inspect details. In **PDF settings**, choose **Horizontal** or **Vertical**, then **Single page** or **Continuous**. For a long report, try **Vertical** and **Continuous**.

- With **Tap to turn pages** on, tap the left third of the page to go back and the right third to go forward in horizontal mode. In vertical mode use the top and bottom thirds.
- With **Swipe to turn pages** on, swipe left or up to advance in the corresponding direction. In **Single page**, zoom back out before swiping to turn. While zoomed in, a drag pans across that page. You can turn taps and swipes off separately.
- Set **Full screen** and tap **Remember** to keep that choice for the next document. **Exit full screen** brings the controls back. The same defaults are available in **Settings → PDF viewer**.

### Find and copy text

- **Find** highlights matches in the document’s text layer. Use the arrows to step through results. This requires Android 15 or later, or Android 12–14 with SDK Extension 13 or later.
- On Android 15 or later, long-press selectable text, adjust the handles and choose **Copy**. **Select page** extends the selection. For a whole page, open **Page text**, review the extracted text and tap **Copy page** where available. For a scan with no text layer, try [OCR](#searchable-pdfs-and-ocr).

### Open the editor

Choose **Edit PDF** to work on the current page. If the regular reader cannot open a password-protected PDF, try **Edit PDF** and enter the password when prompted. The document’s permissions control which tools you can use. Digitally signed PDFs, XFA forms and files that required repair open read-only in the editor. Outside a vault, the viewer and editor accept PDFs up to 1 GiB. Inside a vault, PDF viewing requires Android 11 or later and supports up to 256 MiB in memory. The editing limit there is 64 MiB.

### Annotate and review a PDF

<p align="center">
  <a href="../.github/images/pdf-highlight.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/pdf-highlight.png">
    <img src="../.github/images/pdf-highlight.png" width="32%" alt="The PDF editor with a line highlighted in a field journal below a lighthouse illustration"></picture></a>
  <a href="../.github/images/pdf-tools.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/pdf-tools.png">
    <img src="../.github/images/pdf-tools.png" width="32%" alt="PDF annotation tools for drawing, highlighting, redacting, adding notes and signing"></picture></a>
  <a href="../.github/images/pdf-organize.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/pdf-organize.png">
    <img src="../.github/images/pdf-organize.png" width="32%" alt="Pages 2 and 4 selected for page operations in an eight-page PDF"></picture></a>
</p>

1. Open **Annotate → Tools**. Use **Ink** for freehand notes, **Arrow** to point at a detail, or choose a note, text box, line, rectangle or ellipse. Tap the color swatch to choose a shade or enter a hex or RGB value. Adjust the stroke or text size where available.
2. To highlight, underline, strike out or add a squiggly line, choose **Text** to select words or **Box** to draw a region. A box is useful when the page is a scan. **Full screen** hides the panels and keeps the current tool active.
3. Choose **Move marks** and tap a mark to select it. Drag it into place. Under **Mark actions**, edit its text or comment, change color or opacity, duplicate a draft or delete an unlocked mark. The available actions depend on the mark. Switch back to **Hand** to pan the page.
4. To move a caption and arrow together, turn on **Select multiple**, select both on the same page and choose **Group marks**. Selecting a group includes all its members. **Lock marks** keeps them in place. Use **Unlock marks** or **Ungroup marks** before further changes. Editable annotations retain Luna’s groups and locks when saved. Use **Undo** and **Redo** as you work.
5. Open **More → Comments** to find marks already in the PDF and ones you added. Jump to a mark to check its position on the page.

### Correct text or redact a region

For a short correction, choose **Edit text**, touch and hold selectable text and adjust the handles. Select up to 64 adjacent horizontal lines in one column. Tap **Replace text**, enter the correction and tap **Apply**. To remove the words, use **Clear text** before applying. **Clear selection** cancels the selection without editing.

Luna fits supported Western text into those lines as searchable page content. A replacement can contain up to 4,000 characters. If it exceeds the available space, shorten it or select more lines. On a scan that only contains an image, use a text box to add a note or mark a region for redaction.

To remove content from a saved copy, choose **Redact** in the annotation tools. Select text or mark a box over the area. A drawn rectangle can cover text while leaving it available for selection. Review every marked region, choose **Save PDF → Save a copy** and confirm **Apply and save**. If a form field or annotation overlaps the region, Luna may ask you to remove the mark or flatten a copy first.

Reopen the saved file and check the affected pages before sharing. Review comments, bookmarks and document metadata separately. Saving under a different name leaves the original file intact.

### Fill and sign forms

Choose **Forms** when available. Tap a highlighted field or open the field list to find one on another page. Luna supports AcroForm text fields, checkboxes, radio buttons and choices. For dates, use the calendar or **Today**.

For a flat form, place a **Text box** or **Check mark** on the page. For a handwritten signature, choose **Signature**, draw on the pad, tap **Use signature** and tap the page to place it. This adds a visible mark. It does not digitally sign the PDF.

### Organize pages and merge PDFs

In **Pages**, drag a page to reorder it. Use **Select** for individual pages, a range, odd or even pages, or all pages. Rotate the selection, move it to a numbered position, delete it or choose **Extract selected pages** to save those pages separately. Insert a blank page matching the current size, A4 or Letter, then annotate it in the same editor.

To combine documents, return to the file list, select at least two PDFs and choose **More → Merge PDFs**. Move the files up or down into reading order and tap **Save as…**. Merging flattens visible annotations and form fields and omits links and bookmarks. Keep the separate originals if you need those features.

### Bookmarks and document properties

In the editor, open **More → Document → Bookmarks** to add a destination by page number or use the current page. Add nested bookmarks for subsections, rename them, change their destinations or rearrange them. Removing a parent also removes its nested bookmarks.

Under **Document info**, review or edit standard metadata. **Remove embedded XMP** removes the XMP record. **Clear document metadata** clears both the standard information and embedded XMP when you save.

### Save a PDF

When another app opens an attachment in Luna, **⋮ → Save as…** lets you choose a folder and filename. For example, a PDF called `attachment.tmp` gets the suggested name `attachment.pdf`. After confirmation Luna keeps a private copy while the save is queued or waiting on a name conflict. It removes the temporary copy when the operation finishes or is cancelled.

In the editor, tap **Save PDF** and choose how you want to keep the result.

| Choice | When to use it |
| --- | --- |
| **Save a copy** | Keep the original and continue working with editable annotations and form fields in the copy. |
| **Save to original** | Replace the current PDF when storage supports it. Confirm after reviewing the changes. |
| **Save flattened copy** | Make annotations and form fields part of the page content. Keep an editable copy for later corrections. |

Select **[Verify (SHA-256)](operations.md#transfer-verification)** when confirming the save to check the written file. Back returns from a tool to the page and prompts before discarding unsaved edits.

### Searchable PDFs and OCR

1. If you have edits to include, save them and reopen the edited PDF first.
2. Open **Edit PDF → More → OCR**. Choose the page and tap **Recognize page** to read the result. Use **Copy text** where the document permits it.
3. Choose **Save searchable copy** for the whole document. Luna adds an invisible text layer to image-only pages and preserves their visible content. Check a few names and numbers in the result. Recognition uses a bundled English model on your device.

[Back to the viewer list](#documents-code-and-data)

## Books and documents

### Markdown and RTF

Open a `.md` file in **Markdown viewer** to read headings, tables and code in context. For a wide table, zoom and pan to the columns you want. **Edit source** opens the Markdown in the code editor. Save it and reopen the formatted view to check the result. Use **RTF viewer** for formatted rich text. To inspect the raw markup in either format, open the file in **Text editor**. Both formatted readers have a **Text size** menu and accept files up to 8 MiB.

### EPUB and Office documents

Choose **Book and document viewer** for EPUB, DOCX and PPTX. Use the arrows to move between sections, or tap the section counter or **Contents** to jump. Adjust **Text size** for reading. Follow internal links by tapping them. Touch and hold text and adjust the selection to copy a passage where available.

If an EPUB chapter refers to images or other resources on the web, review the addresses before loading them. **Keep offline** uses only the packaged content. To fetch a resource, select its address and tap **Load selected**. New addresses reached through redirects or nested content require their own approval. Revisit the choices under **External content**. Approval ends when you close the book.

<p align="center">
  <a href="../.github/images/pptx-contents.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/pptx-contents.png">
    <img src="../.github/images/pptx-contents.png" width="42%" alt="Contents of a PowerPoint preview with eight slide titles to jump to"></picture></a>
  <a href="../.github/images/epub-privacy.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/epub-privacy.png">
    <img src="../.github/images/epub-privacy.png" width="42%" alt="An EPUB requests three web resources, with two selected and a Keep offline option"></picture></a>
</p>

The reader accepts books and Office documents up to 256 MiB. Word and PowerPoint files open as reading previews. Check the original in an Office app if exact layout matters or you need to edit it. Legacy DOC and PPT files, password-protected Office documents and DRM-protected EPUBs require another app.

## Text and data

### Text and code editors

<p align="center">
  <a href="../.github/images/code-editor.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/code-editor.png">
    <img src="../.github/images/code-editor.png" width="32%" alt="Kotlin source in the code editor with Tokyo Night syntax highlighting"></picture></a>
  <a href="../.github/images/code-search.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/code-search.png">
    <img src="../.github/images/code-search.png" width="32%" alt="Kotlin search results with match case and regular expression controls"></picture></a>
  <a href="../.github/images/text-search.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/text-search.png">
    <img src="../.github/images/text-search.png" width="32%" alt="A highlighted search result in a plain text field journal"></picture></a>
</p>

To start from scratch, choose **Folder actions → New file** in a writable folder. Include an extension such as `.txt`, `.md` or `.py` in the name. Open the file with **Text editor** for plain text or **Code editor** for syntax highlighting. Tap **Language** to correct the detected language and **Colors** to choose a color scheme. For example, select **Shell** for a script without an extension. Choose **Plain text** if you want to disable highlighting for the current file. Use **Wrap** for long paragraphs or **No wrap** to keep each line of code on one row.

Tap the magnifier, enter a phrase and use the arrows to move between matches. Enable **Match case** to distinguish `Port` from `port`, or enable **Regex** and try `[0-9]{4}-[0-9]{2}-[0-9]{2}` to find dates in a log. A regular expression runs on one line at a time. Narrow the query if you reach 10,000 matches. Back closes Find first. Tap **Save** to write your changes. If you leave with unsaved edits, you can save, discard or cancel.

Both editors read and save UTF-8. If a file uses another encoding and characters look garbled, close it without saving. The editors open files up to 8 MiB. Use the [hex viewer](#hex-viewer) to check raw bytes when a file looks corrupt. Text over 262,144 characters or with a line longer than 20,000 characters opens read-only. Highlighting turns off above 65,536 characters. Decoded Android manifests and compiled XML are also read-only.

### JSON editor

<p align="center">
  <a href="../.github/images/json-tree.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/json-tree.png">
    <img src="../.github/images/json-tree.png" width="42%" alt="A JSON document with collapsible nodes, nested camera data and individual field controls"></picture></a>
  <a href="../.github/images/json-inspector.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/json-inspector.png">
    <img src="../.github/images/json-inspector.png" width="42%" alt="A syntax-highlighted JSON object with actions for the value, pointer and subtree"></picture></a>
</p>

Open a JSON file with **JSON editor** to validate it and browse the tree. If you prefer to read the whole file, use **⋮ → Code view** or **Text view**. Save any source edits, then choose **⋮ → Tree view** to come back. Files above the text editors’ size limit can still open in the tree.

If invalid syntax prevents the tree from opening, switch to **Code view** where available, correct the source and save before trying **Tree view** again. If a JSON error reports a byte number, subtract one to get its [hex viewer](#hex-viewer) offset. For example, byte 43 is decimal offset 42. An error at the end of the file can mean a missing closing quote or bracket.

Try following one camera setting through the example above.

1. Tap the arrow beside `camera`, then `profiles`. The count beside each object or array tells you how many children it has.
2. Long-press `profiles` or tap its info icon. **Expand subtree** opens everything below this branch. **Collapse subtree** folds it back up. For the entire document, use **⋮ → Expand all** or **Collapse all**.
3. Tap the magnifier and search for `kelvin`. **Find keys and values** ignores case and looks inside collapsed branches too. Choose a match to reveal it in the tree. Move between pages of up to 100 matches with the arrows.
4. To return to the first profile’s color temperature directly, use **⋮ → Go to pointer** and enter `/camera/profiles/0/kelvin`. Array positions start at zero. In a key, write `~1` for a slash and `~0` for a tilde. **Copy pointer** in the inspector saves you typing the path.

Inspect a value to read its highlighted JSON or use **Copy value**. Change the highlighting with **⋮ → Code colors**.

To edit, tap the pencil on the row or choose **Edit value** in the inspector. Enter a complete JSON value. For example, `4000` is a number and `"4000"` is a string. You can replace an entire object or array this way. To rename a key in a small object, edit the containing object and keep the other fields intact. Choose [verification](operations.md#transfer-verification) if you want to check the result. **Save** updates the source file and reopens the tree at the edited value. If the source changed since you opened it, reopen it and review the newer version.

**Pretty-print copy** adds indentation. **Minify copy** removes unnecessary whitespace. Both ask where to save the new file.

The tree reads the document to validate and index it, then loads rows as you browse. The file must be under 2 GiB, with at most four million objects and arrays and a nesting depth of up to 4,096 levels. Available memory and access to the source can impose lower limits. The inspector and value editor handle individual values up to 64 KiB. The editor’s 20,000-character line limit also applies. For a larger object, expand it and work on a smaller child. Editing also requires storage that can replace the file.

For an ordinary network file, allow space for a temporary copy while the tree is open. Vault files that require buffering stay in memory. Tree editing is unavailable for vault files over 64 MiB.

### SQLite databases

<p align="center">
  <a href="../.github/images/sqlite.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/sqlite.png">
    <img src="../.github/images/sqlite.png" width="42%" alt="Rows from a photography database with table tabs, filters and SQL controls"></picture></a>
  <a href="../.github/images/sqlite-schema.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/sqlite-schema.png">
    <img src="../.github/images/sqlite-schema.png" width="42%" alt="SQLite column types, constraints and the statement used to create the table"></picture></a>
</p>

Open a SQLite file with **Database**. Luna needs a directly accessible file and checks its SQLite header. If you have only a stream from a provider, obtain a consistent local database backup first. An encrypted database can fail the header check. If Luna reports an unmerged write-ahead log, the view may be missing recent changes.

1. Choose a table at the top. Swipe sideways to see more columns and use **Previous** and **Next** to move through pages of 100 rows.
2. Tap a column heading to sort. **Filter** lets you choose a column, operator and value, then set the sort order. Tap **Apply**. Use **Clear** to remove the filter.
3. Check **⋮ → Structure** for column types, keys and the table definition. The menu also lists **Indexes**, **Views**, **Count rows** and **Refresh**.
4. To ask a question across the table, enter a query in **SQL** and tap **Run**. For the example database, this finds the locations with the most five-star shots.

```sql
SELECT location, COUNT(*) AS favorites
FROM exposures
WHERE rating = 5
GROUP BY location
ORDER BY favorites DESC
```

SQL results show up to 500 rows. Use a more specific query or `LIMIT` and `OFFSET` to see another range. Transaction commands such as `BEGIN` and `ROLLBACK` are unavailable.

**Work on a backup before trying changes.** Databases start read-only. **Edit** tries to reopen the file for writing, which can change the journal mode. SQL writes and saved row edits change the database directly. Luna’s own databases stay read-only.

- Tap an editable cell, choose **Text**, **Integer**, **Real** or **NULL**, then tap **Save**. An empty string and SQL `NULL` have different meanings. Binary values and very large cells cannot be edited here.
- Under **⋮ → Add row**, leave a column at **Default** to let SQLite supply its value. You can supply binary data using **BLOB (hex)** on insertion.
- To delete a row, tap its delete icon and confirm. If editing or deletion is unavailable, check whether the table has a usable row identifier.

### Hex viewer

<p align="center">
  <a href="../.github/images/hex-viewer.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/hex-viewer.png">
    <img src="../.github/images/hex-viewer.png" width="39%" alt="A text search match in a ZIP file shown as hex bytes and text"></picture></a>
</p>

Use **Hex viewer** to inspect the bytes behind a file, including files with an unfamiliar extension. **Go to** takes a byte offset. Leave **Hex** selected for a hexadecimal offset, or turn it off to enter a decimal position.

In **Find**, leave **Hex** off to match the exact UTF-8 bytes of a word. Turn it on to look for byte pairs such as `50 4B 03 04`, a common ZIP entry signature. Spaces between pairs are optional. Step between matches with the arrows or tap **Stop** to end a long search. Use **Earlier** and **Later** when the viewer splits a large file into windows.

The hex viewer reads directly from storage when it can jump to individual bytes. This includes WebDAV servers that support byte ranges and identify a stable file version. A provider that only streams data requires a [temporary copy](settings.md#temporary-local-copies) of up to 256 MiB. Inside a vault, the viewer needs direct access to the bytes to avoid making a temporary copy.

---

[← File vaults](vaults.md) · [Back to top](#documents-code-and-data) · [User guide](../GUIDE.md) · Next → [Photos, conversion and playback](media.md)
