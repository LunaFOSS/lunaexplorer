# Network storage and terminals

[Luna Explorer](../README.md) · [User guide](../GUIDE.md) · [All chapters](../GUIDE.md#chapters) · [Find a task](../GUIDE.md#find-a-task)

[Setup](#network-storage) · [SMB](#smb-shares) · [FTP and FTPS](#ftp-and-ftps) · [SFTP and SSH](#sftp-and-ssh) · [WebDAV](#webdav-folders) · [Backblaze B2](#backblaze-b2) · [B2 versions](#version-history-and-hidden-files) · [Credentials](#credential-vault) · [Thumbnails](#remote-thumbnails-and-data-use) · [Terminal](#terminal)

## Network storage

Open **Settings → Network**, choose the service and add an account. Use a name you’ll recognize in Locations. If you have a local network share and a remote backup of it, names like `Studio NAS` and `Photo backups` make it easier to check the destination in a transfer.

<p align="center">
  <a href="../.github/images/network.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/network.png">
    <img src="../.github/images/network.png" width="42%" alt="Network settings for SMB, Backblaze B2, FTP, SFTP, SSH and WebDAV"></picture></a>
  <a href="../.github/images/network-smb.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/network-smb.png">
    <img src="../.github/images/network-smb.png" width="42%" alt="Saved SMB servers, credential settings and thumbnail limits"></picture></a>
</p>

| What you have | Where to start | What to enter |
| --- | --- | --- |
| A shared folder on a NAS or computer | [SMB](#smb-shares) | Server and share name |
| A file transfer server | [FTP or FTPS](#ftp-and-ftps) | Host, TLS mode and remote root |
| An SSH account with file access | [SFTP](#sftp-and-ssh) | Host, user, password or private key |
| A WebDAV folder, including Nextcloud | [WebDAV](#webdav-folders) | HTTPS folder URL and optional login |
| An object storage bucket | [Backblaze B2](#backblaze-b2) | Key ID, application key and optional bucket |
| A remote shell | [SSH](#terminal) | An SSH login with shell access |

A regular connection shows the server’s files as they’re stored. To open an encrypted collection, use [Cryptomator](vaults.md#cryptomator) for WebDAV or S3, or [LunaLockbox](vaults.md#lunalockbox) for WebDAV or SMB. The vault supplies the decrypted view. S3 access in Luna is specific to Cryptomator.

**After adding a storage account**, open it from **Locations** and check the starting folder. To edit or remove it, return to its page in **Settings → Network** and tap the account. **Remove** (**Remove server** on WebDAV) forgets the connection in Luna. Files on the server stay in place. To keep the account and clear just its login, use the [credential vault](#credential-vault).

For a folder you want to open in another app, [add it to the document provider](android.md#document-provider). You can keep it read-only even when the server grants you write access.

### SMB shares

1. Open **Settings → Network → SMB → Add an SMB server**. Enter a name and the server’s hostname or IP address, such as `nas.example.org`. The default port is `445`.
2. For `smb://nas.example.org/Photos/Iceland`, enter `Photos` under **Share** and browse to `Iceland` after connecting. Leaving **Share** blank asks for the server’s shares. If listing them is restricted, enter the known share directly.
3. Enter the user and password, plus a domain or workgroup if the server requires one. Choose **Connect as a guest** only for a share intended for guest access.
4. Review the connection options, save and open the new location. For quick access to a nested folder, [bookmark it](browsing.md#bookmarks-and-shortcuts).

Under **More options**, **Encrypt where the server can** lets Luna connect even when SMB3 encryption is unavailable. Choose **Require encryption** if you only want encrypted sessions. You can also require signing, follow DFS referrals to shares on other servers, set a timeout and choose the lowest and highest SMB dialect. Luna supports SMB 2.0.2 through 3.1.1. If negotiation fails, compare the allowed dialects and requirements with the server’s configuration. A server that accepts only SMB1 needs a newer protocol. An ordinary share working in the browser does not guarantee that the server supports [Lockbox writes](vaults.md#lunalockbox).

### FTP and FTPS

Choose **Network → FTP** for both plain FTP and FTP over TLS. Select the security mode the server provides. **Explicit TLS** is the default. Luna uses port `21` for explicit TLS or plain FTP and `990` for implicit TLS unless you change it. Choose **Anonymous** or enter the user and password. Set **Root folder** to the remote directory to browse, starting with `/` if that is your account’s root.

Luna supports creating folders, uploads, downloads, renames, moves, deletion and replacing files on FTP and SFTP where the server permits them. During a replacement, the old file stays under a backup name until the new file is in place. FTP and FTPS ask before overwriting or merging. Another client can change a file between the FTP name check and the command. If several people are editing the same directory, use a separate name and compare the results first.

### SFTP and SSH

Set up browsing under **Settings → Network → SFTP** or shell access under **Settings → Network → SSH**. Open a saved SFTP location in **Locations** or choose an SSH account in **Terminal**. Both use the same saved servers, login credentials and trusted host keys. A server can allow one service without the other.

If a legacy server fails during negotiation, check that it offers current SSH algorithms and host keys. An RSA key can use RSA-SHA2 signatures.

1. Enter the host, port (normally `22`) and user. For SFTP, set the starting folder as the server presents it to this account.
2. Supply a password or choose **SSH key → Import private key** for a key file up to 64 KiB. For an encrypted key, also enter its passphrase.
3. Test the connection. Compare the SHA-256 fingerprint with the host key supplied by the server administrator before tapping **Trust host key**. If a remembered key changes, confirm the replacement independently before using **More options → Forget host key**. Trust the verified key to enable **Save**.
4. Save and open the account. Testing from the SSH page checks authentication without requiring SFTP. The server can still restrict shell access.

### WebDAV folders

For a regular WebDAV share choose **Network → WebDAV → Add a WebDAV server**. Enter the full **HTTPS folder URL**. For Nextcloud an example is `https://cloud.example.org/remote.php/dav/files/mira/`. Use the account’s actual WebDAV address and an app password. Leave **Username** empty for anonymous access. Choose **Test connection**, then **Save**. See [Nextcloud’s WebDAV instructions](https://docs.nextcloud.com/server/stable/user_manual/en/files/access_webdav.html) for finding the URL.

<p align="center">
  <a href="../.github/images/webdav-location.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/webdav-location.png">
    <img src="../.github/images/webdav-location.png" width="39%" alt="WebDAV server editor showing the HTTPS folder URL, username and Test connection button"></picture></a>
</p>

**Ordinary WebDAV locations are read-only.** Open files, download them or copy a folder to another destination for editing. The [vault settings](vaults.md#file-vaults) handle encrypted writes separately on supported WebDAV servers.

#### Certificate review

If Android cannot verify the server certificate, use **Test connection** or **Review certificate** in the folder. Check the host and port, then compare the displayed SHA-256 fingerprint with a trusted copy from the server administrator. If you cannot confirm it, cancel.

- **Trust for this session** lasts until Luna restarts.
- **Remember approval** applies to that exact certificate on that HTTPS host and port. The same approval also applies to Cryptomator and LunaLockbox.
- To inspect or forget approvals, return to **Settings → Network → WebDAV**. A renewed certificate can require a new review.

### Backblaze B2

Open **Network → Backblaze B2 → Add a B2 account**. Enter a name, **Key ID** and **Application key**. Luna supports keys for one bucket, multiple buckets or the whole account. Leave **Bucket** blank to browse the buckets available to the key, or enter one allowed bucket name to open it directly. The key’s file prefix and capabilities still apply.

Luna saves B2 folder listings on this device. Use **Refresh** after uploading or deleting from another client. **Clear cached lists** in B2 settings removes the saved listings for all accounts. To clear one account, open it and use **More options → Clear cached lists**. The next visit reads from the service again. A folder in B2 is a prefix shared by object names, so it may disappear when you remove its last file.

Large uploads can use multiple parts. The default part size is 100 MB. In the account’s **More options**, set **Upload part, MB** between 5 and 5,000, subject to the server minimum. Control **Parallel B2 multipart uploads** under **Settings → Advanced → Operation performance**. A B2 move or rename can copy a file on the server. Enabling **Verify (SHA-256)** for a rename or batch rename reads both the source and the new copy over the network before removing the source.

#### Version history and hidden files

| Goal | Steps |
| --- | --- |
| Get an earlier copy | Select a file and choose **More → Version history**. Use the date and size to identify a version, tap **Download** and choose a destination and filename. |
| Make that version current | Choose **Restore as latest** beneath an older version. Check the timestamp, choose whether to verify, then tap **Restore**. Follow the new version in [Operations](operations.md#operations-and-history). The retained history stays available. |
| Recover a file that disappeared | Open the containing folder, an ancestor or the bucket and choose **Folder actions → Tools → Recover hidden files**. The list includes files hidden in subfolders. Use **Load more** to continue, then tap the path to open its version history. |
| Change how removal works | In B2 settings under **Deleting**, choose **Ask every time**, **Hide, keeping old versions** or **Delete every version**. |

<p align="center">
  <a href="../.github/images/b2-versions.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/b2-versions.png">
    <img src="../.github/images/b2-versions.png" width="32%" alt="Version history of Field journal.pdf with Download and Restore as latest for older versions"></picture></a>
  <a href="../.github/images/b2-restore.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/b2-restore.png">
    <img src="../.github/images/b2-restore.png" width="32%" alt="Confirming an older version by timestamp with optional SHA-256 verification"></picture></a>
  <a href="../.github/images/b2-hidden.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/b2-hidden.png">
    <img src="../.github/images/b2-hidden.png" width="32%" alt="Recover hidden files listing paths and timestamps from several subfolders"></picture></a>
</p>

If an action is missing, check the key’s permissions. Viewing history needs `listFiles`, downloading needs `readFiles` and restoring also needs `writeFiles`. For a key restricted by name prefix, Luna must be able to create a temporary file in the same folder.

**B2 uses versions instead of Luna’s recycle bin.** Hiding keeps stored versions, which continue to take up space until removed under the bucket’s retention rules. **Delete every version** can permanently remove your recovery copies. A key with write permission but no `deleteFiles` permission can only hide files. See [Backblaze file versions](https://www.backblaze.com/docs/cloud-storage-file-versions).

- **Ask every time** is the default for browser deletions. In the confirmation, **Don’t ask again this session** remembers your answer temporarily. **Always do this** saves the version choice in Settings. Separate [deletion warnings](operations.md#delete-and-restore) can still appear.
- Moving or renaming a B2 file removes its old name without a separate version prompt. These actions and a delete from the viewer keep the old versions unless **Delete every version** is already selected.
- In a [stored procedure](procedures.md#build-and-preview-a-procedure), check **Step options → Keep older versions** on each delete, move or rename step where you want to preserve history. This switch starts off and is independent of the browser setting.

## Credential vault

Open **Settings → Credential vault** to manage SMB, FTP and WebDAV passwords, SFTP and SSH credentials, B2 application keys and remembered file vaults. A network account describes where to connect. Its saved credential supplies the login. **Forget saved credential** lets you keep the account while removing its saved secret.

- **Require device authentication for network credentials** controls access to network logins. Set up a device screen lock first. When authentication is enabled, use **Unlock** before a task and **Lock now** when you finish. Existing connections can stay open. New connections that need the saved login require another unlock.
- Under **Manage network credentials**, tap an account to edit it or its trash icon to forget the saved credential. Luna may ask for authentication again when saving a change.
- **Manage vault credentials** opens remembered file vaults. Their saved logins have separate authentication requirements. See [Vault hub and bookmarks](vaults.md#vault-hub-and-bookmarks).
- **Discard the vault** removes stored network credentials, remembered vault locations and saved vault logins. Make sure you have another way to open the affected accounts and vaults before confirming. It does not delete files from the servers.
- If an app using Android’s picker cannot open a shared network folder, unlock the credentials in Luna and reopen the folder. If you changed the connection’s identity, [add the shared folder again](android.md#document-provider).

## Remote thumbnails and data use

Under **Settings → Network**, open **SMB**, **FTP**, **SFTP** or **Backblaze B2** to set **Network thumbnails** for that service. The limit starts at 25 MB per thumbnail. It limits the bytes Luna can read, so even a large file can have a preview. For a metered connection choose **Off** or **10 MB**. To set another limit, choose **Custom**, enter a whole number of MB and tap **Save**. **Unlimited** can make browsing a large media folder expensive. Opening the file itself can still transfer its contents.

For PDF thumbnails and APK icons, Luna reads the parts it needs directly from storage. APK previews support bitmap, vector and layered adaptive icons. If Luna cannot seek in the file, the preview exceeds the data limit, or the icon format is unsupported, the generic icon stays in place. Browsing does not save a temporary copy of the document or package.

The [thumbnail quality sliders](settings.md#thumbnail-quality) set the requested image resolution separately. For encrypted content check [vault previews](vaults.md#vault-previews) too. If transfers are competing with browsing, adjust [operation performance](operations.md#operation-performance).

## Terminal

Open **Terminal** in Home’s tools or from **Page actions → Tools**. Choose **Local shell** or a saved SSH account. **Add an SSH server** opens the account editor. An ordinary SSH session starts the server’s usual shell in its default directory, regardless of the SFTP root folder.

<p align="center">
  <a href="../.github/images/terminal.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/terminal.png">
    <img src="../.github/images/terminal.png" width="39%" alt="The terminal chooser with a local shell and three saved SSH accounts"></picture></a>
</p>

### Work from a folder

1. In a directly accessible local or SFTP folder, choose **Folder actions → Tools → Open terminal here**. To use specific files, select them and choose **More → Open terminal here**.
2. Use **Insert paths** to insert the selected paths or **Insert cd** to prepare a directory change. Check the quoted text before pressing Enter. Luna does not submit it for you.
3. Opening another folder on the same account can resume the existing shell. Use **Insert cd** to change directories. For another account, use **New session here** and confirm disconnection.
4. Choose **Files** to browse while keeping the session open. Returning to files refreshes the listing. Open Terminal again to resume the session.

For example, select two local text files in one folder, choose **Open terminal here**, type `wc -l ` with a trailing space and use **Insert paths**. If the shell provides `wc`, Enter now counts the lines in each file. A filename with spaces stays one argument.

The local shell is Android’s `/system/bin/sh` running as Luna’s app user. The path appears above the `$` prompt. Available tools come from Android. Neither root nor Shizuku privileges carry into the shell. **Shell commands run directly** and bypass Luna’s operation queue, verification and recycle bin.

For a remote folder launch the server needs a POSIX `sh` before switching to the configured login shell. If an SFTP account is confined to a separate directory tree, its path may have a different meaning in SSH. Paths with control characters use dollar-single-quote syntax supported by Bash, Zsh and Android’s shell.

### Keyboard and session lifetime

Tap the terminal or choose **Keyboard** for the on-screen keyboard. Under **Settings → Terminal**, both **Tap to open keyboard** and **Disable keyboard suggestions** start on. Use **Tap for keyboard** and **No suggestions** in the session to change the same preferences. With a hardware keyboard, turn off **Tap for keyboard** to keep the screen clear.

Scroll the row of extra keys sideways for Ctrl, Esc, Tab, arrows and F1–F12. Hold a word in the output, drag to extend the selection and choose **Copy**. **Paste** reads the system clipboard. A full-screen program that handles mouse events can receive taps and drags directly.

An active session uses a foreground service while you switch apps. Its notification lets you return or disconnect. Closing the terminal or removing Luna from Recents disconnects it. Use a server-side session manager such as `tmux` or `screen` if a remote job must survive disconnects.

---

[← Stored procedures](procedures.md) · [Back to top](#network-storage-and-terminals) · [User guide](../GUIDE.md) · Next → [File vaults](vaults.md)
