# Sharing and Android integration

[Luna Explorer](../README.md) · [User guide](../GUIDE.md) · [All chapters](../GUIDE.md#chapters) · [Find a task](../GUIDE.md#find-a-task)

[Viewers](#choose-which-viewers-android-offers) · [Save](#save-with-luna) · [Pick](#pick-with-luna) · [Document provider](#document-provider) · [Share](#share-files-from-luna) · [Clipboard](#copy-to-clipboard) · [Drag and drop](#drag-and-drop) · [Sounds](#sound-picker) · [Apps and APKs](#applications-and-apks)

## Choose how files cross between apps

The app that starts the request decides whether you get a viewer, a copy, a file chooser or Android’s document picker. For example, the same mail app might offer **Open with** on a received attachment and **Choose file** when composing a reply.

| What you want | Which route to use |
| --- | --- |
| Read a PDF attached to a message | Pick a Luna [viewer](documents.md#opening-files) in **Open with**. |
| Keep a copy of several attachments | Share them to [Save with Luna Explorer](#save-with-luna). |
| Attach a file using Luna’s tabs and search | Use [Pick with Luna Explorer](#pick-with-luna) if the caller offers it. |
| Edit the same file from another app | Expose its folder using the [document provider](#document-provider), then open it through Android’s picker in an app that can save changes. |
| Paste a photo into a message | Use [Copy to clipboard](#copy-to-clipboard) if the receiving app can paste files. |
| Copy files between two visible apps | [Drag and drop](#drag-and-drop) in split screen. |

### Choose which viewers Android offers

In **Settings → Open with Luna → File types**, switch **Images**, **Audio and video**, **Text and code**, **Documents**, **Archives** and **Databases** on or off independently. For example, leave **Archives** on if you want to browse an attachment without first saving it. You can turn off **Save with Luna** separately. These choices affect the options Android can offer when another app opens or sends a file. To change what happens when you tap a file *inside* Luna, use [Default apps](documents.md#opening-files).

## Save with Luna

<p align="center">
  <a href="../.github/images/open-with.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/open-with.png">
    <img src="../.github/images/open-with.png" width="32%" alt="Open with Luna lists viewer types and the Travel receipts favorite for incoming files"></picture></a>
  <a href="../.github/images/save-picker.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/save-picker.png">
    <img src="../.github/images/save-picker.png" width="32%" alt="Travel receipts appears above storage locations in the destination picker"></picture></a>
  <a href="../.github/images/save-review.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/save-review.png">
    <img src="../.github/images/save-review.png" width="32%" alt="Reviewing the names of a boarding pass and booking details before saving both PDFs"></picture></a>
</p>

1. In the sending app, choose **Share** on one or more files, then **Save with Luna Explorer**. For a single attachment, this can also appear under **Open with**.
2. Browse to a writable folder or an unlocked vault and choose the folder. A favorite takes you straight to the filename review.
3. Tap the folder name to change the destination if needed. Review the filenames, edit them and choose whether to [verify the saved copies](operations.md#transfer-verification). Tap **Save**. Luna prepares the batch and queues one copy operation. Check [Operations](operations.md#operations-and-history) for conflicts or failures.

If you always save invoices in one place, bookmark its folder. Open the bookmark menu and choose **Pin for Save with Luna**. The next time you share an invoice, tap that favorite. Manage the folder switches under **Settings → Open with Luna → Save with Luna favorites**. Choosing a favorite still gives you a chance to change the filename.

If you already opened an incoming PDF, **⋮ → Save as…** in the viewer lets you keep it. A PDF received as `attachment.tmp` is suggested as `attachment.pdf`.

For ordinary destinations Luna can keep a temporary copy in its private storage while a save is queued or waiting for a filename conflict. Luna removes it when the operation finishes or is cancelled. When you share or drop into an unlocked vault, temporary copies are encrypted with keys held in memory. Keep the vault unlocked until the copy finishes. If the vault locks or the process stops, send unfinished items again.

To save the result of an edit beside the original file, see [destination shortcuts](operations.md#save-beside-an-original).

## Pick with Luna

When an app requests a file to import (`ACTION_GET_CONTENT`), look for **Pick with Luna Explorer**. Browse locations or bookmarks, or use Search. Select files and tap **Open** to grant the requesting app read access. For a vault file, review **Open outside vault?** before approving the handoff. You can select across folders if the caller allows multiple files.

The caller’s requested file types and local-only restriction can rule out some entries. A file type filter can also exclude a file with an unexpected media type. If the app requests a document or a directory through Android’s picker (`ACTION_OPEN_DOCUMENT` or `ACTION_OPEN_DOCUMENT_TREE`), use a [folder served by Luna](#document-provider) there. Android supplies the navigation and buttons in that picker. To attach a file when the sending app doesn’t offer Luna’s picker, you can also start in Luna and [share it](#share-files-from-luna) to the app.

## Document provider

Use this when you want a note editor, media player or another Android app to open files through Luna. Start with a small folder that contains just what the other app needs.

<p align="center">
  <a href="../.github/images/document-provider.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/document-provider.png">
    <img src="../.github/images/document-provider.png" width="39%" alt="Downloads and a read-only Portfolio folder offered through Android’s document picker"></picture></a>
</p>

1. For a network folder, first save and open the [connection](network.md#network-storage) in Luna. Confirm you can read a file there.
2. Open **Settings → Document provider** and turn on **Serve folders to other apps**. Choose **Add a folder**. Select a suggested local location, enter a local folder or tap **Browse**. You can choose a whole share or bucket, or just one subfolder.
3. Enter a recognizable **Name**. For example, you can serve `Pictures/Portfolio` as **Portfolio** with **Read only** on. Choose **Add**. Tap a saved entry to edit it and **Save** the change.
4. In the other app, use **Open** or **Save as** and open the locations list in Android’s file picker. Choose **Portfolio**. To test writing, use a separate writable folder and save a new test file there.
5. To stop offering a folder, remove its entry with **×** or turn off the provider. This does not remove copies already held by another app.

| Location | What to expect |
| --- | --- |
| Shared storage | The destination must be writable. You can choose a subfolder such as `Download` inside a shared volume. Access available only through Shizuku does not enable saving or overwriting here. |
| SMB, FTP, FTPS, SFTP, Backblaze B2 | Shared folders start read-only. To permit editing, tap the entry and turn off **Read only**. The account and the provider still need to support the operation. |
| WebDAV | Browsing and reading only. Save a copy elsewhere to edit it. |
| Encrypted file vaults | Excluded from the document provider. Use [vault sharing](vaults.md#sharing-vault-files) for deliberate handoffs. |

### Read and write access

**Read only** applies to the shared location. You can still edit the originals in Luna if the underlying storage permits it. When you enable writes, other apps with the appropriate grant can also create, rename or delete items where supported. The top folder you serve cannot itself be renamed or deleted through the picker. **Deletions through the document provider bypass Luna’s recycle bin.**

For example, suppose you serve your phone’s shared storage as read-only, then add `Download` inside it with writes enabled. Android can still show a disabled **Save** button. For overlapping local folders, a read-only location covering the destination takes priority. If you want only `Download` to be writable, serve it separately and share the other folders you need as individual read-only locations.

Network grants use the location you picked. A read-only shortcut to a subfolder won’t restrict a second grant through a writable share containing it. Check all the locations you’ve made available.

### Follow a remote edit through to the server

Remote edits need a [temporary local copy](settings.md#temporary-local-copies). With **Ask every time**, keep Luna visible in split screen to approve opening or creating the file. The approval covers the upload for that edit, including B2 upload parts. With **Block**, remote files open read-only. Local folders keep their usual permissions.

Suppose you open a document on an SMB share in an editor. Luna reads the original to detect changes and keeps a private working copy. When the editor closes the file, Luna queues an upload if the contents changed. Tapping **Save** in the editor may leave the file open. Close it, then look in **Operations** for the upload before relying on another device to see your changes.

Keep the connection available and leave the location writable until the upload finishes. If someone else changed the original, Luna can stop the replacement. Keep a separate copy of your edits in the editor if possible and inspect the [operation report](operations.md#operations-and-history). The check for changes to the original still runs with [transfer verification](operations.md#transfer-verification) off. An interrupted save of a *new* file can leave an empty file on the server.

Listing available roots in Android’s picker does not contact the servers. If a location appears but fails to open, check that the account still works in Luna. Unlock the [Credential vault](network.md#credential-vault) if required, then reopen the folder. For **Connection changed or removed**, check the new server or account identity and add the intended location again.

## Share files from Luna

Select the files, choose **Share** and pick the receiving app. To send a photo without particular details, choose [Share without metadata](media.md#video-metadata-and-sharing-clean-copies) and review which fields to strip. A copy already read by another app is under that app’s control.

### Copy to clipboard

To paste a picture into a message, select it and tap **More → Copy to clipboard**. Switch to the other app and try **Paste**. This puts links to the files on Android’s clipboard. Some apps only paste text or accept one image at a time. Use **Share** if the app can’t paste your selection.

Every item must be a readable file that Android can open directly, for example a local photo. If you include a folder, a file that requires Luna to stream it or any vault item, the option disappears for the whole selection.

To put files in another folder in Luna, use [Copy or Move](operations.md#copy-and-move). That selection stays inside Luna while you navigate and switch tabs.

## Drag and drop

- **Inside Luna** — Hold a file or a selection and drag onto a folder or another folder tab. Under **Settings → Files and folders → Drag and drop**, choose **Ask every time**, **Always copy** or **Always move**. The default is to ask. The destination must support the requested operation.
- **Into Luna** — In split screen, drag files from Android’s Files app or another compatible app onto a folder or folder tab in Luna. Dropping on blank space or a file uses the current folder. Review names and choose **Save**. The originals remain in the sending app. Whole folders and files the sender cannot grant access to are unavailable.
- **Out of Luna** — Hold a file in shared storage or an Android-granted folder and drag it into an app that accepts that file type.
- **From a vault** — If even one selected item comes from a vault, an ordinary drag stays inside Luna. Choose **Selection actions → File tools → Drag to another app → Allow once**, then hold and drag the handle. Luna asks before preparing links. Vault access is read-only and expires after inactivity or when the vault locks.

## Sound picker

If an app asks you to choose an alarm, notification or ringtone, choose **Luna Explorer · Sound picker**. Tap a system sound to preview it, then tap **Use sound**. Some apps also offer **Default** or **Silent**. To add your own sound, use **Browse files…** to choose audio through Android’s file picker. With a browsed file, **Use sound** saves a copy to the matching shared `Alarms`, `Notifications` or `Ringtones` folder. **Verify (SHA-256)** checks the copy.

Some callers accept only system sounds and may reject a browsed file. Try one of the system entries in that case. Turn the integration on or off in **Settings → Open with Luna → Sound picker**.

## Applications and APKs

Open **Applications** from the sidebar or the tools on Home. Choose **Installed**, **System** or **All**. Filter by the displayed name or by package ID, such as `com.lunaexplorer.app`. Tap an app to inspect its version name and code, minimum and target Android API levels, installer, install and update times, signing certificate fingerprints and APK paths.

<p align="center">
  <a href="../.github/images/applications.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/applications.png">
    <img src="../.github/images/applications.png" width="32%" alt="Installed apps filtered by package ID, with versions and sizes shown beside each app"></picture></a>
  <a href="../.github/images/app-detail.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/app-detail.png">
    <img src="../.github/images/app-detail.png" width="32%" alt="Trail Atlas with Extract APK and Manifest actions, its signing fingerprint and its base APK path"></picture></a>
  <a href="../.github/images/app-permissions.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/app-permissions.png">
    <img src="../.github/images/app-permissions.png" width="32%" alt="Permissions for Trail Atlas with check marks beside the nine granted permissions"></picture></a>
</p>

- **Installed** lists non-system apps. Check marks in the permissions list identify granted permissions. Tap the package ID, signing fingerprint or base APK path to copy it.
- **Open** launches an app with a launchable activity. **App info** opens Android’s controls for the app. **Store** asks for its store listing. Where available, **Uninstall** opens Android’s removal prompt.
- **Manifest** opens the package declarations in the [code viewer](documents.md#text-and-code-editors). Search for a permission name or an activity. **Explore app files** lets you inspect the packaged resources. Knowing the data directory path does not give Luna permission to read another app’s private files.
- **Extract APK** saves a copy of the installed package. If the app has split APKs, choose **Extract as XAPK** to keep the base and splits together. Choose a folder on the device and optionally [verify](operations.md#transfer-verification) the saved file. The package does not include the app’s accounts, settings or user data.

### Inspect or install a downloaded package

Tap a supported package file. **Details** includes package and certificate information when readable. **View the manifest** opens the declarations. **Look inside** browses the package as an archive. Luna shows **Already installed** when it can match the package to an installed app. Use **Open the installed app** to launch that copy. **Open** brings up the [file chooser](documents.md#opening-files) for the package file.

For a package on a network share, **Details** shows basic file information first. When the server supports reading selected parts of the file, Luna can then show the package ID, version, permissions and installed version comparison. It reads up to 8 MiB without saving the APK locally. Signing certificates show **Not checked** for these previews. If the package layout or server prevents inspection, the basic details remain available.

<p align="center">
  <a href="../.github/images/apk-actions.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/apk-actions.png">
    <img src="../.github/images/apk-actions.png" width="32%" alt="Actions for a downloaded APK, including Install, Look inside, View the manifest and Details"></picture></a>
  <a href="../.github/images/apk-manifest.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/apk-manifest.png">
    <img src="../.github/images/apk-manifest.png" width="32%" alt="The Trail Atlas manifest open as XML with SDK versions, requested permissions and activities"></picture></a>
  <a href="../.github/images/apk-bundle.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/apk-bundle.png">
    <img src="../.github/images/apk-bundle.png" width="32%" alt="Install bundle with the required base APK and selected processor, screen density and language splits"></picture></a>
</p>

Choose **Install** to hand the package to Android. If required, tap **Allow installing**, change the permission for Luna and return. For a bundle such as XAPK, APKS or APKM, check which components Luna identified and selected. Keep the base package and required splits together. Review Android’s confirmation and any installer errors. Luna recommends recognized splits for the device’s processor, display density and language. Check for any expansion files (OBBs) Luna could not place, even if the APK installed. If the permission changed but **Install** is still disabled, close the dialog and reopen it. Inside a vault, **Install** and **Look inside** are hidden.

---

[← Photos, conversion and playback](media.md) · [Back to top](#sharing-and-android-integration) · [User guide](../GUIDE.md) · Next → [Settings, privacy and troubleshooting](settings.md)
