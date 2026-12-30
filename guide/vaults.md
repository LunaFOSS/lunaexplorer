# File vaults

[Luna Explorer](../README.md) · [User guide](../GUIDE.md) · [All chapters](../GUIDE.md#chapters) · [Find a task](../GUIDE.md#find-a-task)

**Formats** · [LunaCrypt](#lunacrypt) · [gocryptfs](#gocryptfs) · [Cryptomator](#cryptomator) · [LunaLockbox](#lunalockbox)

**Using a vault** · [First steps](#getting-started-with-a-new-vault) · [Vault hub](#vault-hub-and-bookmarks) · [Transfers](#import-and-move-vault-files) · [Sharing](#sharing-vault-files) · [Previews](#vault-previews) · [Privacy](#locking-and-screen-privacy)

An encrypted file vault holds files and folders you can browse in Luna after unlocking it. Open **Settings → Vaults** and choose a format. If you already have a vault, use the format and location you used to create it.

<p align="center">
  <a href="../.github/images/vaults.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/vaults.png">
    <img src="../.github/images/vaults.png" width="39%" alt="Vault types, background locking and screenshot protection settings"></picture></a>
</p>

| Choose | Where it can live | What to open |
| --- | --- | --- |
| [LunaCrypt](#lunacrypt) | Local storage | A single container file with a capacity you choose up front |
| [gocryptfs](#gocryptfs) | Local storage | The folder containing `gocryptfs.conf` |
| [Cryptomator](#cryptomator) | Local storage, WebDAV or S3 | The folder or prefix containing `vault.cryptomator` and `masterkey.cryptomator` |
| [LunaLockbox](#lunalockbox) | Local storage, WebDAV or SMB | The folder containing `head.llb` and an encrypted catalog you can search by tag |

Use a directly accessible local file or directory for a local vault. Check [storage access](browsing.md#storage-access) if a folder appears in Android’s picker but is missing from the vault chooser. For a folder-based vault, **New folder** creates and enters a directory in the picker. Choose an empty writable folder to create a vault. Hidden files count too. If you’re already browsing the folder in Luna, open **Folder actions** and expand **Vault** to see the formats available there.

## Getting started with a new vault

1. Follow the setup steps for your format below. Keep a record of the vault password somewhere safe and separate from the device.
2. After unlocking, open the vault from **Locations**. Look for the lock or **Vault** label on the tab, path bar and built-in viewers. Leave the encrypted files in the original location alone while the vault is open.
3. [Import](#import-and-move-vault-files) a small test file with **Copy**. Wait for completion in [Operations](operations.md#operations-and-history). Choose **Folder actions → Lock vault**, reopen it and check the copy before moving anything important.
4. To back up a local vault, finish operations, lock the vault and copy the whole container or backing directory, including its configuration and hidden files. Copying files from inside an unlocked vault to an ordinary folder produces readable copies.

For a temporary collection, add a folder from an unlocked vault to [Virtual folders](browsing.md#virtual-folders). Look for **Until vault locks** on the source and its views. Luna holds its index in memory. When the vault locks, Luna removes that source and the views that use it. [Lockbox tags](#search-lockbox-tags) are saved in the encrypted catalog and remain available when you unlock again.

## Vault hub and bookmarks

You can keep a shortcut, remember a location and save a login separately. A vault password unlocks the files. The [credential vault](network.md#credential-vault) holds saved sign-ins on the device. Set up an Android screen lock first if you want to save a login.

1. On the unlock form, check **Remember vault** and optionally enter a name. You can stop here if you want to enter your password each time. To save the login as well, choose **Save password** for a local vault or **Save credentials** for WebDAV, SMB or S3.
2. Open **Home → Tools → Vault hub** or **Settings → Vaults → Remembered vaults**. Both lists require device authentication. Tap a hub tile or choose **Open vault** from its menu to bring up the unlock form. Using a saved login also requires device authentication.
3. Choose **Edit vault** to change the name, location or login, or test access. **Go to vault directory** opens the local encrypted folder or the folder holding the container.
4. Choose **Bookmark vault** in the hub or **Folder actions → Vault → Bookmark vault** in the open vault. Add the shortcut to Home or the sidebar. It opens the contents directly if the vault is unlocked. A remote shortcut can reopen the login form even when you haven’t remembered the vault.

If a vault moved, choose **Edit vault**. For a local vault use **Choose file** or **Choose folder**, then **Test unlock**. For a remote vault update the address and login, then **Test connection**. Enter the credentials again when changing the target. **Save** updates the remembered entry. If you choose to save the new location without a login, Luna can ask to forget the previous credentials.

A bookmark stores a label and location without login secrets. It follows the vault’s display name unless you gave the bookmark its own label. **Forget saved credential** removes a login and keeps its location. Forgetting the vault removes the remembered location and its saved login. Discarding the **Credential vault** clears saved network credentials, remembered vault locations and saved vault logins.

**Before exporting settings**, review **Settings → Export and import → Export settings → Vaults**. **Remembered vault locations**, **Saved vault passwords** and **Saved remote vault credentials** are separate options. They require authentication and write the selected information in **cleartext**. Locations can include the WebDAV or SMB username or the S3 access key ID. **Sidebar vault bookmarks** and **Home vault bookmarks** start unchecked and can expose names and locations too. Keep the export private. Restore locations before their credentials or include both in the same import. Back up the vault files separately.

## Import and move vault files

Use the import picker to collect files and folders from several locations in one operation. The folder you open in the vault is the destination.

1. Enter the destination folder in a writable vault. Choose **Folder actions → Import files and folders**.
2. Tap a folder name to enter it or its checkbox to select the whole tree. Keep selecting across folders and storage locations. **Unlock** lets you sign in to a network location without losing your selection. The image button toggles previews for this picker opening. It starts with the browser’s thumbnail setting and respects the source vault’s size limit.
3. Choose **Import**, then **Copy** to keep the originals or **Move** to remove them after copying, where available. LunaLockbox also has a separate [import with tags](#import-files-and-tags) that keeps the originals.
4. Enable **Verify (SHA-256)** to read back each copy and check it against the source before a move removes the original. Vault integrity checks still apply with this option off.
5. Review the destination and any deletion options. Follow progress in **Operations** and keep the vault unlocked until the task finishes.

**Move by default when importing** under **Settings → Vaults** preselects Move. For eligible local originals, **Overwrite then delete** starts checked on a move with the default **Settings → Advanced → Overwrite before deleting by default → Vault imports only**. You can uncheck it. Flash storage, snapshots, backups and thumbnails can retain data after overwriting.

To move directly between vaults, unlock both, select the items in the source vault and choose **More → Move to vault**. Pick the destination folder and optionally enable **Verify (SHA-256)** there. You can also use **Copy**, **Move**, paste and drag and drop between locations. When you share or drop files into a vault from another app, Luna encrypts temporary copies with keys held in memory. If the vault locks or Luna stops, send unfinished files again.

**Deleting from a vault bypasses Luna’s recycle bin.** Transfer and deletion warnings can each be dismissed for the current session. Vault reports use counts and reasons such as **Item changed**, **Folder not empty** or **Unexpected vault metadata**. They omit names, paths, server addresses and item identifiers. Inspect the source and destination after any interruption before deciding what to retry.

## Sharing vault files

- **Share** a selection or use **Share** inside a viewer. If even one file comes from a vault, Luna asks for approval before opening Android’s share menu. The menu can read filenames and contents to generate previews before you pick an app. You can skip this warning for the current session.
- **Drag to another app** requires separate approval every time. A regular drag with a vault file stays inside Luna. In split screen, choose **Selection actions → Drag to another app → Allow once**, then hold and drag the handle.
- **Copy out** to keep a separate file. To put vault files in a ZIP, create a new archive. Editing an existing ZIP would require a plaintext working copy. For exports to Backblaze B2, Luna encrypts its upload cache and keeps the key in memory.

Shared vault files use read-only links that expire after two minutes without an open reader. Locking ends access to the streams, including files prepared with **Share without metadata**. **A receiving app can keep what it has already read.** Files already saved outside the vault remain there after locking.

## Vault previews

Luna reads images, audio and video directly from the vault. The image viewer can preload one nearby still image in the direction you swipe. It skips large files and suspends preloading under memory pressure. Direct **Open with** handoffs and viewers that need a plaintext file on disk are unavailable for vault files.

Luna can show vault thumbnails for supported images, audio, video and, on Android 11 or later, PDFs. Folders keep their icons. A preview needs a known, nonzero file size within the configured limit. If you see icons where you expected thumbnails, check these settings in order.

1. Enable **Settings → Files and folders → Thumbnails**.
2. Under **Settings → Vaults**, **Vault thumbnails** controls the default for all vaults. It starts off. Turning it on sets **Maximum vault file size (MB)** to 10. Adjust the limit if needed. For remote vaults the same limit also caps the encrypted data downloaded per thumbnail, including repeat reads.
3. Check **Per-vault thumbnail limits**, or open **Folder actions → Vault → Vault thumbnails** in the vault. Choose **Use global setting**, **Off** or **Custom** and tap **Save**. To enable previews for just one vault, leave the global default off and set **Custom** there. A limit follows the vault when its folder moves. Changing its configuration can return it to the global setting.
4. If images load but look soft, change [Thumbnail quality](settings.md#thumbnail-quality). This affects the resolution requested for a view. The file and download limits still apply.

<p align="center">
  <a href="../.github/images/vault-previews.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/vault-previews.png">
    <img src="../.github/images/vault-previews.png" width="39%" alt="Vault preview settings with a 10 MB global limit and a 4 MB override for one Lockbox"></picture></a>
</p>

**Thumbnail memory budget** starts at **Off**. Luna releases previews as you scroll away. Choose 8, 16 or 32 MiB to retain recent previews in RAM when scrolling back. All unlocked vaults share the budget. Luna drops the least recently used previews first and clears retained previews on vault lock, when it leaves the foreground or when Android requests memory. Settings exports include the preference only.

## Locking and screen privacy

Use **Folder actions → Lock vault** to close a vault immediately. Locking interrupts vault work, stops its playback, revokes shared streams and clears decrypted previews and the vault clipboard. Vault videos cannot enter picture in picture.

**Settings → Vaults → Background vault lock timeout (minutes)** defaults to five minutes. Set zero to lock as soon as Luna goes into the background. Returning before expiry keeps the vault open. Allow notifications for the lock notice. Android can delay delivery during sleep. The [app lock](settings.md#app-lock) has its own timer.

**Settings → Vaults → Block screenshots in vaults** is on by default. Luna conceals protected vault views in Recents and when they lose focus. Android can still preview an ordinary folder when another tab contains an unlocked vault.

- To capture a folder or viewer that permits it, choose **Folder actions → Vault → Allow screenshots temporarily**. In [Explorer actions](settings.md#explorer-actions), this control is named **Vault screenshot permission**. Check for **Screenshots allowed** in the header before capturing. Leave the vault, lock it, background Luna or choose **Block screenshots again** to restore protection.
- Password prompts and protected LunaLockbox tag screens still block capture. Vault video frames remain hidden even if you can see the controls.
- Text selection in a vault uses an in-memory clipboard. Luna asks the keyboard to disable personalized learning. Your active keyboard and enabled accessibility tools can still read text you edit.

[Back to vault formats](#file-vaults)

## LunaCrypt

Use [LunaCrypt](https://github.com/LunaFOSS/lunacrypt) for a single local file you can also open with the desktop CLI.

1. Choose **Settings → Vaults → LunaCrypt → Create LunaCrypt vault** and pick the destination. Keep `Vault.luna` or enter another valid filename. Tap local `.luna` files to open them directly. For other names use **Open LunaCrypt vault**.
2. Choose the data capacity and cipher. Luna offers **XChaCha20-Poly1305**, **AES-256-GCM-SIV** and **Cascade**. Enter and confirm the password. Check the advanced options below before creating the vault.
3. Allow room for two catalog copies and encryption overhead. Luna asks for confirmation if the full container would exceed 25% of available space and blocks creation at 90% or more.
4. On a later unlock, choose **Read-only** to browse, view or copy out files. Open for writing to import, rename, move or edit. If the header changes, Luna asks for the password again even with a saved login.

In **Advanced options**, choose a chunk size from 4 KiB to 16 MiB (default 64 KiB) and set the capacity of each catalog copy. Leave the catalog field empty for automatic sizing. **Fill with random data** writes all space after the headers at creation, taking extra time and disk space.

For the new vault’s Argon2id settings, consider every device that will open it. Each device needs enough free memory to unlock it. Lower memory or pass counts also reduce the work required to try a password.

| Setting | Default | 32-bit build | 64-bit build |
| --- | --- | --- | --- |
| Memory | 64 MiB | 8 MiB to 1 GiB | 8 MiB to 4 GiB |
| Passes | 3 | 1–32 | 1–128 |
| Lanes | 4 | 1–32 | 1–32 |

Open **Folder actions → Vault → Vault details** to check the container path, access, space usage and encryption settings.

- **Free space** measures unused data capacity inside the container. Adding or replacing a file needs enough contiguous space for the new contents, so the total alone can be misleading.
- **Catalog usage** tracks room for entries. A collection of many small files can run out of catalog space first. Both capacities are fixed. If you outgrow one, create a larger vault and copy the collection while both are unlocked. Check the new vault before retiring the original.
- If **A header or catalog copy needs repair** appears, preserve a backup of the closed container before attempting recovery. **Vault details** only reports the condition.

Luna checks a deletion selection in one vault and removes it in a single catalog update. A change to the catalog during the check stops deletion. After an interruption, reopen and inspect the selection before retrying. Deleting entries can leave old encrypted data in the container.

## gocryptfs

Choose **Settings → Vaults → gocryptfs**. Pick an empty local directory to create a volume or the directory containing `gocryptfs.conf` to open it. From inside the folder you can also use **Folder actions → Vault → gocryptfs vault**. Enter the password and choose **Create** or **Unlock**.

Luna opens password-protected forward volumes using AES-GCM, AES-SIV or XChaCha20-Poly1305. New volumes use AES-GCM and encrypted names. On storage that cannot publish a new name atomically, imports write to an exclusively created destination. **Folder actions → Vault → Vault configuration** shows a read-only copy of the configuration used to unlock the volume.

The encrypted directory still reveals layout and file sizes. A volume created with `PlaintextNames` also exposes filenames. A person with write access to the directory can delete or roll back encrypted files. See the [gocryptfs threat model](https://nuetzlich.net/gocryptfs/threat_model/).

## Cryptomator

Choose **Settings → Vaults → Cryptomator**. Luna supports password-protected format 8 vaults using `masterkey.cryptomator` with `SIV_GCM` or `SIV_CTRMAC`. New vaults use `SIV_GCM`.

- **Local** opens the folder picker. Select an empty writable folder to create a vault, or select the folder containing both configuration files. In that folder you can also choose **Folder actions → Vault → Cryptomator vault**.
- **WebDAV** takes the vault folder’s HTTPS URL and Basic authentication credentials if required. Use literal spaces or `%20` in folder names. For a new vault, prepare an empty folder on the server first.
- **S3** needs the region, bucket, folder prefix and access keys. Supply the session token for temporary credentials. Leave the endpoint blank for AWS or enter the HTTPS endpoint of a service supporting path-style requests. For a new vault, choose an empty prefix in an existing bucket.

For remote storage, select **Existing vault** or **New vault**. Enter the vault password separately from the server login, then choose **Unlock** or **Create**. **Folder actions → Vault → Vault configuration** in the open vault shows a read-only copy.

### WebDAV certificate review

If Android cannot verify a certificate, choose **View certificate** for details and the full PEM. Compare the SHA-256 fingerprint with a trusted copy from your server or administrator. Cancel if you cannot confirm it.

- **Trust for this session** lasts until the vault locks.
- **Remember approval** accepts that exact certificate for the same HTTPS host and port. WebDAV folders, Cryptomator and LunaLockbox share remembered approvals.
- In **Settings → Vaults → Cryptomator → WebDAV → Remembered certificate approvals**, inspect or forget a certificate. Lock open vaults to end their existing sessions. You can export approvals and decide which to trust again during import.

### Troubleshooting remote Cryptomator vaults

| Symptom | What to check |
| --- | --- |
| HTTP 404 on unlock | Luna names the missing file. Point the URL directly at the DAV directory containing both `vault.cryptomator` and `masterkey.cryptomator`. Check the DAV path in another client. |
| Sequential reads work but seeking or thumbnails fail | Seeking and thumbnails require byte-range GET support. A sequential read can use a regular GET. |
| WebDAV writes or replacements fail | Writes require class 2 locking. For a new file, Luna can check its original encrypted header under the lock when a server such as Apache reports a weak ETag. Replacing an existing file requires a strong ETag. |
| S3 uploads or deletions fail | Check conditional PUT and DELETE support. Luna uses one PUT per encrypted object. On AWS, allow for encryption overhead within the [single PUT limit](https://docs.aws.amazon.com/AmazonS3/latest/userguide/upload-objects.html). |
| A deletion reports unexpected vault metadata | Unexpected files in encrypted storage can stop deletion to protect the remaining files and directory metadata. Check the vault in its original client before retrying. Avoid deleting unfamiliar encrypted objects by hand. |

[Back to vault formats](#file-vaults)

## LunaLockbox

[Tag search](#search-lockbox-tags) · [Gallery](#browse-matching-images) · [Bulk changes](#edit-and-move-lockbox-results) · [Imports](#import-files-and-tags) · [Tag export](#updating-and-exporting-existing-tags) · [Maintenance](#lockbox-maintenance)

[LunaLockbox](https://github.com/LunaFOSS/lunalockbox) stores file paths and tags in an encrypted catalog. You can search across the entire collection, inspect a photo’s tags, then move all matching files to a different folder in the vault. The files stay in their original folders until you choose an operation that changes them.

<p align="center">
  <a href="../.github/images/lockbox-options.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/lockbox-options.png">
    <img src="../.github/images/lockbox-options.png" width="39%" alt="Local, WebDAV and SMB storage with gallery and write defaults for LunaLockbox"></picture></a>
</p>

Open **Settings → Vaults → LunaLockbox** and select the storage location. Use a dedicated empty folder for creation. To unlock an existing vault, point Luna at the folder containing `head.llb`. New vaults offer **XChaCha20-Poly1305**, **AES-256-GCM-SIV** and **Cascade**.

| Storage | What to enter | Before enabling writes |
| --- | --- | --- |
| Local | Browse to a directly accessible directory without symbolic links. You can also use **Folder actions → Vault → LunaLockbox vault** there. | Luna protects the backing folder from changes through Explorer while the vault is open. |
| WebDAV | An HTTPS location such as `https://server/dav/vault/`. See [WebDAV certificate review](#webdav-certificate-review). | The server must provide strong ETags, immediately consistent reads and atomic conditional writes. |
| SMB | An address such as `smb://server/share/vault/` and a named account. For a domain account, use `DOMAIN\user`. Luna requires SMB 3.1.1 with signing and encryption. | **SMB writes are experimental.** They require exclusive creation, atomic renames and reliable flushes. |

For remote storage, choose **Existing vault** or **New vault**. Enter the server login separately from the vault password. Use the same protocol for all writers, including other apps. Incompatible servers can cause data loss. If you usually browse a remote vault and only occasionally add files, keep the default read-only access.

- **For this opening**, check **Allow writes for this session** at unlock. If WebDAV offers both anonymous access and a stored login, choose **Allow writes with saved credentials** for **Use saved credentials**. The anonymous access switch is independent. To create a remote vault, explicitly enable writes even if your default allows them. A new local vault opens for writing.
- **For future openings**, use **Allow LunaLockbox writes by default** in **Settings → Vaults → LunaLockbox**. Turn it on if you usually edit.
- **For one location**, tap the info icon beside **Tag list**. Under **Default access on unlock**, choose **Use global setting**, **Read-only** or **Allow writes**. The change applies at the next unlock. Check **Access** for the current session. Moving the folder or using a different account can change which default applies. Match the ID in **Vault details** to **Per-vault write defaults** in Settings to manage saved choices.

If you need to edit a vault that is already open read-only, lock it and reopen with write access. If you normally browse two vaults but edit only one, keep the global default read-only and choose **Allow writes** on the one you edit.

### Search Lockbox tags

From any unlocked Lockbox folder, tap **Search tags** below the path. An empty query with no filters lists every file in the vault. Use **Filters → Folder and subfolders** to narrow the search to one branch. Type a path relative to the vault root, such as `Photos/Trips`.

To build a search without typing operators, try finding winter photos that show either snow or ice, excluding drafts.

1. Open **Tag list** from a folder or **Browse tags** from a query. **Find a tag** narrows the displayed list by part of a tag or namespace, ignoring case. Sort by count or name. Typing here only filters the tag list.
2. In the **All** column, select `winter`. Select `snow` and `ice` under **Any** and `draft` under **Not**. Tap a choice again to remove it.
3. Choose **In results** to see which tags occur on the matching files and how often. **All tags** restores vault-wide counts. Tap **Show** with the result count to see the files.
4. Try **Filters** to limit the results to JPEGs or a date range. Filters and selected tags apply to the whole typed expression. Clear them if a new search returns fewer matches than you expected.

<p align="center">
  <a href="../.github/images/lockbox-tags.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/lockbox-tags.png">
    <img src="../.github/images/lockbox-tags.png" width="32%" alt="Browse tags with winter required, snow or ice included and draft excluded"></picture></a>
  <a href="../.github/images/lockbox-filters.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/lockbox-filters.png">
    <img src="../.github/images/lockbox-filters.png" width="32%" alt="Filters for image extensions, file size, tag count, the Photos/Trips folder and modification dates"></picture></a>
  <a href="../.github/images/lockbox-syntax.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/lockbox-syntax.png">
    <img src="../.github/images/lockbox-syntax.png" width="32%" alt="Search syntax help with examples for required tags, alternatives, exclusions and groups"></picture></a>
</p>

Back follows your route. If you opened **Tag list** from a folder, Back returns there. If you came from a query, Back returns to the query.

As you type in **Tag query**, tap a suggestion to complete a tag with the correct case and quoting. Results update while you type. **Search** dismisses the keyboard. Use **×** in the field to clear the typed expression while retaining the other conditions. Tap a selected tag below it to remove that condition or **Clear search** in the toolbar to reset the text, selected tags and filters together.

Tap **Search syntax** for examples. **Tapping an example replaces the current query and filters.** Tags match exactly and are case-sensitive. A space or an explicit `AND` requires both terms. You can use `|` for OR. AND takes priority over OR, and parentheses group alternatives.

| Enter | Find |
| --- | --- |
| `winter (snow OR ice) -draft` | Winter files with either snow or ice and without draft |
| `-(draft OR archived)` | Every file except drafts and archived files |
| `artist:lee rating:safe` | Both exact tags, including their namespace prefixes |
| `folder="Family trips/2025" ext:jpg` | JPEGs under this path, including its subfolders. Extension matching ignores ASCII case. |
| `name="Snow day.jpg"` | This exact filename in any folder |
| `size:0` | Empty files. For size comparisons use `=`, `<`, `<=`, `>` or `>=`. |
| `size:>=2MiB size:<10MB` | Files at least 2 MiB and smaller than 10 MB. Use whole numbers in bytes, KB to TB or KiB to TiB. |
| `modified:>=2025-01-01 modified:<2026-01-01` | Files with a recorded modification date in 2025, using UTC |
| `tag="blue sky" -tag="series_(雪)"` | An exact multi-word tag, excluding a tag with punctuation |
| `tag:OR tag:ext:pdf` | Literal tags called `OR` and `ext:pdf` |

Inside quotes, spaces count. Escape a double quote with `\"` and a backslash with `\\`. Use `tag:` for literal operator words or tags starting with `ext:`, `size:`, `modified:` or `tag:`. A query including its filters can use up to 64 KiB, 256 tokens and 16 levels of parentheses.

**Filters** also offers **Tagged**, **Untagged**, minimum and maximum tag counts, and up to 100 extensions separated by spaces or commas. Tap a file type to add its extensions in one go. You can also enter an **Exact filename**. Size and date bounds in the form include both endpoints. Files with no recorded date drop out of date searches. Tap **Apply** to use the filters or **Clear filters → Apply** to remove them.

To find photos that still need labels, start with an empty search, select **Untagged** and the image extensions in **Filters**, restrict the folder if needed and tap **Apply**. Use **Sort results** to switch from path order to **Newest first**. You can also sort by name, oldest first or size in either direction.

### Browse matching images

Switch between list and grid while searching. In gallery view, tap the up arrow beside the result count to collapse the search controls and the down arrow to restore them. To start there, enable **Settings → Vaults → LunaLockbox → Open Lockbox searches in gallery view**.

Search and counts use the unlocked catalog on your device. On a remote vault, list view reuses any cached thumbnails without requesting new ones from the server. Gallery tiles and image previews can fetch encrypted data. Check [vault previews](#vault-previews) if you want to limit downloads.

- In **Grid view**, tap a tile to open the file. Tap its folder icon for **Go to location**. In **List view**, tapping the row takes you to the containing folder.
- Tap the info icon in either view for **File details**. Choose **All**, **Any** or **Not** beside the file’s own tags to refine your current search, or use **View image** to open a photo. Write access also gives you **Edit tags** here.
- Open an image and swipe through the matching images. If an edit makes a photo stop matching, it drops out of this gallery. Tap the tag strip for the full list. When screen capture is allowed in an ordinary vault viewer, the strip can simply say **Tags** to keep the labels off the image. The expanded list is protected.
- **Compact** shows tags side by side and switches to tag selection. **List** restores separate rows. Save any pending edits first so you can switch modes.
- To find more pictures like the current one, choose **Select tags** if needed, tap the labels you want and choose **Search**. You can select up to 256 labels, subject to the query size limit. The new search requires all of them. Back returns to the image.

### Edit and move Lockbox results

For a single file in a folder, select it and choose **Lockbox tags**. In the image viewer, expand the tags. If you’re in selection mode, switch to **Edit tags** in a writable vault. Uncheck unwanted tags, enter new labels and save. Each label can use 1 to 4,096 UTF-8 bytes and cannot contain control characters.

When editing or importing, choose **Split by → Spaces** or **Commas**. You can switch after pasting. Each new editor starts with **Spaces**.

| Paste | Split by | Result |
| --- | --- | --- |
| `winter snow tag="blue sky"` | Spaces | `winter`, `snow`, `blue sky` |
| `winter, snow, blue sky` | Commas | The same three tags |
| `tag="blue, sky", winter` | Commas | `blue, sky` and `winter` |

This choice only affects the entry field. Search expressions and manifest files keep their own syntax.

For several files, long-press a result or choose **Select all** to act on matches across folders. Tap individual files to exclude them. **Select none** clears the selection. Back exits selection mode. **Copy**, **Share** and applicable tools under **More** are available even in a read-only vault. [Vault sharing rules](#sharing-vault-files) apply. In the image viewer, **More** acts on the image currently displayed.

With write access, use the following actions. Tap **Review** for a move or tag change, then check the count and paths before applying the batch.

| Action | Effect |
| --- | --- |
| **Edit tags** | Check **Current tags** and tap a file to view all its labels. Add, remove or replace tags. Choosing **Replace tags** with a blank list clears every tag on the selection. |
| **Move** on the Lockbox selection bar | Choose a destination inside this vault. You can keep or change tags in the same step. Path conflicts stop the batch. |
| **More → Move via clipboard** | Return to the file browser, choose a destination and paste. Copy uses the same internal clipboard. Locking clears it. |
| **Rename** | Rename a single file in its own folder. |
| **Delete** | Remove the selected files from the catalog. Recovery requires a backup. |

For example, moving `Trips/Day 1/Lake.jpg` to `Portfolio` with the Lockbox **Move** action gives you `Portfolio/Trips/Day 1/Lake.jpg`. Turn on **Flatten folders** to get `Portfolio/Lake.jpg`. If two matches share a filename, preserve their different paths or rename one before flattening.

#### Move a group and label it at the same time

1. Search for `folder="Trips" winter -draft`, check the result count and choose **Select all**. Deselect any exceptions.
2. Tap **Move**. Enter `Portfolio` in **Destination folder** or tap the folder icon and filter the available folders by name. Leave **Flatten folders** off to preserve paths.
3. Switch from **Keep tags** to **Add tags**. Enter `portfolio` and tap **Review**. Check the source and destination paths, then tap **Move**. This changes the files’ actual locations in the vault.
4. Search for `folder="Portfolio" portfolio` to check the results.

To put files directly at the vault root, leave the destination blank and enable **Flatten folders**. In [Explorer actions](settings.md#explorer-actions), the in-vault **Move** command is called **Move within Lockbox**. Copies within the same vault carry their tags. Copies outside it leave those tags behind.

If a batch stops because a file changed, rerun the search and review a fresh selection. For a very large batch, filter by folder and process one branch at a time. For an unconfirmed save, see [recovery after an interruption](#lockbox-maintenance) before retrying.

### Import files and tags

For an ordinary import, use the [vault import picker](#import-and-move-vault-files). To bring in a collection with prepared labels, use **Tag options…**. This route copies files and keeps the originals even when Move is your normal import default.

1. Enter the destination in a writable Lockbox. Choose **Folder actions → Import files and folders**. Select a single directly accessible local file or folder. If **Tag options…** is missing, check the source, selection count and write access.
2. Open **Tag options…**. Review the filename or new folder name. A folder import includes hidden files and folders unless you exclude them. Empty folders are skipped.
3. For an individual file, enter tags directly. For a folder, enter **Tags for all files** or use **Tag manifest → Choose manifest…** to supply tags per file. Choose a separate UTF-8 file outside the source folder. Match each path exactly, relative to the folder you selected.
4. For a manifest, choose **All files, unlisted files untagged** to include every eligible file and skip unmatched rows. **Listed files only** copies just the matches. **Require exact coverage** requires a one-to-one match between files and rows.
5. Tap **Preview import** to check counts, unlisted files, unmatched rows and skipped items. Use **Change options** to correct the plan or **Continue** to review import options and queue the copy. Keep the inputs unchanged until it finishes.

If you already have a folder manifest, you can also choose **Tag manifest…** directly beside **Tag options…** in the import picker. Attach the file, then tap **Import** to open the same options with the manifest selected.

**Treat manifests as private.** They contain plaintext filenames, paths and tags. Store them outside the source, vault and sync folders.

Suppose you select `Pictures/Iceland`, which contains `Lake.jpg` and `Day 2/Snow.jpg`. Save the following as `Iceland.jsonl` outside `Iceland`. Leave the name of the selected folder out of both paths.

```jsonl
{"path":"Lake.jpg","tags":["landscape","blue sky","artist:lee"]}
{"path":"Day 2/Snow.jpg","tags":["winter","snow","series_(雪)"]}
```

Use each matching path once. Separate folders with `/` and omit leading or trailing slashes. Avoid empty path components, `.`, `..` and the reserved name `head.llb`. Each row can have up to 65,535 tags before Luna removes repeated labels. The file extension determines the layout.

| Format | Layout |
| --- | --- |
| `.jsonl` | One object per line with a `path` string and an array of `tags`. Use `[]` for an empty tag list. |
| `.json` | An array of the same objects or a map such as `{"Lake.jpg":["landscape","blue sky"]}` |
| `.csv` or `.tsv` | One path followed by one tag per column. For example, `Lake.jpg,landscape,blue sky`. Spaces in nonempty cells count. Quote cells containing the delimiter. |
| `.txt` | A path, one tab character, then space-separated tags. Use `tag="blue sky"` for a phrase. |

#### Troubleshooting an import

- **Line 1** — Check the extension and first path. JSON Lines expects one complete object on each line. In a text file use an actual tab. In a spreadsheet, omit the header or use exactly two unquoted column headings, `path` and `tags`. The reader also accepts `tag` in place of `tags`.
- **Missing matches** — Check the selected root folder, capitalization and the hidden-file switch. **Exclude hidden files and folders** skips names starting with a dot, including everything inside a hidden directory.
- **Skipped items** — The folder importer expects regular files and directories. **Listed files only** can skip unsupported entries such as symbolic links. Review the skipped counts before continuing.
- **Too many files or tags** — A folder import has a 32 MiB planning budget for paths and tag data. A smaller manifest can exceed it because the plan includes the scanned directory tree and each tag assignment. Split the source by subfolder and make each manifest relative to its new source.

### Updating and exporting existing tags

**For files already in the vault**, open the folder that paths in the manifest start from. Choose **Folder actions → Vault → Import tags into this folder**. Select **Add tags**, **Remove tags** or **Replace all tags** for matching files. Enable **Require every row to match** to stop if a row has no file. Files without rows keep their existing tags. Preview the results and confirm the number of files to change.

**Export vault tags** in the same menu writes the paths and tags for the entire vault as unencrypted JSON Lines. Choose a new local filename outside the vault. To reuse this export, import at the vault root with the same file paths.

### Lockbox maintenance

Tap the info icon beside **Tag list** or choose **Folder actions → Vault → Vault details**. Check the format, cipher, storage, current access, file and folder counts, total content size, distinct tag count and numbers of tagged and untagged files. **Browse tags** opens the list from here. Scroll down to **Vault tools** for maintenance.

- **Verify vault** reads and authenticates the catalog pages and files. A remote check may download the entire vault.
- **Save checkpoint** creates a `.pin` file. Keep a trusted copy outside the vault. Select **Use trusted checkpoint…** on the unlock form to check this snapshot or up to 256 subsequent changes. Keep a separate backup of the actual data.
- **Extract folder** queues an unencrypted copy. Tap **Entire vault** to select a smaller folder if needed. Use **Choose destination…** to pick a local folder, enter a new folder name and tap **Extract unencrypted**. Luna restores recorded modification times where supported. Choose **Verify extracted files** if needed. An interrupted extraction may leave partial files outside the vault. Export tags separately.
- **Change vault password** requires write access. It locks the vault and removes the saved sign-in. Existing backups still use the old password. The master key stays the same. If the password may have leaked, create a new vault.
- **Reclaim space** finds unused encrypted objects left after changes or deletions. Stop other clients and sync tools. For a local vault, enter the vault password. Use **Preview cleanup** to check unused objects, their size and any deferred items. Deletion requires write access, a trusted checkpoint for this exact state, confirmation of a separate verified backup, and exclusive local locking or conditional remote deletion. Review the preview before choosing **Delete unused objects**. After remote cleanup, save a fresh checkpoint.

A folder inferred from file paths disappears when emptied and reopened. Luna keeps folders you explicitly create by using encrypted zero-byte marker files. Other clients may show these as `.luna-directory-…` entries.

**If a save was interrupted**, stop writing and preserve the inputs, vault and previous trusted checkpoint. A timeout can mean the save succeeded but the reply was lost. Check **Operations**, reopen with the checkpoint, inspect the paths and tags, and run **Verify vault**. Follow the [Lockbox recovery instructions](https://github.com/LunaFOSS/lunalockbox/blob/7ddc5b1051da0f2e0cf73890d09b345cb515c3a6/SECURITY.md#after-an-interrupted-write) before retrying or reclaiming space.

---

[← Network storage and terminals](network.md) · [Back to top](#file-vaults) · [User guide](../GUIDE.md) · Next → [Documents, code and data](documents.md)
