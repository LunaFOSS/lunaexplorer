# Stored procedures

[Luna Explorer](../README.md) · [User guide](../GUIDE.md) · [All chapters](../GUIDE.md#chapters) · [Find a task](../GUIDE.md#find-a-task)

[Build and preview](#build-and-preview-a-procedure) · [Current folder](#run-a-procedure-in-the-current-folder) · [Filters](#match-names-and-filter-files) · [Dates](#dates-and-times-in-paths) · [Gather files](#gather-files-from-subfolders) · [Tag copies](#tag-successful-copies) · [Backups](#one-way-backups) · [Conditions](#conditions-and-failures) · [Schedules](#schedules-and-run-history)

A stored procedure is a sequence of file actions you can run again. Use fixed locations for a recurring backup, or supply the folder when you run it to apply the same steps to different projects. Open **Stored procedures** from Home, the sidebar or Settings.

<p align="center">
  <a href="../.github/images/procedures.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/procedures.png">
    <img src="../.github/images/procedures.png" width="32%" alt="Saved procedures to organize recordings, back up notes and publish favorite photos"></picture></a>
  <a href="../.github/images/procedure-editor.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/procedure-editor.png">
    <img src="../.github/images/procedure-editor.png" width="32%" alt="A procedure that copies tagged images into a dated folder and adds a Published tag"></picture></a>
  <a href="../.github/images/procedure-step.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/procedure-step.png">
    <img src="../.github/images/procedure-step.png" width="32%" alt="A procedure step that matches tagged JPEG files under a Camera folder"></picture></a>
</p>

## Build and preview a procedure

1. Tap **Add procedure**, enter a **Procedure name** and choose **Add step**.
2. Choose an action and fill in the source and destination where needed. **Browse** lets you choose a file or navigate into a folder and tap **Choose this folder**. You can also specify a path beneath the location you choose.
3. Set the name conflict policy, verification and any conditions for the step. Tap **Save step**. Add further steps, clone a step to change just a few settings or reorder them. Give similar steps distinct labels under **Step options**.
4. Choose **Preview**. Review the current matches, target folders, conflicting names and any steps that depend on earlier changes. Preview leaves the files alone. Luna resolves locations again as each step runs, so a later step can use a folder created by an earlier one.
5. Tap **Save procedure**. Choose **Run** on the procedure when you’re ready. Use the bookmark icon to put a shortcut on Home, in the sidebar or both.

| Action | Use it for |
| --- | --- |
| **Copy**, **Move** | Transfer specific items or gather matching items into a destination. **Create missing folders** builds missing parts of the destination path. |
| **Copy changes** | [Back up new and changed files](#one-way-backups) while preserving their relative paths. |
| **Create folder**, **Rename** | Make a named folder under the destination or give a single matching item a new name. |
| **Create archive**, **Extract archive** | Choose an output name, format and compression for a new archive, or extract a single matching archive with an optional output folder name. Use manual extraction for password-protected archives. |
| **Add tag**, **Remove tag** | Change a [file tag](browsing.md#file-tags-and-comments) on selected sources or the originals or copies from an earlier copy step. |
| **Delete empty folders** | Work up from the deepest folders, leaving the starting folder and nonempty folders in place. |
| **Delete permanently** | Remove the matched items, including the contents of a matched folder, bypassing the recycle bin. Review the preview carefully. |
| **Stop procedure** | End a run early, usually when an earlier step meets a condition. |

After a preview, check any **May change after** message. A step that moves files into a new folder can change what a later step finds there. **No matches now** reports what’s in the folder at preview time. A folder marked **and contents** in a permanent deletion includes everything inside it.

To change an existing procedure, tap **Edit**. Use the arrows to reorder steps or the copy icon to insert a clone immediately after a step. If you can’t move or remove a step, check whether a later condition or tag action uses it. Change the dependent step first.

Under **If a name exists**, choose **Stop**, **Skip**, **Keep both** or **Replace** where offered. Plan for collisions before scheduling. For transfers and archives, **Verify (SHA-256)** can be **On**, **Off** or **Default**. **Default** takes the Advanced setting at the time Luna queues the run, including scheduled runs. Vault locations belong to an unlocked session and cannot be used in stored procedures.

For [Backblaze B2](network.md#version-history-and-hidden-files), check **Step options → Keep older versions** on each **Move**, **Rename** or **Delete permanently** step that removes a B2 source. Turning it on hides the old name and leaves previous versions subject to bucket retention. It starts off, which can permanently remove every version of the source name if the account has permission. Set the switch in the procedure itself before scheduling.

## Run a procedure in the current folder

Choose **Current folder** for a source, destination or both. To work on a child location, enter a relative path such as `Inbox/Photos` beside it. For a move, rename or permanent deletion, specify a child path or match items inside the folder. The folder you choose at run time is the starting point.

**Show in Folder actions** turns on the first time you use **Current folder**. You can also enable it for a procedure with fixed locations. Navigate to a project, choose **⋮ → Stored procedures**, select your procedure and check the folder before choosing **Preview** or **Run**. Only the places marked **Current folder** change. Fixed locations keep pointing to their original targets.

If you start a folder-dependent procedure from the procedure list or a bookmark, Luna asks you to choose the folder. These procedures run manually. Use fixed locations to enable a schedule.

## Match names and filter files

**File or folder** selects a specific item. **Match names** looks inside a folder. Use **Add source** when a step needs several inputs. The name pattern applies to each name and is case-sensitive. `*` matches any number of characters and `?` matches one. For example, `IMG_????.jpg` matches `IMG_0421.jpg`. To match several capitalizations, use `*` with a custom extension rule and leave **Match case** off.

**Items** narrows the results to files, folders or categories such as **Media files**, **Images**, **Documents**, **PDFs**, **Code** or **Archives**. A folder match brings its contents with it. Choose **Files** or a file category to test each file individually.

**Scope** also applies to **Delete empty folders** and **Copy changes**. Suppose you start at `Trips`.

| Scope | Files considered | Folders eligible for empty-folder cleanup |
| --- | --- | --- |
| **Top level only** | `Trips/notes.txt` | Direct children such as `Trips/Iceland` if already empty |
| **All levels** | Direct files and nested files such as `Trips/Iceland/Day 1/map.pdf` | Every descendant, including folders emptied earlier in the same step |
| **Subfolders only** | Files inside child folders at any depth. Skips `Trips/notes.txt`. | Folders beneath the direct children. Preserves `Trips/Iceland` even when empty. |

Set **Tag filter** to require a particular label. For several rules, expand **Custom filters** and choose **All**, **Any** or **None**. Each rule has a field, operator and value.

- Match text in the name, extension, relative path, MIME type, tags or comment. Use **Matches pattern** for wildcards or **Matches regex** for a regular expression. **Exact tag** requires the actual label including capitalization.
- Choose **File type** or **Hidden** for a list of values. Enter size in bytes and modification age in days.
- To gather CSV and TSV files, use `*`, choose **Files** and set **Match** to **Any**. Add **Extension → Equals** once with `csv` and again with `tsv`. Extensions here omit the dot.

**Ignore missing sources** lets a step use the inputs it can find. If every source is missing, it succeeds with no completed items. Missing destinations, permission errors and failed connections can still stop the step. **Copy changes** requires both folders and omits this option.

## Dates and times in paths

Tap a token below an input to insert it at the cursor or replace the selected text. Use `{date}` for `yyyy-MM-dd`, `{time}` for `HH-mm-ss` or `{datetime}` for `yyyy-MM-dd_HH-mm-ss` in names, child paths and source patterns. Every step uses the device’s local time at the **start of the run**. Even if a job passes midnight, two steps referring to `Backups/{date}` use the same folder. Type `{{date}}` to put the literal text `{date}` in the name. Unrecognized tokens stay as typed.

## Gather files from subfolders

To collect every nested photo, video and audio file in the project folder and then remove empty subfolders, create a manual procedure with two steps.

1. Add **Move**. Under **From**, choose **Match names → Current folder**. Leave the child path empty, use `*` as the pattern, select **Media files** and set **Scope** to **Subfolders only**. For all file types, choose **Files** instead.
2. Under **To**, choose **Current folder** with no child path. Set **If a name exists** to **Keep both** so files with the same name from different subfolders are retained. Save the step.
3. Add **Delete empty folders**, choose **Current folder** and set **Scope** to **All levels**. Save the step and preview the procedure on a small folder first. Cleanup evaluates the tree after the move. It can remove folders that were already empty before the run.
4. Save the procedure. Open a project folder and use **⋮ → Stored procedures** to run it there.

The move leaves files already in the project root alone. Cleanup checks the deepest folders first, skips links and the recycle bin, and preserves folders containing anything left behind. If cleanup should run only when the move transferred something, add a **Completed items** condition for the first step.

## Tag successful copies

To publish a selection of photos and mark the ones you’ve already handled, create a **Copy** step. Under **Match names**, use **Current folder** with the relative path `Camera`. Choose **Images**, set **Tag filter** to `Favorite` and choose **All levels**. For the destination use **Current folder** with `Portfolio/{date}` and enable **Create missing folders**.

Add an **Add tag** step with `Published` as the tag. Under **Use items from**, choose the earlier **Copy** step. Choose **Successfully copied originals** to mark your source photos or **Successful copies** to label the new files. Only successful transfers qualify. If the copy step can fail partway through and you still want successful items tagged, set its **On failure** option to **Continue**.

## One-way backups

Use **Copy changes** to keep one folder backed up in another without removing files that exist only at the destination.

1. Create the two folders first. For example, choose your phone’s `Field notes` as the source and `Backups/Notes` on a server as the destination. Keep each folder outside the other.
2. Choose **All levels** to preserve the nested files and their paths. Hidden entries are included. In **Exclusions**, put one relative path or pattern on each line. A pattern without a slash, such as `*.tmp`, matches names at any depth. `Drafts/*.pdf` matches PDFs directly under `Drafts`. Excluding the directory `Drafts` itself skips that entire branch.
3. Choose whether to **Compare all files with SHA-256**. This reads contents even when saved metadata matches. **Verify (SHA-256)** separately checks newly written copies and any previously unverified backup files before Luna relies on them.
4. **Preview** the backup. Review **Copy**, **Update** and **Conflict** entries. **Check contents** means Luna needs to compare the files when the procedure runs.
5. Save the procedure and run it manually. Inspect **History** before enabling a schedule.

<p align="center">
  <a href="../.github/images/backup-preview.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/backup-preview.png">
    <img src="../.github/images/backup-preview.png" width="39%" alt="Copy changes preview with a conflict for Packing list.txt and one file only at the destination"></picture></a>
</p>

A new source file gets copied. A changed source can update a destination that still matches the last recorded backup. If the destination differs from both the source and the last backup, Luna reports a conflict. This can also happen on the first run if an existing file with the same path has different contents. Other files may already have been copied when a conflict is reported. Inspect both files and move aside any version you need to keep before rerunning. Deleting a source file leaves its backup in place.

## Conditions and failures

Under **Run when**, choose **Always** or **Conditions**. Choose an earlier step and test for **Succeeded**, **Failed**, **Skipped**, **Completed items** or **No completed items**. With several conditions, choose **All conditions** or **Any condition**.

For example, if a step copies today’s invoices, make the next archive step depend on **Completed items**. A pattern that finds nothing can succeed with zero completed items. A step whose conditions were false is skipped. Automatic destination creation doesn’t count as a completed item.

Use **Skipped** for a branch that didn’t run. **No completed items** requires a step that actually ran and produced nothing. A failed step can still have completed items. To act only on complete success with output, check both **Succeeded** and **Completed items** under **All conditions**.

The default **On failure → Stop procedure** ends the run at an error. Set the earlier step to **Continue** if a later step should handle its failure. You can also use a conditional **Stop procedure** action to end a run deliberately. Completed changes remain, and a run with failures still reports them even if a later step succeeds.

## Schedules and run history

With fixed locations, enable **Schedule**. Choose **Repeat** and enter the time in the device’s local time zone.

- **Once** needs a future date and time under **Run at**. Use the calendar and clock or type `yyyy-MM-dd HH:mm`.
- **Interval** runs every specified number of minutes, with a minimum of 15.
- **Daily** uses a 24-hour **Hour** and **Minute**. **Weekly** also lets you choose multiple days. For a weekday backup at 8 PM, set `20` and `00` and leave only Monday through Friday selected.

<p align="center">
  <a href="../.github/images/schedule.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/schedule.png">
    <img src="../.github/images/schedule.png" width="39%" alt="Weekly schedule set to 20:00 Monday through Friday, with separate notification switches"></picture></a>
</p>

Choose **Save procedure**. To pause future runs, open **Edit**, turn off **Schedule** and save again. Luna checks for due work about every 15 minutes using Android’s WorkManager. Android may delay background work further. Choose **Notify on success** and **Notify on failure** independently.

Scheduled jobs need the same access as a manual run, including available server credentials or a connected Shizuku helper where required. Runs of one procedure never overlap. An unsuccessful or interrupted run pauses automatic execution until a manual run succeeds. Imported procedures retain their notification and schedule settings, with schedules disabled until you enable them again.

Open **History** beside a saved procedure for past runs. Use **Cancel run** on a queued or active run, or **Report** on a finished one. You can also follow the steps in [Operations](operations.md#operations-and-history).

---

[← File operations and archives](operations.md) · [Back to top](#stored-procedures) · [User guide](../GUIDE.md) · Next → [Network storage and terminals](network.md)
