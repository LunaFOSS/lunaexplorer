# Luna Explorer user guide

[Luna Explorer](README.md) · [First transfer](#your-first-file-transfer) · [Find a task](#find-a-task) · [Walkthroughs](#try-a-complete-workflow) · [Troubleshooting](#troubleshooting)

## Chapters

| Chapter | What you’ll find |
| --- | --- |
| [Browsing and finding files](guide/browsing.md) | Access a device or SD card, organize tabs, search by tag and create virtual folders. |
| [File operations and archives](guide/operations.md) | Resolve conflicts, verify a copy, compare folders, recover deleted files or edit a ZIP. |
| [Stored procedures](guide/procedures.md) | Build a reusable folder action, preview a cleanup or schedule a one-way backup. |
| [Network storage and terminals](guide/network.md) | Connect to a server, restore B2 versions, manage credentials or open a shell. |
| [File vaults](guide/vaults.md) | Choose a format, import and share files, explore Lockbox tags and maintain a vault. |
| [Documents, code and data](guide/documents.md) | Read books and Office files, edit PDFs, navigate JSON and inspect databases. |
| [Photos, conversion and playback](guide/media.md) | Edit images and PSD layers, remove metadata, convert media and work with subtitles. |
| [Sharing and Android integration](guide/android.md) | Save attachments, serve folders through Android’s picker and inspect apps and APKs. |
| [Settings, privacy and troubleshooting](guide/settings.md) | Find a setting, customize controls, lock Luna, transfer preferences or collect a log. |

## Your first file transfer

Try this with a few photos you can easily replace. You’ll have one tab for the originals, another for the copies and a separate record of the operation.

1. If Luna asks for all-files access, use **Grant access** for shared storage or choose **Not now** and [add individual folders](guide/browsing.md#storage-access) through **Settings → Storage access**. From **Home**, open a storage location and browse to the pictures.
2. Open **⋮ → New tab**, then use the path bar or **Locations** to navigate to the destination. Use **New folder** to create a folder called `Trip picks` and open it.
3. Return to the first tab. Hold one photo, then tap a few more. Choose **Copy**. Switch to the `Trip picks` tab. Tap the summary on the paste bar to check the names. Tap **Paste here**.
4. Tap the progress strip or **Operations** in the sidebar to check the result. Open a copy. Both tabs remain available if you want to [compare the folders](guide/operations.md#compare-folders).

<p align="center">
  <a href=".github/images/wide-gallery.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/wide-gallery.png">
    <img src=".github/images/wide-gallery.png" width="96%" alt="A wide gallery of landscape art with the sidebar and tabs visible"></picture></a>
</p>

On a phone, the top-left menu opens Locations. A wide window can keep the sidebar on screen. **Folder actions** means the **⋮** menu above the files. When you select items, that menu changes to **Selection actions**. **More** is on the bottom selection bar. Tap a section heading such as **Tools** or **File tools** to expand it.

This guide uses the default [menu layout](guide/settings.md#explorer-actions). If you’ve rearranged your menus, search **Settings** for the control or look under **Explorer actions**. The menu also reflects what the location allows. For example, a read-only folder can be a source for a copy but cannot accept a paste.

## Find a task

[File management](#file-management) · [Servers and vaults](#servers-and-vaults) · [Viewers and editors](#viewers-and-editors) · [Android and settings](#android-and-settings)

### File management

| I want to… | Start here |
| --- | --- |
| Browse my phone or SD card | [Home](guide/browsing.md#start-on-home) · [Storage access](guide/browsing.md#storage-access) · [Android/data and Shizuku](guide/browsing.md#android-data-and-obb-folders) |
| Keep places handy | [Tabs and paths](guide/browsing.md#paths-and-tabs) · [Bookmarks](guide/browsing.md#bookmarks-and-shortcuts) · [Folder layouts](guide/browsing.md#view-and-sort) · [Create files and folders](guide/browsing.md#create-a-folder-or-file) · [Selection shortcuts](guide/browsing.md#select-files) |
| Find a file or group related files | [Categories and filters](guide/browsing.md#categories-and-filters) · [Search](guide/browsing.md#search-files) · [Tags and comments](guide/browsing.md#file-tags-and-comments) · [Virtual folders](guide/browsing.md#virtual-folders) · [Indexed contents and OCR](guide/browsing.md#index-file-contents) |
| Free up space | [Storage analysis](guide/browsing.md#storage-analysis) · [Duplicate files](guide/browsing.md#find-duplicate-files) · [Recycle bin and permanent deletion](guide/operations.md#delete-and-restore) |
| Copy, move or rename | [Paste options](guide/operations.md#copy-and-move) · [Save beside the original](guide/operations.md#save-beside-an-original) · [Name conflicts](guide/operations.md#name-conflicts) · [Batch rename](guide/operations.md#batch-rename) · [Drag and drop](guide/android.md#drag-and-drop) |
| Check a transfer or compare copies | [Transfer verification](guide/operations.md#transfer-verification) · [Properties and checksums](guide/operations.md#properties-and-checksums) · [Compare folders](guide/operations.md#compare-folders) · [Operations and history](guide/operations.md#operations-and-history) · [Performance](guide/operations.md#operation-performance) |
| Work inside an archive | [Browse or extract selected files](guide/operations.md#browse-and-extract-selected-files) · [Extract everything](guide/operations.md#extract-a-whole-archive) · [Create archives](guide/operations.md#create-an-archive) · [Edit a ZIP](guide/operations.md#edit-a-zip) |
| Automate a task | [Stored procedures](guide/procedures.md#stored-procedures) · [Current folder](guide/procedures.md#run-a-procedure-in-the-current-folder) · [Filters](guide/procedures.md#match-names-and-filter-files) · [Gather files](guide/procedures.md#gather-files-from-subfolders) · [One-way backups](guide/procedures.md#one-way-backups) · [Scheduling](guide/procedures.md#schedules-and-run-history) |

### Servers and vaults

| I want to… | Start here |
| --- | --- |
| Connect to a server | [SMB](guide/network.md#smb-shares) · [FTP and FTPS](guide/network.md#ftp-and-ftps) · [SFTP and SSH](guide/network.md#sftp-and-ssh) · [WebDAV](guide/network.md#webdav-folders) · [Backblaze B2](guide/network.md#backblaze-b2) · [B2 version history](guide/network.md#version-history-and-hidden-files) · [Terminal](guide/network.md#terminal) |
| Use encrypted storage | [Choose a vault](guide/vaults.md#file-vaults) · [LunaCrypt](guide/vaults.md#lunacrypt) · [gocryptfs](guide/vaults.md#gocryptfs) · [Cryptomator](guide/vaults.md#cryptomator) · [LunaLockbox](guide/vaults.md#lunalockbox) |
| Work with an unlocked vault | [Import or move](guide/vaults.md#import-and-move-vault-files) · [Share](guide/vaults.md#sharing-vault-files) · [Thumbnail controls](guide/vaults.md#vault-previews) · [Screen privacy](guide/vaults.md#locking-and-screen-privacy) |
| Manage a tagged vault collection | [Lockbox tag syntax](guide/vaults.md#search-lockbox-tags) · [Gallery](guide/vaults.md#browse-matching-images) · [Bulk changes](guide/vaults.md#edit-and-move-lockbox-results) · [Move and tag](guide/vaults.md#move-a-group-and-label-it-at-the-same-time) · [Manifest imports](guide/vaults.md#import-files-and-tags) · [Tag export](guide/vaults.md#updating-and-exporting-existing-tags) · [Maintenance](guide/vaults.md#lockbox-maintenance) |

### Viewers and editors

| I want to… | Start here |
| --- | --- |
| Read a book or document | [Opening files](guide/documents.md#opening-files) · [Markdown and RTF](guide/documents.md#markdown-and-rtf) · [EPUB and Office](guide/documents.md#epub-and-office-documents) |
| Work on a PDF | [Find text](guide/documents.md#find-and-copy-text) · [Annotate](guide/documents.md#annotate-and-review-a-pdf) · [Redact](guide/documents.md#correct-text-or-redact-a-region) · [Sign forms](guide/documents.md#fill-and-sign-forms) · [Organize and merge](guide/documents.md#organize-pages-and-merge-pdfs) · [OCR](guide/documents.md#searchable-pdfs-and-ocr) |
| Inspect code and data | [Text and code](guide/documents.md#text-and-code-editors) · [JSON](guide/documents.md#json-editor) · [SQLite](guide/documents.md#sqlite-databases) · [Hex](guide/documents.md#hex-viewer) |
| Work on pictures | [Photo editor](guide/media.md#photo-editor) · [Copy text](guide/media.md#copy-text-from-an-image) · [Metadata](guide/media.md#photo-metadata) · [Photoshop layers](guide/media.md#photoshop-files) · [Reduce file size](guide/media.md#reduce-image-size) |
| Play, trim or convert media | [Audio and video](guide/media.md#audio-and-video) · [Subtitles](guide/media.md#subtitles) · [Subtitle styling](guide/media.md#subtitle-appearance) · [Cut a video](guide/media.md#cut-a-video) · [File conversion](guide/media.md#file-conversion) |
| Share a copy without private details | [Photo fields](guide/media.md#photo-metadata) · [Strip metadata from photos and videos](guide/media.md#video-metadata-and-sharing-clean-copies) |

### Android and settings

| I want to… | Start here |
| --- | --- |
| Use Luna from other apps | [Save attachments](guide/android.md#save-with-luna) · [Pick files](guide/android.md#pick-with-luna) · [Document provider](guide/android.md#document-provider) · [Sound picker](guide/android.md#sound-picker) · [Clipboard](guide/android.md#copy-to-clipboard) |
| Inspect an app or package | [Installed apps and permissions](guide/android.md#applications-and-apks) · [APK and bundle installation](guide/android.md#inspect-or-install-a-downloaded-package) |
| Make Luna my own | [Settings index](guide/settings.md#where-to-find-a-setting) · [Appearance](guide/settings.md#appearance) · [Thumbnail quality](guide/settings.md#thumbnail-quality) · [Explorer actions](guide/settings.md#explorer-actions) · [Export and import](guide/settings.md#export-and-import) |
| Control access and privacy | [App lock](guide/settings.md#app-lock) · [Credential vault](guide/network.md#credential-vault) · [Vault locking](guide/vaults.md#locking-and-screen-privacy) · [Vault sharing](guide/vaults.md#sharing-vault-files) · [Local logging](guide/settings.md#diagnose-a-problem) |

## Try a complete workflow

### Sort the photos from a trip

Start with an ordinary folder of pictures. Use [Gallery](guide/browsing.md#view-and-sort) to review them and [tag](guide/browsing.md#file-tags-and-comments) the keepers `Favorite`. Set up [Recent favorites](guide/browsing.md#make-a-recent-favorites-folder) to find them again from Home. When you’re ready to send them, choose [Share without metadata](guide/media.md#photo-metadata) and remove just the fields you want to keep private. The originals stay where they are.

For a private collection kept inside LunaLockbox, use the [encrypted tag list](guide/vaults.md#search-lockbox-tags) and [gallery selection](guide/vaults.md#edit-and-move-lockbox-results) instead. Those tags belong to the vault and stay out of ordinary searches.

### Back up a project to a home server

Add the [SMB share](guide/network.md#smb-shares) and open it from Locations. Use [Compare folders](guide/operations.md#compare-folders) for a one-off review. For repeat backups, build a [Copy changes procedure](guide/procedures.md#one-way-backups) with the project as source and a dedicated folder on the server as destination. Preview the first run, check a saved copy and review [scheduling](guide/procedures.md#schedules-and-run-history) before leaving it unattended.

### Turn a scan into a searchable document

Use [Save with Luna](guide/android.md#save-with-luna) to keep the PDF from your scanning app. In the [PDF editor](guide/documents.md#pdf-viewer-and-editor), put pages in order and [run OCR](guide/documents.md#searchable-pdfs-and-ocr). Save a separate copy and search for a word you know is on a page. To find it later among many documents, [enable content indexing](guide/browsing.md#index-file-contents) for the folder.

## Troubleshooting

| What happened | What to check first |
| --- | --- |
| A file or folder is missing | Check the [location grant](guide/browsing.md#storage-access), hidden files and active [filters](guide/browsing.md#categories-and-filters). If the folder is indexed, check [index status](guide/browsing.md#index-file-contents). |
| The destination is disabled | Open a real writable folder. In another app, check [write permissions and overlapping shares](guide/android.md#read-and-write-access). |
| A transfer says **Partial** | [Inspect the operation](guide/operations.md#operations-and-history) and check both locations before retrying. The copy may have succeeded while source removal failed. |
| An upload seems to download the file again | Check [Verify (SHA-256)](guide/operations.md#transfer-verification). It reads the saved copy to check its contents. |
| I deleted the wrong file | Check the [recycle bin](guide/operations.md#delete-and-restore) or [B2 version history](guide/network.md#version-history-and-hidden-files) before doing more work in that folder. |
| A WebDAV server stopped connecting | Review the [certificate](guide/network.md#certificate-review). For vault-specific errors, check [Cryptomator requirements](guide/vaults.md#troubleshooting-remote-cryptomator-vaults) or [Lockbox access](guide/vaults.md#lunalockbox). |
| My editor saved, but another device still sees the old file | Close the file in the editor and [check the queued upload](guide/android.md#follow-a-remote-edit-through-to-the-server). |
| A file keeps opening in the wrong app | [Reset its default](guide/documents.md#opening-files) or make a one-time choice from the selection menu. |
| A Lockbox tag import fails | Check the [manifest format and paths](guide/vaults.md#import-files-and-tags), then review [line errors, missing matches and size limits](guide/vaults.md#troubleshooting-an-import). |
| A menu item seems to be missing | Expand **Tools**, **View and filter**, **Vault** or **File tools**. Check [customized actions](guide/settings.md#explorer-actions) and try selecting just one compatible file. |
| A search can’t find text in a scan | For a PDF, check its text layer and try [OCR](guide/documents.md#searchable-pdfs-and-ocr). For a folder, review the [index sources and OCR settings](guide/browsing.md#index-file-contents). |
| My backup stopped after switching phones | [Imported schedules start disabled](guide/settings.md#review-an-import). Check paths and credentials, preview the job and [enable the schedule](guide/procedures.md#schedules-and-run-history). |
| I need to report a bug | Record the [version, reproduction steps and local diagnostics](guide/settings.md#diagnose-a-problem). |

Screenshots use fictional data and [Luna Vista](https://github.com/LunaFOSS/lunavista) artwork. Tap an image for its full-size light or custom theme version. The [dark screenshots](.github/images/dark/) are available separately. The Lockbox search examples use invented tags and counts. No unlocked vault contents appear in the screenshots.

[Back to top](#luna-explorer-user-guide) · [Browse the chapters](#chapters) · [Project and source](README.md)
