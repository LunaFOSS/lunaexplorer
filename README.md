# Luna Explorer

An Android file manager for local storage, document providers, SMB shares, FTP/SFTP servers and Backblaze B2 buckets, built with Kotlin and Jetpack Compose.

Supports Android 8.0 (API 26) and later. Luna is in active development.


## Why Luna?

I've enjoyed Android file managers since the ES File Explorer days back in the 2010s, before switching to Solid Explorer and eventually MiXplorer. As privacy and open source software are important to me, however, I wanted an open source option with similar power and breadth of features as some of these more established options. I also wanted to be able to invest more into the features that I use most often and otherwise shape it around my workflows. Luna grew out of that need, and I hope others find it useful too.

Thanks to the developers of MiXplorer, Solid Explorer, Cx Explorer, the Fossify team, and developers of a huge number of other excellent file explorers for Android for their work and inspiration.

## AI Disclosure

I'm primarily a Python and Rust developer. I'm very new to Kotlin. I'm learning, but in the interim, Codex and Claude Code have contributed significantly to making this project possible.

## Features

- **Storage:** internal storage, removable drives, folders granted through Android's file picker, SMB 2/3 shares, FTP/FTPS and SFTP servers, Backblaze B2 buckets, and read-only WebDAV folders.
- **Navigation:** tabs, bookmarks, breadcrumbs, search by name, size, date and the text inside files, list and grid layouts, and folder-specific sorting.
- **File tags and comments:** label files and folders individually or in a batch, add comments in Properties, and search by tag or comment. Tags also work in virtual folders and stored procedures.
- **Virtual folders:** saved views across selected folders, with nested rules, a shared on-device index, optional full-text search and OCR, and Home and sidebar pins.
- **File operations:** queued copy and move with [optional SHA-256 verification](#transfer-verification), batch rename, drag and drop, conflict resolution, a recycle bin, and operation reports.
- **File vaults:** create and open local LunaCrypt containers and gocryptfs vaults, Cryptomator vaults on local storage, WebDAV or S3, and LunaLockbox vaults on local storage, WebDAV or SMB. Browse them in tabs and transfer files between a vault and other writable storage.
- **Settings:** search for a control by name, or choose which settings to export and import. In **Explorer actions**, choose and reorder actions for the folder and page menu, selection menu, selection bar, **More**, the file viewer and the Lockbox selection bar and menu. Tap section headings to expand or collapse long menus. For the folder and selection menus, you can create, rename and reorder sections, move actions between them and set which sections start collapsed. **Lock vault** stays accessible when browsing a vault.
- **Stored procedures:** saved sequences of file operations, Home and Sidebar bookmarks for quick runs, multiple sources, filename patterns, conditional steps, schedules, run history, and optional result notifications.
- **Archives:** browse and extract archives, with filename detection for older Japanese ZIPs. Create ZIP, TAR, GZIP and XZ archives, including encrypted ZIP files. When a ZIP folder already exists, **Merge** replaces matching files and keeps unrelated files. **Keep both** uses a new name.
- **Viewers and editors:** images, PDF, EPUB, Markdown, RTF, DOCX/PPTX previews, text and code editing with find and syntax highlighting, and a searchable hex viewer. In another app’s **Open with** menu, choose a Luna Explorer viewer such as **Luna Explorer · Media viewer** to open an attachment or **Save with Luna Explorer** to keep a copy. Apps that use Android’s sound picker can offer **Luna Explorer · Sound picker** for alarms, ringtones and notifications. Configure these choices in **Settings → Open with Luna**.
- **Photo editing:** open a still photo and choose **Edit photo** to crop, rotate, flip, adjust brightness, contrast, and saturation, draw, or add text. Set the brush color and size or use the eraser to remove part of a drawing. Move text and choose its color, size, font, bold, and italic. Pinch or double-tap to zoom, or use **Fit** and **1:1**. The editor supports images up to 320 MP, loads original pixels on zoom for supported formats, and shows the output dimensions for large photos. Large JPEGs and non-interlaced PNGs can export a full-resolution PNG copy with drawing and text applied.
- **File conversion:** select a supported file and choose **More → Convert file**. Export images to PNG, JPEG, WebP, BMP, or TIFF. Convert audio or extract a video’s audio track to FLAC, MP3, WAV, or M4A. Luna copies the encoded audio when it fits the output format. PCM audio can also convert between WAV, AIFF, and AU. Convert tables between UTF‑8 CSV, TSV, and JSON arrays of string rows, or subtitles between SRT and WebVTT. **More → Reduce file size** can recompress an image at its original dimensions, resize it, or do both. Lock the aspect ratio to fill in the other dimension automatically. **Preview** shows the encoded image and its measured size before saving. Tap the image to open the full-size zoomable preview.
- **Text from images:** choose **More → Copy text** in the still image viewer. Select a region or use the whole image, then copy the recognized text. Recognition uses Luna’s bundled on-device English model.
- **Media metadata:** edit common fields or clear EXIF, location, XMP, IPTC, comments, and color profiles in JPEG, PNG, and WebP. Select several photos to apply the same changes and save copies in one folder. Ultra HDR JPEG cleanup preserves the gain map and its rendering data. **Share without metadata** in **More** asks which metadata to remove before sharing copies. MP4 and MOV cleanup removes container tags and copies the encoded media streams, which may contain embedded metadata.
- **Photoshop:** preview PSD and PSB files under 2 GiB with a supported saved composite or renderable layers. Use **1:1** for original pixels and search nested layers with thumbnails. On large documents, zoom sharpens the center first and renders dense stacks in smaller strips at the requested resolution. Solo a supported layer or folder, preview visibility and opacity, compare with the original, or export the canvas as a full-resolution PNG. Tap **Full screen** to expand the current preview. Back returns to the layer controls. Rename layers in supported files while preserving their image data. Compatible 8-bit RGB raster documents also support saving visibility, opacity, blend modes, and reordering within folders. Undo and redo edits, then save a layered copy.
- **SVG:** preview SVGs offline with local content only.
- **Media:** audio and video playback, configurable video exit behavior, picture in picture, background play, track selection, external subtitles, embedded text subtitle viewing, playback speed, and subtitle appearance controls. Ordinary dialogue uses Luna’s caption appearance. Authored ASS and SSA effects use libass with animations, drawings and Matroska font attachments.
- **Terminal:** interactive SSH and local Android shells, terminal sessions alongside the browser, opening a shell in the current folder, and inserting selected file paths.
- **Tools:** storage analysis, duplicate detection, installed-app inspection, APK extraction, package installation, checksums and file metadata.
- **Appearance:** light and dark themes, accent colors, colorful icons, adjustable sizing, and a tablet sidebar.

## Diagnostics

Luna does not send analytics or crash reports. **Settings → Local logging** lets you record a local log and choose whether to copy or save it. Recording is off by default.

Luna uses native renderers for the terminal, document previews and subtitles on all supported Android versions. On Android 9 and later, Luna also blocks Android System WebView from starting in its process, including through a library. This prevents WebView’s own crash reporter from starting. [Android WebView reporting](https://developer.android.com/develop/ui/views/layout/webapps/webview-privacy)

When an EPUB chapter references external content, the reader shows the addresses and asks which to load. **Keep offline** reads the packaged content. Approval lasts until you close the book.

## Build

Requirements:

- JDK 21 or 25.
- Android SDK Platform 37.0 and Build Tools 36.0.0.
- Android NDK 30.0.16248370, CMake 3.22.1, and Go 1.26.0 or newer for the local terminal PTY and the gocryptfs backend.
- Rust 1.89 or newer with the `aarch64-linux-android`, `armv7-linux-androideabi`, `i686-linux-android`, and `x86_64-linux-android` targets for the LunaCrypt and LunaLockbox backends.
- GNU Make and a POSIX shell for the audio converter.
- Android Studio compatible with Android Gradle Plugin 9.4.0, or the Android command-line tools.

The Gradle wrapper is included. Set the SDK location through Android Studio, `ANDROID_HOME`, or an untracked `local.properties` file:

```properties
sdk.dir=/path/to/Android/Sdk
```

Build a debug APK:

```sh
./gradlew :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. On Windows, use `gradlew.bat`. No API keys, server setup or application account is required to build or use local storage.

For an optimized APK signed with your machine's debug key:

```sh
./gradlew :app:assembleRelease -PsignReleaseWithDebugKey=true
```

The test APK is written to `app/build/outputs/apk/release/app-release.apk`. Release builds are unsigned by default; see [release signing](CONTRIBUTING.md#release-signing) for distribution builds.

For signed APKs attached to draft GitHub Releases, follow the [GitHub release setup](CONTRIBUTING.md#github-releases).

## Storage access and compatibility

Luna can request all-files access for shared storage or use individual folders granted through Android's file picker. It does not require root access. Android's restrictions on other apps' private data and protected folders still apply.

New tabs open in the current folder with their own copy of the original tab’s Back and Forward history. Turn off **Settings → Advanced → Navigation → New tabs inherit history** to start with just the current folder.

When you open an archive from another app, its name starts the path in Luna. To extract selected items, choose **Extract**, open the destination folder and tap **Extract here**. Use **Extract, keep** to keep the same selection ready for another destination.

When creating or extracting an archive, **Verify (SHA-256)** checks the new archive or extracted files. The paste bar keeps your choice when you pick another destination. If a vault is involved or you choose to delete the originals, Luna rejects archive entries it would have to skip. Even with verification off, Luna checks for changes to the sources and saved files before deleting originals.

In split screen, drag one or more files from Android’s Files app or another compatible app onto a folder or folder tab in Luna. Drop on empty space or a file to use the current folder. Review the names and tap **Save** to copy the files. The originals stay in the sending app. Folder imports and files the sender can’t grant access to are unavailable, including some files under `Android/data`.

To drag out of Luna, long-press a file in shared storage or an Android-granted folder and drag it into a compatible app. If the selection includes a vault file, a normal drag stays inside Luna. Choose **Selection actions → Drag to another app → Allow once**, then hold and drag the handle. Luna asks every time, before preparing any file links. Vault access is read-only and expires after inactivity or when the vault locks. The receiving app can keep copies it has already read.

Under **Settings → Document provider**, enable **Serve folders to other apps** and add the folders you want to show in Android’s file picker. When another app asks where to save a file, you can choose a writable subfolder such as **Download** inside a shared storage volume. The picker doesn’t offer to save or overwrite files in folders accessible only through Shizuku.

Choose **Add a folder → Browse** to select an SMB share, an FTP, FTPS or SFTP folder, a Backblaze B2 bucket, a WebDAV folder or a subfolder on any of them. Save the connection in **Settings → Network** first. Network folders start read-only. Tap a listed folder to change its name or turn off **Read only**. WebDAV stays read-only. File vaults are excluded.

Listing the available folders in Android’s picker doesn’t connect to the servers. If a connection needs locked credentials, unlock them under **Settings → Credential vault** and reopen the folder. If you change the server or account identity, add the folder again.

For network edits, Luna keeps a private working copy and queues the upload when the other app closes the file. Check **Operations** for the result. Luna checks for changes to the original before replacing it. An interrupted save of a new file can leave an empty file on the server.

If another app opens a PDF in Luna, choose **⋮ → Save as…** in the viewer to keep it. You can also select **Save with Luna Explorer** directly from Android’s **Open with** menu. Choose a destination and edit the filename before saving. A PDF named `attachment.tmp` is suggested as `attachment.pdf`. After you confirm, Luna keeps a temporary copy of the incoming attachment in private storage while the save is queued or waiting for a filename conflict to be resolved. Luna removes that copy when the operation finishes or is cancelled.

**Save with Luna Explorer** is also available in Android’s **Share** sheet. Share one or more files, choose a folder or unlocked vault, and review their names. Luna prepares the whole batch and queues it as one copy operation. Choose **Pin for Save with Luna** in a folder bookmark’s menu to put it at the top of the destination picker. Tap a favorite to go straight to filename review. Manage pins in **Settings → Open with Luna**.

When you drop or share files into an unlocked vault, Luna encrypts the temporary copies and keeps their keys in memory. Keep the vault unlocked until the copy finishes. If the vault locks or Luna’s process stops, drop or share any unfinished files again.

When an app offers a choice of file import pickers, choose **Pick with Luna** to browse Luna’s storage, bookmarks and search. Select the files and choose **Open** to return them to the app. Select files across folders when the requesting app supports multiple selections.

In **Luna Explorer · Sound picker**, choose **Browse files…** to pick your own audio from Android’s file picker. **Use sound** saves a copy in the device’s shared `Alarms`, `Ringtones`, or `Notifications` folder. Select **Verify (SHA-256)** to check the saved copy. Apps that require system sounds may reject files chosen with **Browse files…**.

Android 11 and later close `Android/data` and `Android/obb` to file managers. In `Android/data`, **Open in system files app** opens the parent `Android` folder so you can tap **data**. Elsewhere, Luna requests the current folder. To request a separate Files window each time, turn on **Settings → Advanced → Navigation → Open system Files in a new window**. This is off by default.

With [Shizuku](https://shizuku.rikka.app/) installed and running, Luna can optionally browse and edit these folders through a small helper that Shizuku runs as the adb shell user (Settings, Storage access). The helper is part of Luna, runs only while Luna does, and touches nothing outside those folders.

**Settings → Credential vault** lists saved SMB, FTP and WebDAV passwords, SFTP and SSH credentials, B2 application keys, and remembered file vaults. You can edit an individual connection or forget its saved credential. The device-authentication switch on this page applies to network account credentials. Network thumbnails use a download budget set per provider, with a default of 25 MB per thumbnail. B2 folder listings are saved on the device and read again only on refresh; they can be cleared under Settings, Network, Backblaze B2.

FTP supports anonymous or password login, with plain FTP or explicit/implicit TLS. SFTP supports passwords and imported SSH private keys, including encrypted keys. Approve the server’s SHA-256 host-key fingerprint when adding a connection under Settings → Network. Both providers support uploads, downloads, folder creation, rename, move, delete and existing-file replacement. Replacements keep the previous file under a backup name until the new file is in place. FTP/FTPS asks for confirmation before overwriting or merging. FTP checks for name conflicts before uploading or renaming, but cannot prevent concurrent server changes between that check and the command.

In Backblaze B2, select a file and choose **Version history** to download a retained version or **Restore as latest**. A restore publishes a new version and keeps the retained history. You can select **Verify (SHA-256)** when confirming the restore. To find files hidden in a folder or its subfolders, use **Folder actions → Recover hidden files**. Recovery is available while B2 still retains an older version. [Backblaze file versions](https://www.backblaze.com/docs/cloud-storage-file-versions)

Backblaze B2 moves and renames copy files on the server. **Verify (SHA-256)** in **Rename** or batch rename reads both the original and the copy over the network before removing the original.

Open **Settings → Network → WebDAV → Add a WebDAV server** and enter an HTTPS folder URL. Leave **Username** empty for anonymous access. For Nextcloud, use the address ending in `/remote.php/dav/files/USERNAME/` and an app password. Luna stores the password in the Credential vault. Choose **Test connection** or **Save**. The server appears in Locations for read-only browsing and copying out. [Nextcloud WebDAV setup](https://docs.nextcloud.com/server/stable/user_manual/en/files/access_webdav.html)

If Android cannot verify the certificate, use **Test connection** or **Review certificate** in the folder to see the SHA-256 fingerprint before approving it. **Trust for this session** lasts until Luna restarts. **Remember approval** applies to the exact certificate for that HTTPS host and port and is shared with Cryptomator and LunaLockbox. Inspect or forget remembered approvals under **Settings → Network → WebDAV**.

Open **Terminal** from Home or the folder menu for a local shell or an SSH session. SSH accounts share SFTP's saved credentials and trusted host keys; add or edit them under Settings → Network → SSH. Testing an account there checks SSH authentication without requiring an SFTP subsystem. A plain SSH session starts the server's normal shell and does not use the account's file-browser root.

**Open terminal here** starts in the current local or SFTP folder. **Files** returns to the browser with the session still open; open Terminal again to resume. Select files and choose Open terminal here to make **Insert paths** available, or use **Insert cd** to prepare a folder change. These insert shell-quoted text without pressing Enter. Folder launches require a POSIX `sh` on the server and then open the configured login shell; control characters in inserted paths use dollar-single-quote syntax, supported by Bash, Zsh and Android's shell. An SFTP server using a separate chroot namespace may expose paths its SSH shell cannot open.

The terminal supports full-screen programs, colors, scrollback, selection and clipboard paste, hardware keyboards, and an extra-key row with Ctrl, Esc, Tab, arrows and function keys. Active sessions use a foreground service while you switch apps; its notification returns to the terminal or disconnects it. Closing the terminal or removing Luna from Recents disconnects the session. Remote tmux or screen can keep server-side work alive across a disconnect.

**Keyboard** opens the keyboard explicitly. **Tap for keyboard** controls whether tapping terminal space opens it, and **No suggestions** disables keyboard suggestions and corrections by default. Both settings are also under Settings → Terminal and are included in settings export and import.

The local shell shows the full working directory above a separate `$ ` prompt, keeping command editing consistent from the first prompt onward.

The local shell runs `/system/bin/sh` as Luna's app user, with the tools Android supplies. It has Luna's storage permissions, not root or Shizuku privileges, and is not a Linux distribution. Commands entered in either shell execute directly; they do not use Luna's operation queue, verification or recycle bin. Returning to files refreshes the listing.

### Transfer verification

**Verify (SHA-256)** is off by default for faster transfers. Turn it on to have Luna read back the saved file and compare its SHA-256 hash with the hash calculated while writing. This can catch corruption that size checks miss. For uploads, it can mean downloading the whole file again. Renames and moves handled in place by the storage provider skip this step.

Enable **Settings → Advanced → Operations → Verify transfers by default** to preselect it. You can change it on the paste bar, when choosing **Copy** or **Move** after a drop, in archive and vault import dialogs, or when reviewing filenames for saves and exports. For APK extraction and settings exports, use the destination picker.

Queued transfers keep your choice through conflict resolution. For drops, **Remember for this session** also remembers the verification choice. Transfers without an individual choice use the saved default.

With verification off, Luna still compares byte counts with known file sizes, checks for source changes before deleting originals and protects existing files during replacement. **Checking original** means Luna is looking for edits made since you opened the file. If a provider cannot report the saved size, Luna may need to count the saved bytes before removing or replacing an original. Vault storage also retains its own integrity checks. Luna reports interrupted operations and cleanup failures. Atomicity and recovery depend on the provider and filesystem.

Choose **Folder actions → Tools → Compare folders** and pick a second folder. Luna matches files by relative path and compares their sizes and modification times. Enable **Compare by SHA-256** to check file contents, including copies with different timestamps. Choose a direction and select the files to copy. **Verify (SHA-256)** checks the copies written by that transfer. Luna asks before replacing any files and checks the destination again before publishing each copy.

Choose **Create checksum manifest…** in **Properties** for a folder or selected items in the same folder. Open the resulting `.sha256` file in Luna, choose the folder to check, and tap **Verify** to see which files match, have changed, or are missing. To check one file, use **Choose file…** and tap **Verify**. If the manifest lists several files, select the entry to compare. This also works for renamed copies.

Select files or folders and choose **Edit file tags** to add or remove labels. Open **Properties** on one item to edit its comment. Search offers separate **Tag** and **Comment contains** fields. Labels match exactly, including case. Luna stores tags and comments by item location on this device and updates the location after a move or rename in Luna. A move outside Luna can leave the tags and comment at the old location.

### Virtual folders

Open **Manage virtual folders** from Home or the sidebar, or use **Settings → Virtual folders**. Add the folders Luna should index, then choose sources, exclusions and rules for each virtual folder. Rules can match names, file types, sizes, rolling dates, media details, indexed contents and tags. **Group by sort** adds sections for the chosen sort order. Pin a view to Home or the sidebar for quick access. Each result shows its original location. **Open containing folder** navigates there and selects the item. File actions affect the originals, and removing a virtual folder removes its saved definition.

Views read the on-device index while scans run. **Index status** shows progress, partial or unavailable sources, and the last scan time. Tap a source’s failure count to see the affected files or folders, the scan step and the reason. Refresh the source to collect details for failures recorded by older builds. Luna updates affected local folders after file operations and can periodically reconcile indexed folders while the app is running. **Refresh** checks all sources in that view. Remote sources and grants from third-party document providers are scanned only on request and contribute listing metadata. Settings export carries ordinary source settings and view definitions. Each device builds its own index. Vault sources and any virtual folders that use them belong to the current unlock session and are removed on lock.

Enable **Index file contents** per local source for supported text files, PDFs, DOCX, PPTX and EPUB. **OCR images and scanned PDFs** uses the bundled English model. PDF text matches can jump to their page. The index bounds document extraction and OCR work, and reports inputs it could only index partially. A virtual folder displays up to 5,000 matches in its saved sort order.

### File vaults

Open **Settings → Vaults → LunaCrypt** to create or open a local container with any valid filename. Luna suggests `Vault.luna` and opens local `.luna` files directly when tapped. Choose the capacity and cipher at creation. **Read-only** opens an existing vault for browsing, viewing, and copying files out. A writable vault supports edits, renames, moves, and imports using Luna's normal file operations. **Remember vault** saves the file location and an optional name in the Vault hub. **Save password** stores the credential in Luna's device-protected Credential vault. Device authentication is required to use it, and Luna asks for the vault password if the container header changes. Use **Bookmark vault** to add a Home or sidebar shortcut from the Vault hub or an open vault.

**Advanced options** sets the chunk size and the capacity of each catalog copy. The default chunk size is 64 KiB, and LunaCrypt chooses a catalog capacity when the field is empty. **Fill with random data** writes the entire space after the vault headers at creation, using more time and disk space. LunaCrypt containers have fixed data and catalog capacities. Adding or replacing a file requires enough contiguous free space for the new contents. The container file and the desktop [LunaCrypt CLI](https://github.com/LunaFOSS/lunacrypt) use the same format, including both single-cipher and cascade vaults. The container must be directly accessible in local storage.

**Advanced options** also sets Argon2id memory, passes, and lanes for the new vault. The defaults are 64 MiB, three passes, and four lanes. 64-bit builds support up to 4 GiB and 128 passes. 32-bit builds support up to 1 GiB and 32 passes. Both support up to 32 lanes. Creating or unlocking a vault requires enough available memory for the chosen setting. Lower memory or pass counts make each offline password guess cheaper.

Use **Folder actions → Vault → Vault details** inside an unlocked LunaCrypt vault to see its container path, access mode, storage usage and encryption settings.

When you delete a selection in one LunaCrypt vault, Luna checks the files and folders and removes them in one catalog update. If the catalog changes during the check, the deletion stops. If saving is interrupted, reopen the vault and check the selection before retrying. Deleting entries does not securely erase the old encrypted data.

Luna checks the full container size, including the catalog and encryption overhead, against available disk space. Creation requires confirmation above 25% and is blocked at 90% or more.

In the local folder containing `gocryptfs.conf`, choose **Folder actions → gocryptfs vault**. For a Cryptomator folder containing `vault.cryptomator` and `masterkey.cryptomator`, choose **Folder actions → Cryptomator vault**. An empty, writable local folder offers both formats and LunaLockbox for creation. Hidden files count when checking whether the folder is empty. Under **Settings → Vaults**, choose **gocryptfs** or **Cryptomator → Local** to browse for a folder. The picker identifies existing vaults and shows which folders can be selected. Use **New folder** to create and enter a directory. The encrypted folder must be directly accessible to Luna. An unlocked vault appears in Locations. Its tab, path bar and built-in viewers show a lock or a **Vault** label.

**[LunaLockbox](https://github.com/LunaFOSS/lunalockbox)**

Open **Settings → Vaults → LunaLockbox**. Choose a dedicated empty folder to create a vault, or the folder containing `head.llb` to open one. New vaults offer XChaCha20-Poly1305, AES-256-GCM-SIV and Cascade.

- **Local** requires a directly accessible directory without symbolic links. You can also open **Folder actions → LunaLockbox vault** inside the folder. Explorer protects the backing folder from changes while the vault is open.
- **WebDAV** uses HTTPS, for example `https://server/dav/vault/`, and shares certificate review and approvals with Cryptomator. Writes require strong ETags, immediately consistent reads and atomic conditional writes.
- **SMB** uses an address such as `smb://server/share/vault/`. Use a named account and SMB 3.1.1 with signing and encryption. Writes are experimental and depend on exclusive creation, atomic renames and reliable flushes.

Enter the server login separately from the vault password. Existing vaults open read-only by default. Change **Allow LunaLockbox writes by default** in **Settings → Vaults → LunaLockbox**. For one vault, open **Vault details → Default access on unlock** and choose the global setting, read-only or allow writes. The override follows the location and account. Moving a vault to a different location can change which default applies. You can manage overrides in the same settings page using the IDs shown in Vault details.

The default preselects **Allow writes for this session** the next time you unlock. You can change it at unlock time. Creating a remote vault always requires enabling writes explicitly. New local vaults open for writing. Use the same protocol for all writers, including other apps.

**Find and edit tags**

Tap **Search tags** or **Tag list** below the path in any unlocked Lockbox folder. Search covers the whole vault. **All** requires every selected tag, **Any** matches at least one and **Not** excludes each selected tag. **In results** limits tag counts to the current matches. **Filters** narrows the query by folder and its subfolders, filename, extension, size, modification date in UTC or tag count, including **Untagged**.

Try `folder="Family trips" (snow OR ice) -draft ext:jpg modified:>=2025-01-01` or tap **Search syntax** for examples. Tags are exact and case-sensitive. Enter `winter tag="blue sky"` for two tags. Quote punctuation the same way, as in `tag="example_(series)"`. Inside quotes, use `\"` for a quote and `\\` for a backslash. Each tag takes 1–4,096 UTF-8 bytes and cannot contain control characters.

Filtering and counts use the unlocked catalog on your device. Remote lists use cached thumbnails. Gallery view and previews can fetch encrypted data. Choose **Open Lockbox searches in gallery view** under **Settings → Vaults → LunaLockbox** to start there. You can switch between the two views while searching. In the gallery, use the up arrow beside the result count to collapse the search controls and the down arrow to bring them back. Tap a tile to open the file, the info button for details or the folder button to jump to its location. Back returns to the page that opened the tag list.

Open a matching image to swipe through just the matching images. Tap its tags for the full list. **Compact** shows tags side by side. Tap tags and choose **Search** to find files with all the selected tags. In a writable vault, choose **Select tags** to search from the list or **Edit tags** to make changes. Back from the new search returns to the image. In a folder, select a file and choose **Lockbox tags**.

When entering tags on an image, in a batch edit or during import, choose **Spaces** or **Commas** under the field. You can switch after pasting. With **Commas**, `tag a, tag b, tag_c` adds three tags. Use `tag="blue, sky"` to keep a comma inside one tag. Each new editor starts with **Spaces**. Search queries and manifests keep their own syntax.

Long-press a result or choose **Select all** to copy or share matches across folders, even in a read-only vault. Under **More**, you can check properties and use the tools available for that file type. With writes enabled, **Rename** changes a single file’s name in its own folder. While viewing an image, **More** acts on the image currently displayed.

**Copy** and **Move via clipboard** return to the browser. Navigate to the destination and paste. Luna keeps the selection on its internal clipboard and clears it when you lock the vault. **Share** follows the same vault confirmation rules as sharing from a folder.

In a writable vault, you can also make these changes to the selected results after reviewing the paths and count.

- **Edit tags** adds, removes or replaces tags. Scroll to **Current tags** to see each selected file’s tags. Tap a file there for its full list. Replacing with a blank list clears all tags. You can also select several files in a folder and choose **Lockbox tags**.
- **Move** changes the files’ paths inside the vault. It keeps their full paths under the destination unless you enable **Flatten folders** to keep only filenames. You can edit tags in the same move. Conflicting paths stop the batch.
- **Delete** removes the selected files from the catalog. Recovery requires a backup.

Tags live in the encrypted catalog. Copies within the same vault carry their tags. Copies outside it leave the tags behind.

**Import files and tags**

In a writable Lockbox folder, choose **Import files and folders**, select one local file or folder and tap **Tag options…**. Enter shared tags or, for a folder, choose a **Tag manifest…**. The folder import includes hidden files unless you enable **Exclude hidden files and folders**. Empty folders are skipped. **Preview import** checks the inputs and shows counts before uploading. **Continue** takes you to the import options. The originals stay in place.

Use a separate UTF-8 manifest with exact paths relative to the selected folder. For example, `tags.jsonl` can contain one object per line.

```jsonl
{"path":"snow.jpg","tags":["winter","blue sky","example_(series)"]}
{"path":"pets/cat.jpg","tags":["animal:cat","indoors"]}
```

Luna also reads `.json` arrays of those objects or path-to-tags maps, `.csv` and `.tsv` rows with a path followed by one tag per column, and `.txt` lines with a path, a tab and tags in the same syntax as the tag editor. Use each matching path once. Repeated labels are deduplicated.

By default, unlisted files are imported without tags and unmatched rows are skipped. Choose **Listed files only** to copy only matches or **Require exact coverage** to require a row for each file and a file for each row. If the folder import exceeds the 32 MiB planning budget for paths and tag data, split the collection into smaller folders with separate manifests.

For files already in the vault, choose **Import tags into this folder**. Paths are relative to the current folder. Preview the matches, then add, remove or replace tags on those files. Enable **Require every row to match** to stop on an unmatched path. **Export vault tags** writes every file’s vault-relative path and tags as JSON Lines. Reimport that file at the vault root.

**Manifests contain plaintext paths and tags.** Keep them outside the source, vault and sync folders. Leave the inputs unchanged until import finishes.

**Vault details and maintenance**

Tap the info icon beside **Tag list** to check the format, cipher, connection, access, file and folder counts, content size and tag statistics.

- **Verify vault** reads and authenticates catalog pages and files. This may download the entire vault.
- **Save checkpoint** writes a `.pin` file. Keep a trusted copy outside the vault. At unlock, choose **Use trusted checkpoint…** to check the saved state or up to 256 subsequent changes.
- **Extract folder** queues an unencrypted copy of the entire vault or a chosen folder in a new directory. Recorded modification times are restored where supported. An interrupted export can leave partial files in that directory. Export tags separately.
- **Change vault password** locks the vault and removes its saved sign-in. Existing backups still use the old password. The master key stays the same. If the password may have leaked, create a fresh vault.
- **Reclaim space** previews unused encrypted objects left after changes and deletions. Stop other clients and sync tools first. Permanent removal requires write access, a trusted checkpoint for this exact state and confirmation of a separate verified backup. Cleanup requires exclusive local locking or conditional remote deletion. Save a fresh checkpoint after remote cleanup.

Luna represents folders it creates with encrypted zero-byte marker files. Other clients may show these as `.luna-directory-…` entries. A folder inferred from file paths disappears when emptied and reopened. After an interrupted save, follow the [Lockbox recovery instructions](https://github.com/LunaFOSS/lunalockbox/blob/7ddc5b1051da0f2e0cf73890d09b345cb515c3a6/SECURITY.md#after-an-interrupted-write) before retrying.

For a remote Cryptomator vault, open **Settings → Vaults → Cryptomator → WebDAV** or **S3**. For WebDAV, enter the folder’s HTTPS URL and its Basic authentication credentials, if required. Folder names can contain literal spaces or `%20`. For S3, enter the region, bucket, folder prefix and access keys. Leave the endpoint blank to use AWS, or enter the HTTPS endpoint for a service supporting path-style S3 requests. Temporary credentials also require their session token. Choose **Existing vault** to unlock, or **New vault** to create one in an existing empty WebDAV folder or an empty prefix in an existing bucket.

If Android cannot verify a WebDAV server’s certificate, **View certificate** shows its details and full PEM. Compare the SHA-256 fingerprint with the one from your server or administrator. **Trust for this session** lasts until the vault locks. **Remember approval** trusts that exact certificate for the same HTTPS host and port on future unlocks.

You can inspect and forget approvals under **Settings → Vaults → Cryptomator → WebDAV → Remembered certificate approvals**. Forgetting applies to future unlocks. Lock an open vault to end its current session. You can also export remembered approvals and choose which ones to trust on import.

For an existing vault, the WebDAV folder URL must point directly to the directory containing `vault.cryptomator` and `masterkey.cryptomator`. If either request returns HTTP 404, Luna shows the missing filename. Compare the folder URL with the DAV location and selected vault folder in your other client.

For remote Cryptomator vaults, seeking and thumbnails require byte-range GET support. Sequential reads use a regular GET. WebDAV writes require class 2 locking. Luna can finish a newly created file while Apache reports a weak ETag by checking its original encrypted header under the lock. Replacing an existing file requires a strong ETag. S3 writes require conditional PUT and DELETE support. Luna uses one PUT per ciphertext object, which limits vault uploads on AWS to 5 GB per encrypted file. [Amazon S3 upload limits](https://docs.aws.amazon.com/AmazonS3/latest/userguide/upload-objects.html)

Luna supports password-protected Cryptomator format 8 vaults with a `masterkey.cryptomator` key file and the `SIV_GCM` or `SIV_CTRMAC` cipher combination. New Cryptomator vaults use `SIV_GCM`.

From inside a local or remote vault, choose **Folder actions → Vault → Bookmark vault** to add its root to the sidebar or Home. Opening an unlocked vault through its bookmark takes you straight to its contents. Choose **Go to vault directory** from the bookmark’s three-dot menu to browse the encrypted files on local storage. A bookmark stores the label and the encrypted folder’s location. A remote bookmark can reopen its credentials form even if you never added the vault to the hub. Login secrets stay out of bookmarks. **Vault configuration** opens a read-only copy of the configuration Luna used to unlock the vault.

Choose **Remember vault** to list a vault in **Home → Tools → Vault hub** and **Settings → Vaults → Remembered vaults**. You can enter a name when remembering the vault. Storage and vault bookmarks use that name. A bookmark you name yourself keeps its own label. Both vault lists require device authentication. Tap a hub tile or choose **Open vault** to open its unlock form. Choose **Edit vault** to change its name, location or login, or to test it. For local vaults, **Go to vault directory** opens the encrypted folder.

After selecting **Remember vault**, choose **Save password** for a local vault or **Save credentials** for WebDAV, SMB or S3. Using a saved credential requires device authentication. **Forget saved credential** keeps the remembered location. The same action in a network account editor keeps the connection. Forgetting the vault removes both. Discarding the credential vault under **Settings → Credential vault** clears all saved network credentials, remembered vault locations and saved vault logins.

**Settings → Export and import → Export settings → Vaults** offers **Remembered vault locations**, **Saved vault passwords** and **Saved remote vault credentials** separately. Locations include the WebDAV or SMB username or S3 access key ID. These options require device authentication and write the selected data in cleartext. To restore credentials, import the matching vault locations first or select them in the same import.

Choose **Sidebar vault bookmarks** or **Home vault bookmarks** on that page to include vault shortcuts. These options start unchecked and write vault names and locations in cleartext.

Luna opens password-protected gocryptfs forward volumes using AES-GCM, AES-SIV or XChaCha20-Poly1305. New gocryptfs volumes use AES-GCM and encrypted filenames. On storage that cannot publish a new name atomically, imports write to an exclusively created destination.

From a vault folder, choose **Folder actions → Import files and folders**. Tap a folder name to browse it or its checkbox to import its whole tree. You can select items across folders and storage providers. If a network folder needs credentials, choose **Unlock** in the picker to open it and continue with your selections. The image button toggles thumbnails for this picker opening only. It starts with the browser’s setting and respects the source vault’s size limit. Choose **Copy** to keep the originals or **Move** to remove them after copying. Select **Verify (SHA-256)** to check each copy before Luna removes its original. To preselect **Move**, enable **Settings → Vaults → Move by default when importing**. By default, **Overwrite then delete** starts selected for eligible local originals on a move. Overwriting makes recovery harder. Thumbnails, backups, and other copies may remain.

To move files or folders directly between vaults, unlock both, select the items in the source vault, then choose **More → Move to vault** and pick a destination folder. Select **Verify (SHA-256)** in the destination picker to check the files written to the vault before removing the originals. Copy, Move, Paste and drag-and-drop also work across vault boundaries. Deleting a vault item bypasses Luna’s recycle bin. The transfer and deletion warnings each have a session-only dismissal.

Images, audio and video are read directly from the vault. The image viewer can preload one nearby still image in the direction you swipe. It skips large files and suspends preloading under memory pressure. **Settings → Vaults → Vault thumbnails** sets the default maximum source file size for in-memory previews. For remote vaults the same limit also caps the total ciphertext downloaded for each thumbnail, including repeated decoder reads. Under **Per-vault thumbnail limits**, choose a vault to use the global setting, turn previews off, or enter a custom limit in MB. The same controls are available inside the vault under **Folder actions → Vault → Vault thumbnails**. The override follows the vault when its folder moves. Changing its configuration makes it use the global setting again. The general **Thumbnails** switch is in **Settings → Files and folders**. Viewers that require a plaintext file on disk and direct **Open with** handoffs are unavailable for vault entries.

In **Settings → Appearance → Thumbnail quality**, set the requested resolution separately for local lists, grids and galleries, network folders, vault folders, search results, import and file pickers, and the Lockbox tag browser’s list, gallery and file details. Search, picker and Lockbox browser settings take precedence over folder settings. Each slider runs from 75% to 200% in 1% steps. At 100%, Luna requests the usual thumbnail size for that view. The Lockbox gallery defaults to 150% and all other views default to 100%. Larger thumbnails can take longer to load and use more memory. These settings leave download limits and full-screen images unchanged.

**Thumbnail memory budget** is off by default. With **Off**, thumbnails use RAM while their rows or tiles are loaded and are released as you scroll away. Choose 8, 16, or 32 MiB to retain recently viewed thumbnails for scrolling back. The budget is shared across unlocked vaults. Luna drops the least recently used previews when it fills and clears retained previews on vault lock, when Luna leaves the foreground, or when Android requests memory. The setting exports with other preferences, and the previews live only in memory.

Select one or more files and choose **Share** to send them together. You can also share a single file from its viewer. If the selection includes a vault file, Luna asks once before opening the Android share menu. The menu can read filenames and file contents for previews before you choose a recipient. Each vault file streams through a read-only URI that expires after two minutes without an open reader. Locking the vault ends access to these streams, including files prepared with **Share without metadata**. A recipient can keep any data it has already read. You can skip the share warning for the current session.

Vault exports to Backblaze B2 encrypt their upload cache with a key held in memory. To export vault files to a ZIP, create an archive. Editing an already-open ZIP requires a plaintext working copy. An export that has already published a file outside the vault stays there after the vault locks.

**Settings → Vaults → Block screenshots in vaults** is on by default. Android’s task switcher can preview an ordinary folder while a vault is open in another tab. Luna conceals protected vault views in the task switcher. Inside a vault, choose **Folder actions → Allow screenshots temporarily**. The folder and viewer headers show **Screenshots allowed** while the current window permits capture. Vault video frames stay hidden in captures even when the player controls are visible. Protection resumes when you leave the vault, lock it, send Luna to the background, or choose **Block screenshots again**. Vault password entry always blocks screenshots. Text selection in vaults uses an in-memory clipboard that clears when the vault locks. Android's active keyboard and enabled accessibility tools can still read text you edit. Luna asks the keyboard to disable personalized learning.

The backing directory reveals its layout and file sizes. An existing volume created with `PlaintextNames` also exposes filenames. Someone with write access to the backing directory can delete or roll back ciphertext. [gocryptfs threat model](https://nuetzlich.net/gocryptfs/threat_model/)

Choose **Lock vault** in Folder actions to close it immediately. The background lock timeout defaults to five minutes and can be changed in **Settings → Vaults**. Zero locks as soon as Luna goes into the background. Returning before expiry keeps the vault open. Expiry interrupts vault operations. Allow notifications to receive the lock notice while using another app. Android can delay delivery while the device sleeps. Unlock again to inspect any completed files or staging objects before starting another operation.

In **Settings → Advanced**, set **App lock timeout** in hours, minutes and seconds. Zero locks Luna as soon as it goes into the background. When you enter split screen through Recents, Luna restores an ordinary folder if the timeout hasn’t expired. If the pane is locked, tap **Unlock Luna**. Switching to the other pane or pulling down the notification shade keeps an unlocked ordinary folder visible. Luna continues to conceal protected vault views when they lose focus.

Under **Playback**, app lock allows background play for audio and video and allows picture in picture by default. You can turn off either permission independently. The player’s exit settings still determine what happens when you leave. If app lock stops playback, Luna posts a notification naming the disabled setting when notifications are allowed. Vault videos cannot enter picture in picture. Locking a vault stops its playback.

Tap the progress strip or the file operation notification to open **Operations**. The queue tracks the batch and the current file separately. Speed and time remaining are estimates for the current phase. Vault operations hide filenames.

Luna starts up to three independent operations at once. If you move a folder, a later operation that changes a file inside it waits. An unrelated copy can still start. The queue shows why an operation is waiting. Some locations, including individual vaults, run one queued operation at a time while allowing several files within that operation to transfer together.

In **Settings → Advanced → Operation performance**, choose how many jobs can run together and how many files can transfer at once per server (3), local volume (2) or vault (2). A remote vault uses both its vault and server limits. **Parallel B2 multipart uploads** lets Backblaze B2 use spare slots for parts of one large file. Choose 1 for each limit to work sequentially. Changes apply when the queue next starts. Luna keeps dependent steps, sensitive replacements and providers without known concurrency support in order.

**Cancel** stops new work and interrupts active transfers where supported. A request already sent to storage may finish. Completed changes remain. If Luna has temporary files to remove, the queue shows **Cleaning up** and counts removals separately. **Stop cleanup** can leave incomplete files or folders behind. Inspect the destination before retrying. Locking a vault revokes access immediately, including during cleanup.

When deleting a folder, Luna shows how many items it finds during the safety scan, then how many it has removed out of that total. Each file and folder counts once, including the selected folder. If you select several folders, the percentage applies to the current one. Folder copies count completed files as they go, without an extra scan.

**Settings → Advanced → Operation history limit** keeps all finished operations or the most recent entries. Choose **Custom…** for any count from 1 to 10,000 and tap **Apply**. Pending operations and unresolved conflicts stay in the queue.

When large-deletion warnings are off, use **Check size** in the delete confirmation to measure selected folders on demand. Permanent deletion checks the selected items for changes using the metadata available from storage. Luna checks a folder tree before removing its contents and confirms each folder is empty before removing it. Cancellation or a storage error can leave a partially deleted tree.

For Cryptomator vaults, unexpected files in encrypted storage can stop deletion to protect the remaining contents and directory metadata. Vault deletion reports use generic reasons such as **Item changed**, **Folder not empty** or **Unexpected vault metadata**. They omit names, paths, server addresses and item identifiers.

Under **Settings → Advanced → Overwrite before deleting by default**, choose **Off**, **Vault imports only** or **Everywhere**. You can change the choice at each prompt. **Everywhere** also preselects overwriting for eligible local deletions, emptying the recycle bin and **Delete archive after extraction**. Overwriting replaces accessible file contents before removing the name. Flash wear leveling, filesystem snapshots and backups can retain older copies.

Stored procedures is available from Home, the sidebar and Settings. Save ordered copy, move, permanent delete, rename, create-folder, create-archive and extract-archive actions. Steps can be reordered or cloned and edited independently. Sources can be specific files or folders, or folder contents matched by `*` and `?`, optionally including subfolders. Each step resolves its locations when it runs, so later steps can use folders created by earlier ones. Destinations can create missing subfolders automatically. Archive passwords are not stored in procedures.

For transfer and archive steps, set **Verify (SHA-256)** to **On**, **Off**, or **Default**. **Default** uses the Advanced setting when Luna queues the run, including scheduled runs.

Choose **Current folder** for a source or destination to supply the folder when you run the procedure. Add a relative path to use a child location. **Show in Folder actions** puts a shortcut in **⋮ → Stored procedures** and turns on automatically the first time you use **Current folder**. Choose **Preview** or **Run** after checking the folder. Fixed locations stay fixed. Opening a folder-dependent procedure from a bookmark or the procedure list lets you choose the folder. These procedures run manually and cannot target a vault.

Choose a **Scope** for each **Match names** source, **Delete empty folders** step or **Copy changes** backup. **Top level only** checks items directly in the source folder. **All levels** also checks every subfolder. **Subfolders only** skips direct children while searching inside them. For example, with `X` as the source, **Subfolders only** includes `X/Trips/photo.jpg` and skips `X/photo.jpg`. During cleanup it preserves `X/Trips` even if it becomes empty.

Under **Match names**, choose an **Items** category. **Custom filters** can match all, any or none of a set of rules for names, extensions, file types, MIME types, relative paths, size, modification age, hidden status, tags and comments. For example, choose **Files**, then match **Any** of two extension rules for `csv` and `tsv`. A matched folder includes its contents, so choose a file category to filter individual files. **Rename** and **Extract archive** require a single match.

To gather media in the folder you are browsing, add **Move** with **Current folder** as both source and destination. Match `*`, choose **Media files**, set **Scope** to **Subfolders only** and choose **Keep both** for duplicate names. Files already at the destination stay in place. Add **Delete empty folders** with **Current folder** as its source and **All levels** as its scope. This action checks descendants from the bottom up after the move. It preserves the starting folder, skips links and the recycle bin, and leaves nonempty folders alone.

Filter a procedure source by tag or add an **Add tag** or **Remove tag** step. A tag step can use selected sources or target the originals or copies from an earlier **Copy** step. In the latter case, it only acts on items that step successfully copied.

Use **Copy changes** for a one-way backup between two existing folders. Add one relative path or pattern per line in **Exclusions**. A pattern with no slash matches names at any depth. **Preview** shows planned copies and conflicts. Items marked **Check contents** are resolved when the procedure runs. Luna copies new and changed files, keeps destination-only files and reports conflicts when the destination differs from both the source and the last recorded backup. **Compare all files with SHA-256** checks contents even when recorded metadata matches. **Verify (SHA-256)** checks new copies and any previously unverified backup files before Luna relies on them. Enable a procedure schedule to run the backup automatically.

Enable **Ignore missing sources** on a step to continue with the sources that exist. Missing destinations and access or network failures still fail the step. If all sources are missing, the step succeeds with no completed items.

Names, child paths and source patterns accept `{date}` (`yyyy-MM-dd`), `{time}` (`HH-mm-ss`) and `{datetime}` (`yyyy-MM-dd_HH-mm-ss`). All steps use the same device-local date and time captured when the run starts. Double the braces for a literal token, such as `{{date}}`; other tokens stay as typed. For example, to move a folder's contents into a dated backup, select that folder with pattern `*` and kind **Files and folders**, use destination `/Backups/{datetime}`, and enable **Create missing folders**.

Each step can run unconditionally or when all or any of its conditions match earlier steps: succeeded, failed, skipped, completed items or no completed items. Conditions can reference any earlier step, and a conditional Stop action can end the run. Steps stop on failure by default; choose Continue to allow later steps to handle a failure. Completed changes remain, and a run with failures is still reported as failed even if later steps succeed. Item counts cover successful primary file actions, excluding automatic destination creation. A source pattern with no matches completes without changing anything; a step skipped by its conditions is reported separately.

Procedures run manually or on once, interval, daily or weekly schedules. Scheduling uses WorkManager without alarm permissions: due times are approximate, checked every 15 minutes, and Android can delay background work further. Runs never overlap for the same procedure. An unsuccessful or interrupted run pauses automatic execution until a manual run succeeds. History, cancellation and reports are available in the procedures page and operation queue. Success and failure notifications can be enabled separately. Procedures and their notification and schedule settings are included in settings exports; imported schedules start disabled. Scheduled runs use the same storage providers as the browser, including Shizuku when enabled and connected; network access still needs available credentials.

Choose **Preview** on a saved procedure or in its editor before scheduling. The preview shows current source matches, destinations, name collisions, and steps whose results may depend on earlier changes. Previewing leaves files untouched.

Media playback uses Android's codecs, so supported formats vary by device. Office documents are reading previews and may differ from their original layout. In a PDF, use **Find** to highlight and step through matches in its text layer. PDF Find uses Android 15 or later, or Android 12–14 with SDK Extension 13 or later. PDF text selection requires Android 15 or later. Legacy DOC/PPT files, protected Office documents and DRM-protected EPUBs require another app. The interface is currently available in English.

Open **Edit PDF** in the PDF viewer. **Annotate**, **Edit text**, **Pages**, and **Forms** open directly from the bottom bar. **More** opens **Comments**, **Document**, or **OCR**. Tap the page number to jump to another page. **Full screen** keeps the active tool available while hiding the controls. Back returns from a workspace to the page and prompts before discarding unsaved edits.

Tap a mark with the Hand tool to select it. Use **Mark actions** to edit its contents, change its properties, duplicate drafts, or delete unlocked marks. **Select multiple** groups marks on the same page. Selecting a group selects all its members, and a locked member holds the group in place. Locks and Luna groups are saved with editable annotations. Highlight, underline, strikeout, squiggly markup and redaction support text selection and drawn boxes.

In **Edit text**, touch and hold selectable text and adjust the handles to select one or more adjacent lines. Edit or clear the selection. Luna fits Western text into the selected lines and saves it as searchable page content. Nearby artwork stays in place. Luna checks PDF permissions and keeps signed and XFA documents read-only. Save a copy or replace the original where the storage provider supports it. Choose **Verify (SHA-256)** when confirming the save to check the written file.

**Forms** highlights AcroForm text, checkbox, radio, and choice fields on the page. Tap a field to fill it or use the field list to move between pages. Use the calendar or **Today** to enter dates. For flat forms, place check marks, text boxes, and handwritten signatures directly on the page.

In **Pages**, drag pages to reorder them or select ranges, odd or even pages to rotate, move, delete, or extract. Insert matching-size, A4, or Letter blank pages and edit them in place. **Document** manages bookmarks and standard PDF metadata and can clear Info and XMP metadata from the saved copy.

In **OCR**, recognize English text on a page or save a searchable copy of the document. The searchable copy adds an invisible text layer to image-only pages and preserves their visible content. To include pending edits, save and reopen the edited PDF before creating the searchable copy. OCR uses Luna’s bundled on-device English model. To combine files, select at least two PDFs and choose **More → Merge PDFs**. Arrange the documents in order and save a new PDF. The merge flattens visible annotations and form fields and omits links and bookmarks.

In the video player, **More → Cut video** saves a portion as a new MP4. The **Cut** tab has a range slider and precise time fields. Play or scrub to a scene, step backward or forward by a frame, and use **Set start / Set end** to mark it. **Preview** plays the selected range. The **Export** tab holds the name and subtitle options. **Save to…** chooses the destination shown beside it. Playback and marking controls remain visible beside the tabs in landscape. Frame stepping uses presentation timestamps. The first step in some containers may need to scan the file. The clip uses the selected audio track, including **Off**. Use **Verify (SHA-256)** beside the save action to check the exported clip.

**No subtitles** copies the compressed video and audio without re-encoding and leaves subtitles out. MP4 edit lists hide frames before the chosen start; players that ignore edit lists may start at the preceding keyframe. Those earlier frames remain in the file, and the end is limited to encoded-frame boundaries. Codecs that cannot be copied into MP4 fail without silently reducing quality.

**Burn in subtitles** renders the selected embedded or external subtitle track with its timing and appearance, and re-encodes the video. This may reduce quality; audio remains unchanged. Device codec support applies, and unsupported subtitle layouts are reported. Subtitle preparation and rendering show separate progress; Cancel returns to the editor with the cut settings intact. Keep the clip screen open while rendering; closing it or recreating the Activity cancels rendering. Once queued, saving can finish after leaving the viewer.

Leaving a video with Home or app switching uses picture in picture by default. Settings → Video player also offers Background play and Off; the player provides both actions directly and gesture switches under More → Gestures. Back/Close stops playback. Audio background play defaults on and can be changed in the player or Settings → Audio player.

## Development

| Location | Responsibility |
| --- | --- |
| `core/` | Storage contracts, file operations, archive handling and portable algorithms |
| `app/` | Android storage adapters, persistence, background work and Compose UI |
| `core/src/testFixtures/` | Shared storage-provider contract and test providers |
| `.github/workflows/` | Automated tests, lint and build verification |

`AppGraph` wires the application's dependencies. Storage adapters share provider contracts in `core`. File mutations pass through a persistent queue and an engine that stages and publishes their results with optional SHA-256 verification. `BrowserViewModel` owns browser state and delegates file access, navigation and operations to focused collaborators.

Run the automated checks:

```sh
./gradlew :check :app:assembleRelease -PsignReleaseWithDebugKey=true
```

This runs core tests, Android JVM tests, source checks, Android lint and an optimized build with checks for reflective entry points after shrinking. Device tests run separately with `./gradlew :app:connectedDebugAndroidTest`.

See [CONTRIBUTING.md](CONTRIBUTING.md) for development conventions, testing and release signing. Report reproducible bugs and feature requests through [GitHub Issues](https://github.com/LunaFOSS/lunaexplorer/issues).

## App information and settings

**Settings → About** shows the version, build number, license and project link. Search settings for **build number** to open it directly.

**Settings → Appearance** follows the system theme and accent by default. In **System**, **Light**, or **Dark**, pick an accent swatch or tap the pencil to choose your own.

Choose **Custom** under **Theme** to set **Background**, **Cards**, **Accent**, and **Text** independently. Pick a preset, enter a hex color, or adjust hue, saturation, and lightness. The folder preview shows any adjustment for contrast before you tap **Apply**. **Default** restores one color, and **Reset** restores the custom palette. Automatic accent colors follow your regular accent. Switching themes keeps both sets of choices.

Under **Settings → Export and import**, choose **Export settings** to save selected settings as `LunaExplorer-settings-YYYY-MM-DD.json`. Choose **Import settings** to review changes and warnings before applying them. Existing settings files still work. **Reset all settings** is under **Settings → Advanced**.

## License

Copyright (C) 2026 Luna Explorer contributors.

Luna Explorer is free software licensed under the **GNU General Public License, version 3 only** (`GPL-3.0-only`). You may redistribute and modify it under those terms. It is provided without warranty; see [LICENSE](LICENSE) for the full terms.

Third-party components retain their own licenses and notices, listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). Open **Settings → About → Open source licenses** to search **Third-party notices** or **App license** offline.
