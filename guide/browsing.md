# Browsing and finding files

[Luna Explorer](../README.md) · [User guide](../GUIDE.md) · [All chapters](../GUIDE.md#chapters) · [Find a task](../GUIDE.md#find-a-task)

[Home](#start-on-home) · [Storage access](#storage-access) · [Tabs](#paths-and-tabs) · [Bookmarks](#bookmarks-and-shortcuts) · [Views](#view-and-sort) · [Selection](#select-files) · [Create](#create-a-folder-or-file)

[Filters](#categories-and-filters) · [Search](#search-files) · [Tags and comments](#file-tags-and-comments) · [Virtual folders](#virtual-folders) · [Indexing](#index-file-contents) · [Storage](#storage-analysis) · [Duplicates](#find-duplicate-files)

## Start on Home

Use **Home** to pick a storage location, browse a category such as **Photos**, or go straight to a bookmark. A storage location takes you to the folders as they appear on the device or server. A category collects files from different locations on the device. If a picture appears in both, deleting it from either place deletes the same original.

<p align="center">
  <a href="../.github/images/home.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/home.png">
    <img src="../.github/images/home.png" width="32%" alt="Home with local storage, network locations, file categories and bookmarks"></picture></a>
  <a href="../.github/images/sidebar.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/sidebar.png">
    <img src="../.github/images/sidebar.png" width="32%" alt="The navigation drawer with local and remote storage and pinned folders"></picture></a>
  <a href="../.github/images/edit-sidebar.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/edit-sidebar.png">
    <img src="../.github/images/edit-sidebar.png" width="32%" alt="Reordering the tools and media categories on the sidebar"></picture></a>
</p>

On a phone, the menu at the top left opens **Locations**. On a wide screen the sidebar can stay visible beside your files. Use the gear at the bottom to open **Settings**. Tap **Operations** beside it to check a transfer without finding the source folder again.

- Use **Settings → Home screen** and **Settings → Sidebar** to choose which tools and categories appear in each place. Drag a handle to reorder entries, use **×** to hide one or **+** to bring it back. In **Sidebar**, set **Recent locations** from 0 to 30. Zero hides that list. On supported launchers, holding Luna’s icon can also show shortcuts to recent folders.
- **Settings → Where Luna opens** also determines where Back stops. You can start on Home, in the browser, in Storage, Applications, Recycle bin or Stored procedures. For a specific local directory, choose **Custom folder** and check the path.
- If the phone’s shared storage is missing, start with [storage access](#storage-access). If a server is missing, [add a network connection](network.md#network-storage).

## Storage access

Open **Settings → Storage access**. Full access and individual folder grants let you choose how much local storage to make available. You can use Luna without root.

<p align="center">
  <a href="../.github/images/storage-access.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/storage-access.png">
    <img src="../.github/images/storage-access.png" width="39%" alt="Storage access with options to grant full access or add a single location"></picture></a>
</p>

| Choose | What it gives Luna |
| --- | --- |
| **Turn on full access** | Direct access to shared storage that Android allows the app to read or change. Follow the system prompt and return to Luna. |
| **Add a location** | Access to a folder chosen through Android’s file picker. Choose the directory, confirm the grant and look for it in Locations. This also works with providers that offer folder access. |
| **Show Root** | A way to browse the parts of the filesystem readable by Luna’s app account. This grants no additional privileges. |
| **Show Luna's own data** | A bookmark to Luna’s app-private folder. Uninstalling Luna removes it. Take care when changing files here, especially live databases or settings. |

For a removable card or USB drive, open its location or grant a folder on it. The storage provider determines whether Luna can create, rename or replace a file. If a drive or a previously granted folder stops opening, reconnect it or repeat **Add a location**. Check that the new grant points to the folder you intended before running a saved operation.

**Document provider** is the other direction. It [lets another app use a folder through Luna](android.md#document-provider).

### Android data and obb folders

On Android 11 and later, normal shared-storage permissions leave `Android/data` and `Android/obb` restricted. In `Android/data`, **Open in system files app** requests the parent `Android` folder so you can select **data** in Files. Elsewhere Luna requests the current folder. Android’s Files app decides where it can open. Turn on **Settings → Advanced → Navigation → Open system Files in a new window** if you want a separate window for each request.

If you already use [Shizuku](https://shizuku.rikka.app/), start it, then enable **Use Shizuku for Android/data and Android/obb** under **Storage access**. Approve the request and check the status beneath the switch. Luna’s helper runs as the Android shell user while Luna is running and handles only these two trees. The helper’s access does not extend to the built-in terminal, to other apps’ private internal data or to saving through the system picker.

## Paths and tabs

<p align="center">
  <a href="../.github/images/wide-list.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/wide-list.png">
    <img src="../.github/images/wide-list.png" width="96%" alt="The locations sidebar and three folder tabs alongside a detailed file list"></picture></a>
</p>

Tap any folder in the path bar to go back to that level. You can scroll a long path sideways. Hold a path segment to open **Path actions**. **Copy path** copies the path on display. For an absolute local path from a message or a script, use **Go to path** and enter it exactly, for example `/storage/emulated/0/Download`. Use **Bookmark a path** to save a frequently used path. **Properties** here opens [details for the current folder](operations.md#properties-and-checksums), even when you held a different segment.

1. Open a folder such as `Download/Iceland`. Open **Folder actions → New tab**. When the tab strip is visible, **+** also opens a new tab.
2. Navigate to a second location. Tap a tab to switch and **×** to close it. A search in another tab can continue while you browse.
3. Use Back to retrace your steps. **Forward** returns to a location you backed out of. Each new tab inherits its own copy of the current tab’s Back and Forward history. Turn off **Settings → Advanced → Navigation → New tabs inherit history** if you want Back to stop at the new tab’s starting folder.

You can keep up to 12 tabs open. Luna keeps at least one tab.

## Bookmarks and shortcuts

Open the folder you want to return to and choose **Folder actions → Tools → Bookmark**. Give it a useful name and choose **Home** or **Sidebar**. You can also add a bookmark from the bookmarks area and use **Browse** to choose the location.

To bookmark a file, select just that file in its folder, open **Locations** and tap **Add** beside **Bookmarks**. Check the name and destination. Try the same **Add** button while viewing a tool such as **Storage** to bookmark the tool itself.

Open the bookmark’s **⋮** menu to rename or reorder it, add it to the other list or remove the shortcut. **Pin for Save with Luna** puts a folder at the top of the [incoming destination picker](android.md#save-with-luna). A folder you often read and a folder you often save into can have different positions in these lists.

**Tools → Pin to home screen**, where available, asks your Android launcher for a shortcut to the current folder. To enter a different path and label, hold the path bar and choose **Pin a path to home screen**. Luna’s own Home page and the Android launcher have separate shortcuts. For an encrypted location, use [Bookmark vault](vaults.md#vault-hub-and-bookmarks).

## View and sort

Open **Folder actions → View and filter → View and sort**. Tap a collapsed section heading to show its actions. Check **Applies to** before changing anything. Choose **This folder** for a photo directory you always want in Gallery, or **All folders** to change the default. Choosing **All folders** in a folder with an override clears that override and uses the choices as the global defaults. Other folders retain their own overrides. Only the layout, sort and direction are folder-specific. Section grouping, the custom grid width, thumbnails and hidden files apply globally.

<p align="center">
  <a href="../.github/images/file-list.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/file-list.png">
    <img src="../.github/images/file-list.png" width="32%" alt="A folder open beside the Downloads tab, with photo thumbnails and document details"></picture></a>
  <a href="../.github/images/grid.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/grid.png">
    <img src="../.github/images/grid.png" width="32%" alt="Grid view with filenames and sizes beneath each image"></picture></a>
  <a href="../.github/images/view-options.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/view-options.png">
    <img src="../.github/images/view-options.png" width="32%" alt="Folder layout and sort options over a thumbnail grid"></picture></a>
</p>

| When you want to… | Try |
| --- | --- |
| Identify pictures quickly | **Gallery** fills the available space with thumbnails. Use a grid to keep filenames and sizes visible. |
| Fit more or fewer tiles per row | Pick **Small grid**, **Grid**, **Large grid** or set the tile width with **Custom grid**. |
| Compare filenames, sizes and dates | Use **List**, **Compact** or **Detailed** and change the sort order. |
| Keep `Page 2` before `Page 10` | Choose **Natural**. **Name** uses a text ordering. |
| Find recent or unusually large files | Sort by **Modified** or **Size** in descending order. Use **Sections** to group entries by the sort order. |
| Separate formats | Sort by **Type** for file categories or **Extension** for filename endings. |

Review saved overrides in **Settings → Files and folders → Per-folder display settings**. Open an entry to edit it, tap its **×** to forget that folder’s settings, or forget all to use the defaults everywhere. Luna keeps the 240 most recently set overrides. A virtual folder stores its own sorting, direction and grouping in its definition. Changing the layout there affects the global default.

For a quick look at hidden files, use **Folder actions → View and filter → Show hidden files**. This changes **Show hidden files** under **Settings → Files and folders**, where you can also turn **Thumbnails** on or off. Adjust the [thumbnail resolution](settings.md#thumbnail-quality) separately.

<p align="center">
  <a href="../.github/images/wide-gallery.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/wide-gallery.png">
    <img src="../.github/images/wide-gallery.png" width="96%" alt="A wide gallery of landscape art with the sidebar and tabs visible"></picture></a>
</p>

## Select files

Hold an item to start selecting, then tap other items to add or remove them. The count at the bottom shows how many are selected. To select a long range, mark the first and last entries in the order shown and tap **Fill**. Luna selects everything between the outermost selected entries.

<p align="center">
  <a href="../.github/images/gallery-select.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/gallery-select.png">
    <img src="../.github/images/gallery-select.png" width="42%" alt="Five selected images and the gallery action bar"></picture></a>
  <a href="../.github/images/selection-actions.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/selection-actions.png">
    <img src="../.github/images/selection-actions.png" width="42%" alt="A selection of documents with actions for copying, sharing, renaming and tagging"></picture></a>
</p>

- **All**, **Files** and **Folders** set the selection for the displayed entries. **Invert** selects the remaining entries and deselects the ones you marked. Use **×** to clear the selection.
- Tap a bottom action, **More**, or the top **⋮** for **Selection actions**. The actions depend on every item in the selection. If an action disappears when you add a folder or a read-only file, try selecting only the items that support it.

For a destination in a different tab, choose [Copy or Move](operations.md#copy-and-move) and switch tabs, or [drag the selection](android.md#drag-and-drop).

## Create a folder or file

1. Open a writable folder, clear any selection and choose **Folder actions → New folder**. Enter the name, tap **Create** and open the folder.
2. Use **New file** to create a file such as `notes.md`. Tap it and choose [Text editor or Code editor](documents.md#text-and-code-editors) to add content.

To keep a folder out of ordinary Android media scans, choose **New file**, tap the `.nomedia` suggestion and confirm with **Create**. Enable [Show hidden files](#view-and-sort) to find the marker later. Other suggested names such as `.noimage` and `.novideo` depend on the apps reading them. These markers provide no access protection.

## Categories and filters

Open **Photos**, **Video**, **Audio**, **Documents**, **Archives** or **App packages** from Home or the sidebar. Category coverage depends on Android’s media index and the access you’ve granted. Combine extension choices to narrow a category, then choose **All** to clear that filter. Tap **+** to save an additional extension. Hold one you added to remove it. In **Settings → Files and folders → Media categories**, check the defaults for a category and add an extension such as `m4b` if needed. Removing an extra extension leaves the files alone.

That page also controls which hidden items appear in categories. **Ignore dot files** excludes filenames starting with a dot. **Include .nomedia folders** can bring images, video and audio from hidden folders or folders containing a `.nomedia` file into those categories if Android has indexed the files. For example, with both switches on, `.trip/view.jpg` can appear in Photos while `.trip/.draft.jpg` stays hidden. Use [Show hidden files](#view-and-sort) for ordinary folder listings.

In an ordinary folder, **Folder actions → View and filter → Filter this folder** narrows the listing to names containing what you type, ignoring case. Other views, including virtual folders, offer **Filter files**. Close the filter with **×**. To include the folders below this one, use Search instead.

## Search files

Tap the magnifier. Read **Everything inside** at the top of Search before you enter a query. Open a particular folder or share first to search within it. From Home the default is internal storage when available. Searches and virtual folders respect [Show hidden files](#view-and-sort).

<p align="center">
  <a href="../.github/images/search-filters.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/search-filters.png">
    <img src="../.github/images/search-filters.png" width="42%" alt="File search with a size range, a modification date and two active tag and comment filters"></picture></a>
  <a href="../.github/images/search-tags.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/search-tags.png">
    <img src="../.github/images/search-tags.png" width="42%" alt="A file search combining a filename, document text, the Travel tag and a comment"></picture></a>
</p>

1. Enter part of the filename. Choose **Anything**, **Files** or **Folders**. Enable **Match case** if capitalization matters. With **Regex** on, try `^IMG_[0-9]+\.jpg$` to match a camera prefix, digits and a JPEG extension.
2. To look inside text files on supported local storage, enter **Contains text**. For instance, search for `guide` in names and `Reykjavík` inside the files. The direct content scan reads UTF-8 text and checks regular expressions one line at a time. Use [content indexing](#index-file-contents) for document formats and OCR. Network searches are limited to information such as filenames.
3. Expand **Size and date** for a minimum, maximum and unit, plus **Modified on or after**. A date like `2026-01-01` refers to the file’s modification date. Use a virtual folder’s **Captured** rule for the date a photo was taken.
4. Expand **Tags and comments** where available. For example, use `Travel` for **Tag** and `route` for **Comment contains** to narrow the results to travel items with a note about the route. The number beside **Tags and comments** counts active fields, even when collapsed. **Regex** changes the labels to **Pattern**, **Text pattern** and **Comment pattern** where available. Tags always match exactly.
5. Tap **Search**. An item must meet all the criteria. Pull to refresh a search to bypass the index and cached server listings. Check for unreadable folders or a result limit before treating the list as complete. A search can return up to 5,000 matches. Narrow its starting folder or criteria to work through a larger collection.

To see the files alongside a match, select one result and choose **More → Go to location**. Luna opens its folder and selects the result. Use Back to return to your search.

## File tags and comments

Use tags to group files and folders and a comment to record a note about one item.

<p align="center">
  <a href="../.github/images/file-tags.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/file-tags.png">
    <img src="../.github/images/file-tags.png" width="42%" alt="A photo tagged Iceland, Portfolio and To review"></picture></a>
  <a href="../.github/images/file-comment.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/file-comment.png">
    <img src="../.github/images/file-comment.png" width="42%" alt="Properties of Field notes.md showing its tags and a separate comment about the route"></picture></a>
</p>

1. Select the receipts for a trip and choose **Selection actions → File tools → Edit file tags**. Enter `Iceland` in **Tag name** and tap **Add tag**. Repeat for `Receipts` or check it in the existing list. Tap **Save**.
2. Open **Properties** on one receipt. Tap **Edit comment**, enter `Check the exchange rate before filing` and save. Clear the text and save again to remove a note.
3. [Search](#search-files) for the `Receipts` tag to see the whole group or add `exchange rate` under **Comment contains** to find that one receipt.

When editing several items, a dash beside a tag means only some of them have it. Tap once to apply it to all, again to remove it from all or once more to restore the original mix. Untouched tags keep their assignments.

Tags match exactly, including capitalization. They also work in [virtual folder rules](#virtual-folders) and [stored procedures](procedures.md#stored-procedures). Luna stores these annotations on this device against the item’s location. Renaming or moving through Luna updates the location. Another app moving the file can leave both the tags and comment attached to the old path. A file sent to someone else does not acquire these labels in its contents.

These controls require a storage provider with stable item identifiers. For tags that belong to an encrypted collection, use [LunaLockbox tags](vaults.md#search-lockbox-tags).

## Virtual folders

A virtual folder is a saved set of rules over one or more indexed sources. One photo can appear in several virtual folders while occupying space just once. **Changes to a result affect the original file.** Removing a virtual folder removes its definition.

<p align="center">
  <a href="../.github/images/virtual-folders.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/virtual-folders.png">
    <img src="../.github/images/virtual-folders.png" width="42%" alt="A virtual folder that gathers favorite pictures from the camera folder"></picture></a>
  <a href="../.github/images/virtual-rules.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/virtual-rules.png">
    <img src="../.github/images/virtual-rules.png" width="42%" alt="Virtual folder filters for tags, capture date and image width"></picture></a>
</p>

### Make a Recent favorites folder

1. Open **Manage virtual folders** from Home or the sidebar, or **Settings → Virtual folders**. Under **Indexed sources**, choose **Add source** and select your camera folder.
2. Choose **New virtual folder**, name it `Recent favorites` and select the camera source. Add other sources if photos arrive in several folders. Under **Excluded folders**, leave out any export directories.
3. Set **Match** to **All**. Add a **Tag** rule equal to `Favorite`, a **Captured** rule within the last `30` days and a **Width** rule of at least `2400`. A wide photo without a capture date may match a **Modified** rule but fail **Captured**.
4. Pick a sort order and optionally **Group by sort**, **Pin to Home** or **Pin to Sidebar**. **Save** and open the view. Use **Open containing folder** on a result to return to its physical folder with the item selected.

Use **Add group** to nest rules. For example, put two extension rules for `jpg` and `png` in an **Any** group, then require that group and a tag together in an **All** group. A **None** group can exclude names starting with `draft-` or `temp-`. If the index lacks the metadata needed to decide a rule, **None** alone won’t turn that unknown into a match.

For a folder of large videos, use **All** with **File type → Video**, **Size → At least → `500 MiB`** and **Duration → At least → `600`**. The Video shortcut matches MIME types starting with `video/`. Duration uses seconds, width and height use pixels, and sizes accept bytes or units like `MB` and `MiB`. Use **Kind** to distinguish files from folders. For text inside a document, see [content indexing](#index-file-contents).

### Index file contents

Under **Indexed sources**, tap the gear beside a local source. Enable **Index file contents** for supported text files, PDFs, DOCX, PPTX and EPUB. For pictures and scanned PDFs, enable **OCR images and scanned PDFs** to use the bundled English model. A **Contents** rule can then find text even if it is missing from the filename. PDF text matches can lead directly to the matching page.

- **Index status** shows when a source was scanned, whether it is available and how far the scan got. Tap the failure count to see affected paths, failed steps and reasons. Refresh an older scan if it has no failure details. Large documents can be only partly indexed.
- The view reads the existing index while a scan runs. Choose **Refresh** to check all sources in the view. Luna updates affected local folders after operations. **Periodic refresh** can reconcile other local changes while Luna is running.
- Remote sources and third-party document providers contribute listing metadata on manual refresh. An unlocked vault’s sources and views that use them are removed when it locks. Ordinary definitions can be [exported](settings.md#export-and-import), but each device builds its own index.
- Removing an indexed source clears its index. A view that used it continues with its other sources, but removing the last source also removes the view. Check the number of affected views in the warning.
- Each view shows up to 5,000 matches in its saved sort order. Restrict the sources or add rules if more files qualify.

## Storage analysis

Open **Home → Tools → Storage analysis** or **Storage** in the sidebar. Look at the free space on the volume that will receive your files. A large folder on a removable card doesn’t account for missing space on internal storage.

<p align="center">
  <a href="../.github/images/storage.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/storage.png">
    <img src="../.github/images/storage.png" width="39%" alt="Storage breakdown by file type with duplicate detection and older files"></picture></a>
</p>

| Card | What to check |
| --- | --- |
| Storage totals | Internal storage includes a breakdown by category. **System and other** includes anything the measured categories can’t account for, including unindexed files. Without full access the counts depend on Android’s index. |
| **Older files** | Check the least recently modified items. An old timestamp says nothing about whether you need the file. |
| **Largest files** | Tap an entry to find it in its folder before acting on it. |
| **Largest apps** | Inspect the biggest packages. **Grant usage access** allows Android to supply app data sizes in addition to the APK size. Use **Measure apps again** after changing access. |

**Older files** and **Largest files** show up to 60 entries each. Hold to select files, then check what you’ve picked before tapping **Remove**.

### Find duplicate files

1. Under **Duplicate files**, choose where to look. For a first pass try **Downloads**. To use **Custom**, start in the local folder you want to check, open Storage from the sidebar, then select **Custom** and check the displayed path.
2. Luna checks nonempty files in Android’s index. It groups candidates by size and the beginning of the file, then compares full SHA-256 hashes. Check the recoverable space. If the scan stopped at its read limit, **Keep looking** starts a new scan with four times the allowance. **Scan again** repeats the scan, for example after moving files.
3. Choose **Review all**. Tap a path to see where a copy is stored. Hold a copy to mark it, then tap other paths to change the selection. **Tick all but one of each** leaves the first listed copy in each group unmarked. Check the path before assuming it’s the one you want to keep. **Tick none** clears those choices.
4. Review the actual paths. A copy in a backup directory may be there intentionally. Check the count and size next to **Remove**, then review the [deletion choices](operations.md#delete-and-restore). Files sent to the recycle bin still take space on that volume until removed.

<p align="center">
  <a href="../.github/images/duplicate-review.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/duplicate-review.png">
    <img src="../.github/images/duplicate-review.png" width="39%" alt="Groups of identical files with one copy left unchecked in each group"></picture></a>
</p>

---

[Back to top](#browsing-and-finding-files) · [User guide](../GUIDE.md) · Next → [File operations and archives](operations.md)
