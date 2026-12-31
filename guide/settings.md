# Settings, privacy and troubleshooting

[Luna Explorer](../README.md) · [User guide](../GUIDE.md) · [All chapters](../GUIDE.md#chapters) · [Find a task](../GUIDE.md#find-a-task)

[Settings index](#where-to-find-a-setting) · [Appearance](#appearance) · [Thumbnails](#thumbnail-quality) · [Menus](#explorer-actions) · [Viewers](#viewer-preferences) · [Advanced](#advanced-settings) · [App lock](#app-lock) · [Export and import](#export-and-import) · [Diagnostics](#privacy-and-diagnostics)

Open **Settings** from the gear at the bottom of the sidebar. Try searching for `thumbnail`, `history`, `app lock` or `build number`. The path under each result helps you distinguish settings with similar names. Tap a result to open its page. If you’re already on a settings page, the search icon at the top opens the same search.

<p align="center">
  <a href="../.github/images/settings-search.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/settings-search.png">
    <img src="../.github/images/settings-search.png" width="39%" alt="Search results for thumbnail with a settings path beneath each result"></picture></a>
</p>

## Where to find a setting

The five groups below follow the order in Settings. Use these shortcuts to see a setting alongside the task it affects.

| Group | Pages |
| --- | --- |
| Appearance and navigation | [Appearance](#appearance) · [Where Luna opens](browsing.md#start-on-home) · [Home screen and Sidebar](browsing.md#start-on-home) · [Explorer actions](#explorer-actions) |
| Files and storage | [Files and folders](browsing.md#view-and-sort) · [Virtual folders](browsing.md#virtual-folders) · [Storage access](browsing.md#storage-access) · [Network](network.md#network-storage) · [Vaults](vaults.md#file-vaults) · [Credential vault](network.md#credential-vault) · [Document provider](android.md#document-provider) · [Deleting](operations.md#delete-and-restore) |
| Viewers | [Open with Luna](android.md#choose-which-viewers-android-offers) · [Video player](media.md#video-gestures-and-rotation) · [Audio player](media.md#background-play-and-picture-in-picture) · [PDF viewer](documents.md#pdf-viewer-and-editor) |
| Tools | [Terminal](network.md#terminal) · [Stored procedures](procedures.md#stored-procedures) |
| App settings | [Export and import](#export-and-import) · [Advanced](#advanced-settings) · [Local logging](#diagnose-a-problem) · [About](#about-and-licenses) |

## Appearance

**Settings → Appearance** follows the system theme and accent by default. Choose **Light** or **Dark** to use a fixed theme. In these modes or **System**, tap an accent swatch or use the pencil to choose a custom color.

<p align="center">
  <a href="../.github/images/custom-theme.png"><img src="../.github/images/custom-theme.png" width="32%" alt="Custom background, card, accent and text colors with an interface size preview"></a>
  <a href="../.github/images/palette.png"><img src="../.github/images/palette.png" width="32%" alt="Color swatches, hexadecimal input and hue, saturation and lightness sliders"></a>
  <a href="../.github/images/thumbnails.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/thumbnails.png">
    <img src="../.github/images/thumbnails.png" width="32%" alt="Separate thumbnail resolution sliders for files, galleries, network folders, vaults and pickers"></picture></a>
</p>

- For a full palette, choose **Custom** under **Theme**. Edit **Background**, **Cards**, **Accent** and **Text** separately. Pick a preset, enter a hex value or adjust hue, saturation and lightness. The preview shows the shades Luna will use after contrast adjustments. Tap **Apply**.
- **Default** restores one color. **Reset** restores the custom palette. Automatic accent colors follow the regular accent setting. Switching between a custom theme and a standard theme keeps both sets of choices.
- Change **Colorful icons** independently. Set **Interface size** between 70% and 160% using the preview, slider or percentage. A two-finger pinch in the browser also changes the interface scale. For the number of tiles in a row use [View and sort](browsing.md#view-and-sort).
- Under **Hidden items**, set separate fade amounts for icons and text. Zero keeps the normal contrast. The maximum fade is 90%. If you can’t see hidden files at all, check **Show hidden files** first.
- **Code colors** changes syntax highlighting. Check the sample before opening a [code file](documents.md#text-and-code-editors) or a [JSON tree](documents.md#json-editor).

## Thumbnail quality

**Settings → Appearance → Thumbnail quality** sets the image size Luna asks the thumbnail loader to produce. At 100% it requests the usual dimensions for that view. If the usual target is 200 pixels, 150% requests 300 pixels and 200% requests 400. The tile stays the same size. A larger request can give the display more detail to work with, at a cost in loading time and memory. It cannot add detail missing from the original.

Each slider runs from 75% to 200% in one-point increments. **Lockbox gallery** starts at 150%. The others start at 100%. To keep lists quick but see more detail in a photo collection, try changing only **Gallery**.

| Where you see the thumbnail | Setting to change |
| --- | --- |
| A regular local folder | **File lists**, **File grids** or **Gallery** according to the layout |
| An ordinary network or encrypted folder | **Network folders** or **Vault folders** |
| A search or a file chooser | **Search results** or **Import and file pickers**, even for remote entries |
| LunaLockbox tag search | **Lockbox list**, **Lockbox gallery** or **Lockbox file details** |

**Reset thumbnail quality** restores the defaults. If thumbnails are absent, check the general **Thumbnails** switch under **Files and folders**, then the [remote download limit](network.md#remote-thumbnails-and-data-use) or [vault preview settings](vaults.md#vault-previews). Quality controls leave those limits and the full-size viewer unchanged.

## Explorer actions

Under **Settings → Explorer actions**, choose the menu or toolbar you want to change. If you use **Share** all the time, move it up in **Selection bar**. If you want it in the current image’s **⋮** menu too, edit **File viewer menu** separately.

<p align="center">
  <a href="../.github/images/explorer-actions.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/explorer-actions.png">
    <img src="../.github/images/explorer-actions.png" width="39%" alt="Reorderable selection actions grouped in expanded and collapsed sections"></picture></a>
</p>

| Page | Where the changes appear |
| --- | --- |
| **Folder and page menu** | The three-dot menu when browsing without a selection |
| **Selection menu** | The three-dot menu with items selected |
| **Selection bar** and **More actions** | The quick actions along the bottom and the additional actions sheet |
| **File viewer menu** | File actions offered by the current viewer |
| **Lockbox selection bar** and **Lockbox more actions** | Controls for selected Lockbox tag results |

Drag the handle to reorder an action. Use **×** to hide an item or **+** under **Available** to bring it back. A visible shortcut still depends on the selected file types, access mode, provider capabilities and vault protections.

### Group rarely used actions

1. Open **Folder and page menu** or **Selection menu**. Choose **New section** and give it a distinct name, such as `Publishing`.
2. Use the move-to-section icon beside a shown action to move it into that section. For example, in the selection menu, group **Share**, **Share without metadata** and **Convert file** if you use them together.
3. Choose whether the section starts expanded or collapsed. Tap its heading in the actual menu to change what you see that time.
4. Use the heading’s **⋮** menu to rename, move or remove a section. Removing a section moves its actions into the neighboring section. To hide a single action, use **×** beside that action. **Reset defaults** restores that menu’s original arrangement. **Lock vault** remains available when you are browsing an unlocked vault.

To make a recurring workflow appear in a folder’s menu, [enable the procedure for Folder actions](procedures.md#run-a-procedure-in-the-current-folder). To change tools on Home and the sidebar use their [separate settings](browsing.md#start-on-home).

## Viewer preferences

<p align="center">
  <a href="../.github/images/pdf-settings.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/pdf-settings.png">
    <img src="../.github/images/pdf-settings.png" width="42%" alt="PDF page controls with reading direction and single or continuous layouts"></picture></a>
  <a href="../.github/images/video-settings.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/video-settings.png">
    <img src="../.github/images/video-settings.png" width="42%" alt="Video exit behavior, gesture switches and a preview of subtitle appearance"></picture></a>
</p>

- **Settings → PDF viewer** controls full screen, tap and swipe navigation, page direction and layout. See [reading and editing PDFs](documents.md#pdf-viewer-and-editor).
- In **Settings → Video player**, choose the exit behavior, turn [gestures](media.md#video-gestures-and-rotation) on or off and customize [subtitle appearance](media.md#subtitle-appearance). **Audio player** has a separate background play switch. See [playback options](media.md#background-play-and-picture-in-picture).
- Use **Settings → Files and folders → Default apps** to change [how files open inside Luna](documents.md#opening-files). Use **Open with Luna** for [what other apps can send to Luna](android.md#save-with-luna).

## Advanced settings

- **Security** and **Playback** control [app lock](#app-lock) and what keeps playing while Luna is locked.
- **Navigation** controls [history in new tabs](browsing.md#paths-and-tabs) and whether [Open in system files app](browsing.md#android-data-and-obb-folders) starts a new window.
- **Operations** sets the defaults for [verification](operations.md#transfer-verification), [overwriting before deletion](operations.md#delete-and-restore), [how much history to keep](operations.md#operations-and-history) and [temporary local copies](#temporary-local-copies).
- **Operation performance** sets [how many jobs and transfers run together](operations.md#operation-performance), including multipart uploads to B2.
- **Startup** controls [emoji font requests](#privacy-and-diagnostics). **Reset** returns [settings to their defaults](#reset-all-settings).

### Temporary local copies

Open **Settings → Advanced → Operations → Temporary local copies**. Luna reads files directly when possible. Some tasks need a working file in Luna’s private storage, for example opening an archive from a server that only supplies a stream, saving an attachment after the sender closes, or retrying a B2 upload part.

| Choice | What happens when a copy is needed |
| --- | --- |
| **Allow** (default) | Luna creates working files automatically when needed, including to avoid downloading a large JPEG repeatedly during metadata edits. |
| **Ask every time** | Luna explains why it needs the copy. **Allow once** covers that use for this operation, including files in the same batch. Another operation asks again. If Luna is closed or locked and cannot ask, the step stops. |
| **Block** | Luna skips optional disk caches and refuses steps that require a working file. |

Small previews stay in memory. If a preview outgrows the memory limit, Luna checks this setting before continuing on disk.

A viewer may open directly even when saving an edit needs a copy. For example, converting a CSV reads the original as a stream. The converted output still needs to stay available while the save is queued, including during a name conflict.

This setting leaves [vault protections](vaults.md#file-vaults) in force. **Allow** never permits a temporary plaintext copy of a vault file. It also leaves normal destination writes alone, including the partial files Luna uses to publish a completed transfer safely.

## App lock

<p align="center">
  <a href="../.github/images/advanced.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/advanced.png">
    <img src="../.github/images/advanced.png" width="39%" alt="Advanced settings for app lock, playback, tab history and transfer verification"></picture></a>
</p>

First set up a screen lock on the device. Under **Settings → Advanced → Security**, enable **App screen lock**. Set **App lock timeout** in hours, minutes and seconds. Clear all three fields for **Immediate**. For a short trip to another app, set **Minutes** to `2` and leave the other fields empty. Returning within two minutes normally skips the prompt.

| Control | What it protects |
| --- | --- |
| **App screen lock** | Returning to Luna’s interface. Other apps can still open files they have permission to access. |
| [Credential vault](network.md#credential-vault) | Stored sign-ins, including network passwords and application keys |
| [File vault lock](vaults.md#locking-and-screen-privacy) | Access through the unlocked vault, with a separate timeout and an immediate **Lock vault** command |

In split screen, changing focus or pulling down the notification shade can leave an unlocked ordinary folder visible. When returning through Recents before the timeout, Luna can restore the folder. If the pane is locked, tap **Unlock Luna**. Protected vault views are concealed on focus loss.

Under **Advanced → Playback**, **Allow background playback while Luna is locked** covers audio and video. **Allow picture in picture while Luna is locked** is independent. Both are on by default. The [player’s exit behavior](media.md#background-play-and-picture-in-picture) still decides what to do when you leave. If a disabled permission causes Luna to stop playback, it can post a notification naming that setting when notifications are allowed. Vault videos cannot enter picture in picture. Locking a vault stops its playback.

## Export and import

<p align="center">
  <a href="../.github/images/export-settings.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/export-settings.png">
    <img src="../.github/images/export-settings.png" width="39%" alt="Selecting which settings to export by category"></picture></a>
</p>

To copy just your theme and menus to a second device, choose **Settings → Export and import → Export settings**. Tap **None**, then choose **Appearance** and **Explorer actions**. Open either category to pick individual options. Add **Home screen** and **Sidebar** if you also want their layouts. Check the counts, export and choose where to save `LunaExplorer-settings-YYYY-MM-DD.json`.

**Review sensitive items before saving.** The settings file is readable JSON. **All** can select credentials too, even when those items started unchecked. Network credentials, vault locations, vault passwords and remote vault logins have separate controls. Sensitive exports require authentication and can contain plaintext secrets. Even bookmarks and folder paths can disclose private names. Avoid putting such a file into an ordinary shared or synced folder. See [vault settings and bookmarks](vaults.md#vault-hub-and-bookmarks) for what to include together.

### Review an import

1. On the receiving device, open **Settings → Export and import → Import settings** and choose the JSON file. Check the source version and the counts of new, replaced, unchanged or unreadable settings.
2. Tap **Changes** to hide unchanged settings. **Warnings** narrows the list to things that need attention. You can use both filters. **All** and **None** affect only the visible settings, so clear both filters before making your final check.
3. Open a category to compare current and incoming values. For lists such as bookmarks, use **Show entries** to exclude individual items. Review paths marked **Not on this device** and skip any you won’t be able to use.
4. Check the total on **Import**, tap it and authenticate if prompted. Read the result. Luna can apply some choices even if others were refused. It leaves unknown settings alone.
5. Recheck saved folders, access grants and account connections. Imported [procedure schedules](procedures.md#schedules-and-run-history) start disabled. Preview the steps with the new device’s paths before enabling them.

**Open tabs, recent locations and ordinary [file tags and comments](browsing.md#file-tags-and-comments) stay on the original device.** Exporting a virtual folder carries its definition and sources. The receiving device builds its own index. [Copy your files](operations.md#copy-and-move) separately. For a [file vault](vaults.md#file-vaults), lock it before copying its container or backing folder.

## Reset all settings

Use **Settings → Advanced → Reset all settings** for a fresh configuration. This restores preferences, per-folder view and sort settings and bookmarks managed by settings switches. It leaves your own bookmarks, files and granted access in place. To forget a single file handler, [reset that default](documents.md#opening-files) instead.

## Privacy and diagnostics

There are no analytics or automatic crash uploads. Luna’s optional local log is off by default. Network storage, remote vaults and SSH contact the servers you choose. When [reading an EPUB](documents.md#epub-and-office-documents), keep external content offline or approve the specific addresses for the current opening. New addresses require approval.

Luna uses native renderers for the terminal, document previews and subtitles. On Android 9 and later it also blocks Android System WebView from starting in its process, including through libraries, to prevent WebView’s crash reporter from starting. See [Android WebView reporting](https://developer.android.com/develop/ui/views/layout/webapps/webview-privacy).

**Settings → Advanced → Startup → Request updated emoji font on startup** is off by default. Enabling it sends the font name `emojicompat-emoji-font` to the device’s font provider.

### Diagnose a problem

1. For a file operation, open [Operations](operations.md#operations-and-history) and inspect the affected entry. Check which files actually arrived before running it again.
2. For a reproducible app problem, open **Settings → Local logging**, enable **Record local log**, repeat the smallest set of steps that reproduces it, then turn recording off.
3. Choose **View log** to inspect the result. **Copy all** puts the retained text on the system clipboard. **Save** lets you choose the folder and name. Review the text for private information before sharing it. For vault issues, use a temporary vault and sample filenames if you can reproduce the problem that way.
4. Open **Settings → About** for the version and build number. When [reporting an issue](https://github.com/LunaFOSS/lunaexplorer/issues), include those, your Android version, the storage type and steps to reproduce. Keep passwords, server keys, sensitive files and exported settings out of reports.

Use **Clear** in **View log** to remove the recorded entries. The log keeps a limited amount of recent text, so save what you need soon after reproducing the problem. Clearing it leaves any copies you saved separately.

### About and licenses

Open **Settings → About** to check the app version and build number. Tap **Open source licenses** and choose **Third-party notices** or **App license**. Search the text for a library name or a license term. Both documents are available offline.

<p align="center">
  <a href="../.github/images/licenses.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/licenses.png">
    <img src="../.github/images/licenses.png" width="39%" alt="Open source licenses with the Third-party notices tab selected and a search button"></picture></a>
</p>

---

[← Sharing and Android integration](android.md) · [Back to top](#settings-privacy-and-troubleshooting) · [User guide](../GUIDE.md)
