# File operations and archives

[Luna Explorer](../README.md) · [User guide](../GUIDE.md) · [All chapters](../GUIDE.md#chapters) · [Find a task](../GUIDE.md#find-a-task)

[Copy and move](#copy-and-move) · [Destinations](#save-beside-an-original) · [Conflicts](#name-conflicts) · [Verification](#transfer-verification) · [History](#operations-and-history) · [Performance](#operation-performance)

[Delete and restore](#delete-and-restore) · [Rename](#batch-rename) · [Checksums](#properties-and-checksums) · [Compare](#compare-folders) · [Extract](#archives) · [Create archives](#create-an-archive) · [Edit a ZIP](#edit-a-zip)

## File operations

### Copy and move

To put a copy of a document on a server and keep the original on your phone, open the server in one tab and your Downloads folder in another.

1. In Downloads, [select the document](browsing.md#select-files) and tap **Copy**. Choose **Move** instead if you want Luna to remove the original after the transfer.
2. Switch to the server tab and open the destination folder. To make a folder first, choose **Folder actions → New folder**, enter its name, tap **Create** and open it.
3. Tap the summary on the paste bar to expand the list of names. Check **Verify (SHA-256)** if you want Luna to read the saved copy back. Tap **Paste here**.
4. Follow the transfer in [Operations](#operations-and-history). You can keep browsing while it runs.

<p align="center">
  <a href="../.github/images/paste.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/paste.png">
    <img src="../.github/images/paste.png" width="39%" alt="Expanded copy bar listing three PDFs, Verify (SHA-256), Paste, keep and Paste here"></picture></a>
</p>

You can collect files from several folders before pasting. Use **Copy** again to add to a copy selection, or **Move** again to add to a move selection. Switching between the two starts a new selection. To copy the same files to several places, use **Paste, keep** at each destination until the last, then **Paste here**. Moves clear the selection when queued.

The **×** on the paste bar clears Luna’s clipboard. To paste into another app, see [Copy to clipboard](android.md#copy-to-clipboard). Once a transfer starts, cancel it in **Operations**. If **Paste here** is unavailable, open a writable folder and wait for its listing to appear. A search, category or virtual folder can show files from many places. Open the actual destination folder before pasting.

A provider can move an item directly when both locations support it. When Luna has to copy first, it saves the destination before attempting to remove the source. If removal fails, the report can show a **Partial** result even though the new copy exists. Check both locations before repeating the transfer.

### Save beside an original

When a tool asks for a destination after an edit or export, look for **Go to same folder**. This opens the original folder in the picker. For example, after trimming a video in `Trips/Raw`, jump there, go up to `Trips` and enter `Clips`. The jump leaves the picker open until you choose a destination. The shortcut may be unavailable for a batch from several folders or an attachment from another app.

To replace the source, use **Overwrite original** where offered. Check the name in the confirmation before tapping **Overwrite**. To keep the source, choose the folder and a different filename instead.

<p align="center">
  <a href="../.github/images/save-beside.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/save-beside.png">
    <img src="../.github/images/save-beside.png" width="39%" alt="Folder picker with Go to same folder and Overwrite original above the storage locations"></picture></a>
</p>

### Name conflicts

If an item with the same name already exists, open **Operations** and review the waiting items. The choices depend on what collided and what the destination can do.

<p align="center">
  <a href="../.github/images/name-conflicts.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/name-conflicts.png">
    <img src="../.github/images/name-conflicts.png" width="39%" alt="Two waiting operations with Merge available for the folder and Overwrite for the file"></picture></a>
</p>

| Choice | What happens |
| --- | --- |
| **Keep both** | Luna chooses an unused name for the incoming file or folder. |
| **Rename…** | Enter a name for the first waiting item. Other conflicts stay in the queue. |
| **Skip** | Leave the existing item alone and skip the incoming item. For a whole archive extraction this skips the extraction. |
| **Overwrite** | Replace a file where storage allows it. Check the destination first, especially if Luna warns that the server cannot protect against concurrent changes. |
| **Merge** | Combine folder contents recursively. **Matching files can be replaced.** Unrelated files already in the destination stay there. |

Suppose you copy a `Trips` folder containing `map.pdf` and `route.gpx`. The destination already has a `Trips` folder with `map.pdf` and `tickets.pdf`. **Merge** adds the route, keeps the tickets and can replace the map. Choose **Keep both** to preserve the original folder separately.

Except for **Rename…**, your choice applies to the waiting conflicts in that operation. Check the resulting operation for progress. A resolved prompt can still be followed by a failed write or a new conflict. Files already transferred are left in place.

### Transfer verification

**Verify (SHA-256)** is off by default. Enable it for an important copy to have Luna read the saved bytes back and compare their SHA-256 hash with the one calculated while writing. A size check alone can miss a change that leaves a file the same length. Verifying an upload may download the entire file again. A rename or move performed in place has no new copy to check.

- Turn on **Settings → Advanced → Operations → Verify transfers by default** to preselect it. Transfers without a separate choice use that default.
- You can change the choice on the paste bar, when choosing **Copy** or **Move** after a drop, in archive and vault import dialogs, and during filename review for saves and exports. For APK extraction and settings exports, look in the destination picker.
- A queued transfer keeps its choice through conflict resolution. **Remember for this session** on a drop also remembers the verification choice. [Stored procedures](procedures.md#stored-procedures) can override the default per step.

Even with verification off, Luna compares known sizes with byte counts, checks for source changes before deleting originals and takes precautions when replacing existing files. **Checking original** means Luna is checking for edits made since you opened the file. If storage cannot report a saved size, Luna may need to read back the bytes to count them before removing or replacing an original. Vault integrity checks still apply. A provider’s ability to replace a file in one step or recover after a failure varies by storage and filesystem.

### Operations and history

<p align="center">
  <a href="../.github/images/operations.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/operations.png">
    <img src="../.github/images/operations.png" width="39%" alt="Concurrent transfers, archive compression and backup with speeds and time estimates"></picture></a>
</p>

Tap the progress strip, the **Operations** shortcut in the sidebar or a file operation notification. Expand a job to see its progress and details. Watch the batch count as well as the current file. Transfer speed and time remaining describe the current phase. An archive can finish reading files and still need time to write the result.

On Android 14 and later, Luna can start a large network copy or move as a user-initiated transfer. Android can show a separate notification for it. Use **Operations** to cancel just that transfer. Stopping Luna in Android’s task manager can interrupt every operation.

- **Copying folders** counts files as Luna goes. There’s no separate scan just to get a total.
- **Deleting folders** first counts the items found during a safety scan, then shows the number removed. Each file and folder counts once, including the selected folder. When you delete several folders, the percentage applies to the current one.
- **Waiting** can mean another operation needs the same location. If you move a folder, a later edit inside it waits. An unrelated transfer can still start. Open the queue to see the reason.
- **Cancel** stops new work and interrupts active transfers where supported. Storage may finish a request it already received. Completed changes remain.
- **Cleaning up** tracks temporary files separately. Use **Stop cleanup** only if you’re prepared to inspect the destination for leftover files or folders. Locking a vault cuts off access even during cleanup.

After an error or interruption, check **Inspect destination** where available. Compare the result with the source before starting again. **Save report** keeps a copy in a folder you choose. **Share report** sends it to another app. Ordinary reports can contain filenames and paths. Vault progress and reports omit private details, so you may need to unlock the vault to inspect the contents yourself.

Use **Show older** to see earlier jobs. **Remove from history** forgets one entry. **Clear history** removes finished entries. Neither undoes a file operation. Under **Settings → Advanced → Operation history limit**, keep all finished operations or only the most recent ones. For a limit of 1 to 10,000, choose **Custom…** and tap **Apply**. Pending jobs and unresolved conflicts stay in the queue.

### Operation performance

Open **Settings → Advanced → Operation performance**. Each limit ranges from 1 to 8. One folder copy can use several transfers even if it’s the only operation running.

| Setting | Default | What it limits |
| --- | --- | --- |
| **Simultaneous operations** | 3 | Independent jobs in the queue |
| **Transfers per server** | 3 | Concurrent transfers to or from one server |
| **Transfers per local volume** | 2 | Concurrent transfers using one local storage volume |
| **Transfers per vault** | 2 | Concurrent transfers inside one vault operation. Other jobs on that vault wait. |

A remote vault uses both its server and vault limits. For example, raising the server limit alone won’t allow more than two files at once in a vault with its default limit.

If a server struggles with several requests, lower the server limit first. Set all limits to 1 for sequential work. **Parallel B2 multipart uploads** lets Backblaze B2 use spare slots for different parts of one large file. Changes take effect when the queue next starts. Luna keeps dependent steps, sensitive replacements and operations on storage without known concurrency support in order.

### Delete and restore

Open **Settings → Deleting** to set **Delete to the recycle bin** and **Ask before deleting**. Turn on **Large deletion warning** to set a size threshold in GB under **Warn at**. With the usual settings, select the items, choose **Delete** and confirm **Move to bin**. Each item moves into `.LunaTrash` on its own storage. It still takes up space there. If Luna cannot use a bin for some items, it reports them and leaves them in place.

Use **Don't ask again this session** with care. For ordinary deletions this can remember the choice to delete permanently as well as the choice to move to the bin. Large deletion warnings still apply when enabled.

1. Open **Recycle bin** or **Settings → Deleting → Open recycle bin**. Search by name to narrow the list.
2. Select the items you want. **Without a selection, the controls act on every displayed item.** With no search, that means the entire bin. Check the count above the buttons.
3. **Put back** restores each item to its own original folder and name. Reconnect removable or network storage first. If a name is now in use, review the [conflict](#name-conflicts).
4. **Delete forever** permanently removes the selection. With no selection, check the displayed scope before using **Empty bin**.

<p align="center">
  <a href="../.github/images/recycle-bin.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/recycle-bin.png">
    <img src="../.github/images/recycle-bin.png" width="39%" alt="Two selected items in the recycle bin with Put back and Delete forever actions"></picture></a>
</p>

**Delete permanently** bypasses the bin. With large-deletion warnings off, tap **Check size** in the confirmation to measure a folder before deciding. During permanent deletion Luna checks the available metadata for changes and confirms each folder is empty before removing it. Cancellation or a storage error can leave some of the tree in place.

Vault items and members deleted inside archives bypass the bin. Unexpected files in a Cryptomator backing folder can stop a deletion to protect the remaining data. On [Backblaze B2](network.md#version-history-and-hidden-files), **Hide** keeps older versions and their storage costs. **Delete every version** removes them permanently.

For eligible files, **Overwrite contents** or **Overwrite then delete** writes over accessible contents before permanently removing the name. Flash storage, snapshots and backups can retain older copies. Under **Settings → Advanced → Overwrite before deleting by default**, choose **Off**, **Vault imports only** or **Everywhere**. The last option also preselects overwriting for eligible local deletions, emptying the bin and deleting an archive after extraction. You can change the choice at each prompt.

### Batch rename

<p align="center">
  <a href="../.github/images/batch-rename.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/batch-rename.png">
    <img src="../.github/images/batch-rename.png" width="39%" alt="A rename template that adds a date and sequence number with a preview for six photos"></picture></a>
</p>

For one item, choose **Rename** and enter the new name. Luna normally preserves the extension. Enable **Include extension** to edit it. Changing a filename from `notes.txt` to `notes.md` changes which viewer Luna suggests. The bytes stay the same. To change the format, use [Convert file](media.md#file-conversion).

**Settings → Files and folders → Rename includes extension** sets the default for both individual and batch renames. For a series, select several items in one folder and choose **Rename**. Luna applies the steps from top to bottom and shows the resulting names before you commit.

To change six camera filenames to names such as `Iceland - 2026-04-15 - 1.png`, leave **Include extension** off. Tap **Template**, enter `Iceland - {date} - {n}`, then check the order and dates in **Preview**. Resolve any blocked names before tapping **Rename**. **Remember** saves your extension preference.

| Step | How to use it |
| --- | --- |
| **Replace** | Replace text or leave the replacement empty to remove it. Choose **Match case**, **First only** or **Regex**. With Regex, `^IMG_([0-9]+)$` and `Trip-$1` turn `IMG_0421` into `Trip-0421`. |
| **Case** | Choose lowercase, uppercase, title or sentence case. Title capitalizes the first character of each word and preserves the rest. |
| **Number** | Add a sequence at the start or end in preview order. Set the separator, starting number and step. **Digits** set to 3 gives `001`, `002` and so on. |
| **Insert** or **Remove** | Position `0` is the start. Position `-1` targets the last character, so an insertion there goes just before it. |
| **Trim** | Remove leading or trailing spaces. |
| **Template** | Combine text with `{name}` for the current name, `{ext}` for the extension without the dot, `{size}` for bytes, `{index}` for the position starting at zero, or `{n}` for a sequence. |

In a rename template, `{date}` and `{time}` use each file’s **modification time**, in `yyyy-MM-dd` and `HHmmss` format. A missing date leaves the field blank. For a custom sequence, add **Number** after a template containing `{n}` and set **Start** and **Step**. The template uses the number without padding. When **Include extension** is off Luna reattaches the extension automatically, so leave `.{ext}` out of the template.

### Properties and checksums

Select a file and choose **Properties** for its type, size, location, dates, permissions and available format details. Storage determines which details Luna can read. Tap the calendar icon beside **Modified** when available. Use the date and time controls or enter a local time such as `2026-04-15 14:30:00` and tap **Set**. The value shown afterwards reflects any rounding by the filesystem. For a folder or multi-item selection, let the size calculation finish and check for unknown sizes or unreadable items. **Known file sizes** sums the selected files that have a size. Check **Contents** for the total including files inside selected folders.

To compare one file against a published digest, go to **Checksums → Compute**. Luna reads the whole file once and calculates the available checksums, including CRC32, Adler32 and supported MD5 and SHA variants. Compare the value for the same algorithm. Tap a result to copy it or choose **Copy all** where available.

To check a folder again later, save a list of SHA-256 values.

1. Open **Properties** for the folder, or select items in the same folder and open **Properties**. Tap **Create checksum manifest…**.
2. Save the `.sha256` file somewhere you can find it again. The manifest includes file paths. Keep it separate from the files if you want an independent reference.
3. Open the manifest in Luna. Use **Choose folder…** to select the folder containing the matching paths, then tap **Verify**. Review matches, changed files and any missing or unreadable entries.
4. For a single copy, including one you renamed, use **Choose file…**. If the manifest contains several entries, select the original entry and tap **Verify**.

<p align="center">
  <a href="../.github/images/verify-checksums.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/verify-checksums.png">
    <img src="../.github/images/verify-checksums.png" width="39%" alt="Iceland.sha256 verification results with seven matches, one changed file and one missing file"></picture></a>
</p>

A manifest lists files recursively, with paths relative to the folder. It can contain up to 50,000 entries and occupy up to 8 MiB. If you exceed either limit, create a separate manifest for each subfolder. Links can prevent creation. Verification checks the listed paths, so it won’t alert you to extra files. To find those too, [compare folders](#compare-folders).

### Compare folders

<p align="center">
  <a href="../.github/images/compare.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/compare.png">
    <img src="../.github/images/compare.png" width="39%" alt="Compare folders shows six selected files to copy from Iceland to Backup and one file present only on the right"></picture></a>
</p>

Open the first folder, choose **Folder actions → Tools → Compare folders** and select the second folder. Luna labels the first folder **Left** and the second **Right**. Tap **Change** to pick a different right side. Choose folders outside one another. Luna compares files in subfolders too. Empty folders alone produce no differences.

The comparison follows your **Show hidden files** setting. Luna pairs files by relative path and compares size and modification time. Use **Show matches** to include files it considers the same. **Unknown size or time** means there isn’t enough information for this quick comparison. Turn on **Compare by SHA-256** to check file contents, including copies with different timestamps. This can read both copies in full.

**Blocked** can mean an unreadable file, a symbolic link or a file on one side where the other side needs a folder. Check those paths separately. Choose **Left → Right** or **Right → Left**. **Select all** marks only the differences that can be copied in that direction. Review the paths, change the selection as needed and tap **Copy**. Luna asks before replacing files and checks the destination again before saving each copy. **Verify (SHA-256)** checks the copies made by this transfer. Tap **Compare again** to refresh the results. For a recurring backup with exclusions and a record of the last copy, use [Copy changes](procedures.md#one-way-backups).

## Archives

### Browse and extract selected files

<p align="center">
  <a href="../.github/images/archive-browser.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/archive-browser.png">
    <img src="../.github/images/archive-browser.png" width="42%" alt="Folders and documents inside Portfolio.zip"></picture></a>
  <a href="../.github/images/extract.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/extract.png">
    <img src="../.github/images/extract.png" width="42%" alt="Nine entries selected for extraction from an archive"></picture></a>
</p>

Tap an archive and choose **Archive browser**, or select it and choose **More → Look inside**. When another app opens an archive in Luna, the path starts at that archive. Open folders and preview individual files as you would in a regular folder.

1. Select the files or folders you need and tap **Extract**. **More → Copy** also puts archive members on the paste bar.
2. Leave the archive, open a writable destination and tap **Extract here**. If asked for the archive password, enter it and tap **Unlock**.
3. To unpack the same selection somewhere else too, use **Extract, keep** for the first destination. Finish with **Extract here** at the last one.

Luna detects filename encodings in older ZIPs, including Japanese filenames. For an unfamiliar archive, check the names in the browser before extracting a large batch.

| Format | Browse | Extract | Create |
| --- | --- | --- | --- |
| ZIP | Yes | Yes | Yes, with optional password |
| TAR | Yes | Yes | Yes |
| TAR with gzip or xz | Local sources | Yes | Yes |
| TAR with bzip2 | Local sources | Yes | No |
| gzip or xz by itself | No | One file | One file |
| bzip2 by itself | No | One file | No |
| 7z or RAR | Supported variants | Supported variants | No |

Compressed TAR listings require decompressing the whole archive, so Luna limits browsing them to local sources. ZIP-based packages such as JAR, EPUB and APK also support **Look inside**. Vault entries keep the archive browser disabled. Use **Extract** on a supported archive where available and check where the extracted files will be saved. Files extracted outside a vault lose its protection.

### Extract a whole archive

Select the archive itself and tap **More → Extract**. Leave **Into a new folder** on and check the proposed folder name. To place the contents directly in the destination, turn it off. **Files with matching names can be replaced.** To avoid overwriting them, enable **Rename conflicting files and folders** or use a fresh destination.

Use **Extract here** to unpack alongside the archive. For a different location, tap **Choose folder**, navigate there and then tap **Extract here**. The paste bar retains your verification choice. When Luna reports an existing ZIP folder, choose **Merge** to combine contents and replace matching files across the affected folders, or **Keep both** for a separate copy.

**Delete archive after extraction** is available for eligible archives outside vaults. It removes the original after extraction. If offered, **Overwrite then delete** also overwrites the source contents first. Leave both off if you need the original for another device, a second extraction or recovery.

### Create an archive

<p align="center">
  <a href="../.github/images/create-archive.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/create-archive.png">
    <img src="../.github/images/create-archive.png" width="39%" alt="Archive formats, compression level, encryption and verification controls"></picture></a>
</p>

1. In a writable folder, select one or more files or folders. Choose **More → Add to archive**. From a virtual folder, choose a real destination first.
2. Enter the base name and check the complete filename under it. Luna adds the format extension. Use **Zip** for a collection of files, **Tar** to bundle without compression, or **Tar + gzip** or **Tar + xz** to compress the bundle. Choose **Gzip** or **Xz** by itself for a single file.
3. For compression, choose **Store**, **Fast**, **Normal** or **Best**, or adjust the level on the slider. ZIP offers 0, 1, 3, 5 and 9. Gzip and xz offer every level from 0 to 9. Already compressed videos and photos may shrink very little.
4. For ZIP, you can add a comment and choose **None**, **ZipCrypto** or **AES-256** under **Encryption**. For an encrypted ZIP, enter and confirm a password. Check that the receiving app can open the method you chose. ZIP filenames can remain visible without the password.
5. Review **Verify (SHA-256)** and **Delete files after archiving**, then tap **Create**. To check the result yourself, keep the sources and open the archive before deleting anything.

[Transfer verification](#transfer-verification) checks the newly created archive or the extracted files. When a vault is involved or originals are due to be deleted, Luna rejects entries it would otherwise have to skip. Even with verification off, Luna checks for changes to the sources and saved files before deleting originals.

### Edit a ZIP

Open an existing ZIP in the archive browser. When the storage allows Luna to replace the original safely, you can paste files into the ZIP, create folders, rename entries and remove members. Changes can require writing the entire archive again. Allow room for a temporary copy. Keep an original copy of any signed package you need to preserve.

**Delete** inside the archive is permanent. Unlock an encrypted archive before adding files so Luna can protect the additions. Nested archives and archives opened from a temporary copy are read-only. If editing is unavailable, extract the files into a new folder and create a new archive there.

---

[← Browsing and finding files](browsing.md) · [Back to top](#file-operations-and-archives) · [User guide](../GUIDE.md) · Next → [Stored procedures](procedures.md)
