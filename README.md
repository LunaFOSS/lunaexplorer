# Luna Explorer

Luna Explorer is an open source file manager for Android. Browse your phone, a home server and encrypted vaults in separate tabs. Find photos by tag, edit a PDF, or turn the steps you repeat every week into a saved procedure.

[Download an APK](https://github.com/LunaFOSS/lunaexplorer/releases) · [User guide](GUIDE.md) · [Build from source](#build) · [Contribute](CONTRIBUTING.md)

<p align="center">
  <a href=".github/images/home.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/home.png">
    <img src=".github/images/home.png" width="32%" alt="Home with local storage, network locations, file categories and bookmarks"></picture></a>
  <a href=".github/images/file-list.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/file-list.png">
    <img src=".github/images/file-list.png" width="32%" alt="A folder open beside the Downloads tab, with photo thumbnails and document details"></picture></a>
  <a href=".github/images/gallery.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/gallery.png">
    <img src=".github/images/gallery.png" width="32%" alt="A three-column gallery of illustrated landscapes"></picture></a>
</p>

*Screenshots use sample files and [Luna Vista](https://github.com/LunaFOSS/lunavista) artwork. Select an image for the full-size light version or [browse the dark versions](.github/images/dark/).*

## Get started

Luna supports **Android 8.0 (API 26) or later**. The interface is currently available in English. You can manage local files without root, an account or a server.

1. Install `LunaExplorer-<version>.apk` from [GitHub Releases](https://github.com/LunaFOSS/lunaexplorer/releases). Each release includes a SHA-256 checksum and signing certificate report.
2. At the first prompt, choose **Grant access** for shared storage. To start with specific folders, choose **Not now** and use [Settings → Storage access → Add a location](guide/browsing.md#storage-access).
3. Open a location on **Home**. Tap a file to choose a viewer or hold it to [select several items](guide/browsing.md#select-files). The **⋮** menu changes with the selection. Tap a section heading to expand it.

New to Luna? [Copy your first files between two tabs](GUIDE.md#your-first-file-transfer) or [find a task in the guide](GUIDE.md#find-a-task).

## Find and organize files

<p align="center">
  <a href=".github/images/search-tags.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/search-tags.png">
    <img src=".github/images/search-tags.png" width="32%" alt="A file search combining a filename, document text, the Travel tag and a comment"></picture></a>
  <a href=".github/images/virtual-rules.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/virtual-rules.png">
    <img src=".github/images/virtual-rules.png" width="32%" alt="Virtual folder filters for tags, capture date and image width"></picture></a>
  <a href=".github/images/batch-rename.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/batch-rename.png">
    <img src=".github/images/batch-rename.png" width="32%" alt="A rename template that adds a date and sequence number with a preview for six photos"></picture></a>
</p>

- **[Search](guide/browsing.md#search-files)** by name, text, size, modification date, [tags and comments](guide/browsing.md#file-tags-and-comments). Build a [virtual folder](guide/browsing.md#virtual-folders) that always shows your favorite photos from the last 30 days, even when the originals are in different folders.
- **[Batch rename](guide/operations.md#batch-rename)** a selection using dates, sequence numbers and patterns. Review the old and new names before applying the change. Use [storage analysis](guide/browsing.md#storage-analysis) to find large files and review duplicates by path.
- Set a [different view for each folder](guide/browsing.md#view-and-sort), [choose thumbnail quality](guide/settings.md#thumbnail-quality) for each type of view and [customize menus](guide/settings.md#explorer-actions), toolbars and [theme colors](guide/settings.md#appearance).

## Move files and automate backups

<p align="center">
  <a href=".github/images/operations.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/operations.png">
    <img src=".github/images/operations.png" width="32%" alt="Concurrent transfers, archive compression and backup with speeds and time estimates"></picture></a>
  <a href=".github/images/compare.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/compare.png">
    <img src=".github/images/compare.png" width="32%" alt="Compare folders shows six selected files to copy from Iceland to Backup and one file present only on the right"></picture></a>
  <a href=".github/images/procedures.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/procedures.png">
    <img src=".github/images/procedures.png" width="32%" alt="Saved procedures to organize recordings, back up notes and publish favorite photos"></picture></a>
</p>

- Follow [simultaneous transfers](guide/operations.md#operations-and-history) from one queue. Check speeds and time remaining, resolve name conflicts or cancel a transfer. Enable [SHA-256 verification](guide/operations.md#transfer-verification) when you want Luna to read the saved copy back.
- **[Compare folders](guide/operations.md#compare-folders)** and copy selected differences in either direction. For a recurring job, set up a [one-way backup](guide/procedures.md#one-way-backups) that copies changes and keeps files that exist only at the destination.
- **[Stored procedures](guide/procedures.md#stored-procedures)** combine file operations, filters and conditions. Preview a run, [schedule it](guide/procedures.md#schedules-and-run-history) or put it in **Folder actions** to run in whichever folder you’re browsing. Try [gathering files from subfolders and removing the empty folders](guide/procedures.md#gather-files-from-subfolders).
- Browse [archives](guide/operations.md#archives), extract individual files, edit a ZIP or create an encrypted one. Use [Save with Luna](guide/android.md#save-with-luna) to send attachments from another app straight to a favorite folder.

## Network storage and encrypted vaults

<p align="center">
  <a href=".github/images/network-smb.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/network-smb.png">
    <img src=".github/images/network-smb.png" width="32%" alt="Saved SMB servers, credential settings and thumbnail limits"></picture></a>
  <a href=".github/images/vaults.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/vaults.png">
    <img src=".github/images/vaults.png" width="32%" alt="Vault types, background locking and screenshot protection settings"></picture></a>
  <a href=".github/images/document-provider.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/document-provider.png">
    <img src=".github/images/document-provider.png" width="32%" alt="Downloads and a read-only Portfolio folder offered through Android’s document picker"></picture></a>
</p>

- Connect to [SMB](guide/network.md#smb-shares), [FTP, FTPS](guide/network.md#ftp-and-ftps), [SFTP](guide/network.md#sftp-and-ssh), [Backblaze B2](guide/network.md#backblaze-b2) and [read-only WebDAV](guide/network.md#webdav-folders). Restore [older B2 versions](guide/network.md#version-history-and-hidden-files) or open a [local or SSH terminal](guide/network.md#terminal) in the folder you’re browsing.
- Choose a [file vault](guide/vaults.md#file-vaults) for your collection. [LunaCrypt](guide/vaults.md#lunacrypt) uses a single local container. [gocryptfs](guide/vaults.md#gocryptfs) uses a local directory. [Cryptomator](guide/vaults.md#cryptomator) supports local storage, WebDAV and S3.
- **[LunaLockbox](guide/vaults.md#lunalockbox)** keeps an encrypted tag catalog on local storage, WebDAV or SMB. [Search the entire vault](guide/vaults.md#search-lockbox-tags), swipe through just the matching images, then [edit tags or move the results](guide/vaults.md#edit-and-move-lockbox-results) in bulk. You can [import existing tags](guide/vaults.md#import-files-and-tags) from a manifest.
- Make selected local and network folders available in [Android’s file picker](guide/android.md#document-provider). Choose files from [Luna’s tabs](guide/android.md#pick-with-luna) in apps that allow it, or [drag and drop in split screen](guide/android.md#drag-and-drop). Vault folders stay out of the document provider, and [sharing decrypted files](guide/vaults.md#sharing-vault-files) requires approval.

## Photos, video and audio

<p align="center">
  <a href=".github/images/photo-adjust.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/photo-adjust.png">
    <img src=".github/images/photo-adjust.png" width="32%" alt="Saturation adjustment and live preview of an illustrated mountain lake"></picture></a>
  <a href=".github/images/psd-inspector.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/psd-inspector.png">
    <img src=".github/images/psd-inspector.png" width="32%" alt="A layered lighthouse illustration with the Horizon layer selected and opacity controls open"></picture></a>
  <a href=".github/images/photo-reduce.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/photo-reduce.png">
    <img src=".github/images/photo-reduce.png" width="32%" alt="File size reduction with a quality slider, estimated savings and an image preview"></picture></a>
</p>

- [Crop, adjust, draw on and caption photos](guide/media.md#photo-editor). Inspect [Photoshop layers](guide/media.md#photoshop-files), change the visible layers and export a PNG. [Remove location and other metadata](guide/media.md#photo-metadata) from a batch or just [the copy you share](guide/media.md#video-metadata-and-sharing-clean-copies).
- [Reduce an image’s file size](guide/media.md#reduce-image-size) with a size comparison and preview. Adjust quality, dimensions or both. [Convert files](guide/media.md#file-conversion) between image, audio and data formats, or extract audio from a video.
- Use the [media player](guide/media.md#audio-and-video) with [subtitles](guide/media.md#subtitles), background playback and picture in picture. [Cut a clip](guide/media.md#cut-a-video) with or without burned-in subtitles.

## Documents, code and data

<p align="center">
  <a href=".github/images/pdf-highlight.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/pdf-highlight.png">
    <img src=".github/images/pdf-highlight.png" width="32%" alt="The PDF editor with a line highlighted in a field journal below a lighthouse illustration"></picture></a>
  <a href=".github/images/json-tree.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/json-tree.png">
    <img src=".github/images/json-tree.png" width="32%" alt="A JSON document with collapsible nodes, nested camera data and individual field controls"></picture></a>
  <a href=".github/images/sqlite.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/sqlite.png">
    <img src=".github/images/sqlite.png" width="32%" alt="Rows from a photography database with table tabs, filters and SQL controls"></picture></a>
</p>

- **[Edit PDFs](guide/documents.md#pdf-viewer-and-editor)**, fill forms, add signatures, [reorder and merge pages](guide/documents.md#organize-pages-and-merge-pdfs) and [make scanned documents searchable](guide/documents.md#searchable-pdfs-and-ocr). Read [EPUB, Markdown, RTF and Office documents](guide/documents.md#books-and-documents).
- Edit [text and source code](guide/documents.md#text-and-code-editors) with syntax highlighting. Switch between [JSON source and a collapsible tree](guide/documents.md#json-editor), inspect [SQLite tables](guide/documents.md#sqlite-databases) and search raw bytes in the [hex viewer](guide/documents.md#hex-viewer).
- Explore [installed apps and APKs](guide/android.md#applications-and-apks), read manifests, inspect signing certificates and extract installed packages.

## Privacy and diagnostics

Luna has no analytics or automatic crash uploads. [Local logging](guide/settings.md#diagnose-a-problem) is off by default. You decide whether to copy or save a report. See [privacy and diagnostics](guide/settings.md#privacy-and-diagnostics) for optional network activity and document resources.

[App lock](guide/settings.md#app-lock) protects Luna’s interface. Use [encrypted vaults](guide/vaults.md#file-vaults) to protect the files themselves. Before you [export settings](guide/settings.md#export-and-import), review which paths and credentials you’ve selected. The export is readable JSON.

## Why Luna?

I've enjoyed Android file managers since the ES File Explorer days back in the 2010s, before switching to Solid Explorer and eventually MiXplorer. As privacy and open source software are important to me, however, I wanted an open source option with similar power and breadth of features as some of these more established options. I also wanted to be able to invest more into the features that I use most often and otherwise shape it around my workflows. Luna grew out of that need, and I hope others find it useful too.

Thanks to the developers of MiXplorer, Solid Explorer, Cx Explorer, the Fossify team, and developers of a huge number of other excellent file explorers for Android for their work and inspiration.

## AI Disclosure

I'm primarily a Python and Rust developer. I'm very new to Kotlin. I'm learning, but in the interim, Codex and Claude Code have contributed significantly to making this project possible.

## Build

Use Android Studio compatible with Android Gradle Plugin 9.4.0 or the Android command-line tools. You’ll need the following tools to build the APK.

- JDK 21 or 25, Android SDK Platform 37.0 (`platforms;android-37.0`) and Build Tools 36.0.0
- Android NDK 30.0.16248370, CMake 3.22.1 and Go 1.26.0 or newer
- Rust 1.89 or newer with the four Android targets below
- GNU Make and a POSIX shell for the audio converter

Set the SDK path through Android Studio, `ANDROID_HOME` or `sdk.dir` in an untracked `local.properties` file. Use the included Gradle wrapper (`gradlew.bat` on Windows).

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi i686-linux-android x86_64-linux-android
./gradlew :app:assembleDebug
./gradlew :check :app:assembleRelease -PsignReleaseWithDebugKey=true
```

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`. The second Gradle command runs checks and creates an optimized test APK at `app/build/outputs/apk/release/app-release.apk` signed with your local debug key. For an unsigned release build, omit the signing flag. See [release signing](CONTRIBUTING.md#release-signing) and [GitHub releases](CONTRIBUTING.md#github-releases) for distribution.

## Development

Luna is in active development and uses Kotlin and Jetpack Compose. [core](core/) contains storage contracts, operations, archive handling and portable algorithms. [app](app/) contains Android storage adapters, persistence, background work and UI. [Test fixtures](core/src/testFixtures/) exercise the shared provider contract.

Run device tests separately with `./gradlew :app:connectedDebugAndroidTest`. See [Contributing](CONTRIBUTING.md) for development conventions and testing. Report bugs and feature requests through [GitHub Issues](https://github.com/LunaFOSS/lunaexplorer/issues).

## License

Copyright (C) 2026 Luna Explorer contributors.

Luna Explorer is free software licensed under the **GNU General Public License, version 3 only** (`GPL-3.0-only`). You may redistribute and modify it under those terms. It is provided without warranty. See [LICENSE](LICENSE) for the full terms.

Third-party components retain their own licenses and notices, listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). Open **Settings → About → Open source licenses** to search **Third-party notices** or **App license** offline.
