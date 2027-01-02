# Photos, conversion and playback

[Luna Explorer](../README.md) · [User guide](../GUIDE.md) · [All chapters](../GUIDE.md#chapters) · [Find a task](../GUIDE.md#find-a-task)

[Images](#images-and-photo-editing) · [Editing](#photo-editor) · [Copy text](#copy-text-from-an-image) · [Photo metadata](#photo-metadata) · [Photoshop](#photoshop-files) · [Conversion](#file-conversion) · [Reduce size](#reduce-image-size)

[Playback](#audio-and-video) · [Gestures](#video-gestures-and-rotation) · [Background play and PiP](#background-play-and-picture-in-picture) · [Subtitles](#subtitles) · [Styling](#subtitle-appearance) · [Trimming](#cut-a-video) · [Video metadata](#video-metadata-and-sharing-clean-copies)

## Images and photo editing

Open a picture in **Image viewer**. Tap once to hide or show the controls. Pinch or double-tap to zoom, drag to inspect details and return to **Fit** to swipe between images. The counter shows your position in the current set. Actions in **⋮** apply to the image on screen. If you opened a [LunaLockbox](vaults.md#lunalockbox) search result, swiping stays within the matching images.

SVG previews use local content only. Parts of a drawing that depend on external resources may be missing.

For a supported animated GIF, tap **Frames**. Each thumbnail shows its frame number and delay in milliseconds. Open a thumbnail and use the arrows to step through the animation one frame at a time.

### Photo editor

<p align="center">
  <a href="../.github/images/photo-adjust.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/photo-adjust.png">
    <img src="../.github/images/photo-adjust.png" width="42%" alt="Saturation adjustment and live preview of an illustrated mountain lake"></picture></a>
  <a href="../.github/images/photo-draw.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/photo-draw.png">
    <img src="../.github/images/photo-draw.png" width="42%" alt="Brush, eraser, color and stroke size controls in the photo editor"></picture></a>
</p>

Tap **Edit photo** on a supported still image. Luna recognizes JPEG, PNG, WebP, BMP, HEIC, HEIF and AVIF for editing. Decoding depends on the device. For example, to label one part of a map before sending it to someone, crop to the area you want, draw the route and place a text label beside the meeting point.

| Tool | How to use it |
| --- | --- |
| **Transform** | Choose **Crop**, drag the handles and tap **Apply**. **Reset crop** restores the whole frame. Rotate left or right or flip horizontally or vertically. |
| **Adjust** | Pick **Brightness**, **Contrast** or **Saturation** and move the slider. Check the result at both **Fit** and **1:1**. |
| **Draw** | Choose a brush color and size. Switch to **Eraser** and set its size to remove part of your drawing while keeping the photo underneath. **Clear drawing** removes the strokes. |
| **Text** | Choose **Add text**, enter the label and set its size, color, font, bold and italic. Enter a hex color to match a specific shade. Drag the label into place. If labels overlap, select one by its text in the tool panel to edit or remove it. |

Use **Undo** and **Redo** to compare changes. Tap **Save a copy**, choose PNG or JPEG and review the destination. The drawing and labels become part of the saved picture. Keep the source if you might want a clean version later.

The editor accepts still images up to 320 megapixels, subject to decoder and memory limits. Large photos can start with a reduced preview. Zooming loads original pixels where supported. Check the dimensions beside **PNG** and **JPEG** before exporting. Large JPEGs and non-interlaced PNGs can produce a full-resolution PNG with your drawing and text applied.

### Copy text from an image

Open a still image and choose **⋮ → Copy text**. For a receipt with lots of small print, choose **Select area**, drag over the part you want and tap **Recognize selection**. **Reset** clears the region. **Recognize image** reads the whole picture. Check the result before copying it, especially names, totals and reference numbers. Recognition uses the on-device English model.

### Photo metadata

<p align="center">
  <a href="../.github/images/photo-metadata.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/photo-metadata.png">
    <img src="../.github/images/photo-metadata.png" width="42%" alt="Editable photo title, description, creator, keywords and camera details"></picture></a>
  <a href="../.github/images/photo-private-share.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/photo-private-share.png">
    <img src="../.github/images/photo-private-share.png" width="42%" alt="A choice of metadata fields to remove when sharing a photo"></picture></a>
</p>

Select a JPEG, PNG or WebP and choose **More → Edit metadata**. In [Explorer actions](settings.md#explorer-actions), this command is listed as **Edit or clear metadata**. These fields travel with the picture. Luna’s [file tags and comments](browsing.md#file-tags-and-comments) are managed separately.

- **Fields** lets you edit the title, description, creator, copyright, comment, keywords, rating, date taken, camera and lens details, software and coordinates.
- **Clear** lets you remove location, EXIF, XMP, IPTC or comments individually. **All personal metadata** selects all these categories. **Color profile** is separate because removing it can change how the picture looks.
- For a batch, select several photos before opening the tool. Set only the fields that should have the same value in every copy. **Unchanged** keeps each photo’s own value. **Clear value** removes a specific field and **Undo clear** cancels that choice. Choose **Save copies** and pick one destination folder.

Cleanup of supported Ultra HDR JPEGs preserves the gain map and the rendering information it needs. Other multi-image layouts can be unsupported. To remove details only from the copies you send to someone else, use [Share without metadata](#video-metadata-and-sharing-clean-copies).

### Photoshop files

<p align="center">
  <a href="../.github/images/psd-layers.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/psd-layers.png">
    <img src="../.github/images/psd-layers.png" width="42%" alt="Five layers with visibility controls under a Photoshop document preview"></picture></a>
  <a href="../.github/images/psd-inspector.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/psd-inspector.png">
    <img src="../.github/images/psd-inspector.png" width="42%" alt="A layered lighthouse illustration with the Horizon layer selected and opacity controls open"></picture></a>
</p>

Open a PSD or PSB under 2 GiB with **PSD viewer**. Luna can show a supported composite saved by Photoshop or build a preview from layers it understands.

1. Tap **Layers**. Drag the divider to give the canvas or the layer list more room. Use **Search layers** to find a name inside nested folders. **Layer folders** offers **Expand all** and **Collapse all**.
2. Tap the eye beside a layer to change visibility. Select a supported layer or group and use **Solo** to see it in isolation. Use **Exit solo** to restore the rest. Check **Opacity** to try a different strength.
3. Use **Compare with original** to check your changes. **Show current preview** brings them back. Tap **Full screen** on the canvas to see the current combination of visible layers. Back restores the controls.
4. Use **1:1** for original pixels where available. On a large canvas the center sharpens first. The transparency grid helps you distinguish empty pixels from a solid background.

**Save a copy** writes a layered file. Check the mode beside the dimensions. **Rename only** lets you change layer names while preserving their image data. Compatible 8-bit RGB raster files can also save visibility, opacity, blend modes and changes in layer order within a folder. Use **Undo** and **Redo** before saving. **Preview only** controls affect what you see and cannot be saved as layer edits. Leave Solo to see **Reset visibility**, **Reset opacity** or **Reset layer preview** when these temporary changes are active.

**Export PNG** renders the current view of the layers as a single image at full resolution where supported. For example, use **Solo** to export just one element. Switch back from **Compare with original** before exporting your edited version. If the button is disabled, wait for the current preview to finish. The embedded thumbnail alone cannot be exported this way. A suggested name ending in `-preview.png` indicates an approximate render. Check the result against the original, especially if the document relies on effects. **Embedded thumbnail** means you are seeing the small image stored in the document. If full-resolution detail is unavailable, the preview may still work. Memory and rendering limits can prevent loading detail in very complex files.

## File conversion

Select a supported file and choose **More → Convert file**. Pick the output format, tap **Save a copy** and review the filename and destination. Available formats depend on the source. Changing a filename extension alone leaves the underlying format unchanged.

<p align="center">
  <a href="../.github/images/photo-formats.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/photo-formats.png">
    <img src="../.github/images/photo-formats.png" width="42%" alt="Conversion formats including JPEG, lossless WebP, BMP and TIFF"></picture></a>
  <a href="../.github/images/photo-reduce.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/photo-reduce.png">
    <img src="../.github/images/photo-reduce.png" width="42%" alt="File size reduction with a quality slider, estimated savings and an image preview"></picture></a>
</p>

| Source | Outputs and examples |
| --- | --- |
| Still images | Convert supported stills such as JPEG, PNG, BMP, GIF, WebP, HEIC, HEIF or AVIF to PNG, JPEG, WebP, BMP or TIFF. Animated images are unsupported. **WebP (lossless)** requires Android 11 or later. Use PNG or lossless WebP for screenshots with small text. JPEG and BMP fill transparent areas with white. |
| Audio and video | FLAC, MP3, WAV or M4A. For example, select an MP4 and choose MP3 to save just its audio. Luna copies the encoded track when it fits the destination. Other combinations require conversion. |
| PCM audio | Convert between WAV, AIFF and AU for tools that expect a particular audio container. |
| Tables | Convert UTF-8 CSV, TSV or JSON rows. A JSON table must be an array of arrays of strings, such as `[["name","iso"],["Aurora","1600"]]`. The [JSON editor](documents.md#json-editor) can inspect other structures. |
| Subtitles | Convert between SRT and WebVTT. Formatting, positioning, styles or regions that the destination cannot represent can prevent conversion. |

**Convert file** chooses an audio track automatically, even when the video has several languages. Listen to the saved copy before discarding anything. For a video with AAC audio, choose M4A to keep the encoded audio. Encoding new MP3 or AAC audio can lose detail. Converting an existing MP3 to FLAC cannot recover missing audio detail.

The input limits are 4 GiB for audio conversion or soundtrack extraction, 256 MiB for tables and 16 MiB for subtitle conversion. Memory or vault constraints can reduce those limits.

JPEG and lossy WebP can lose detail. When converting images, review any warnings about color precision, HDR, extra images or embedded metadata. Keep the original if those details matter.

### Reduce image size

Select the picture and choose **More → Reduce file size**. Decide whether the limit is on file size, dimensions or both.

1. To keep the pixel dimensions, leave **Resize image** off. Choose a format and adjust **Quality** for JPEG or lossy WebP. For a PNG, try PNG output with **Resize image** and **Reduce colors** off first. Luna attempts lossless compression. Enable **Reduce colors** to use the quality slider. Lower values discard color precision, which can show up as bands in a gradient.
2. To shrink the dimensions, enable **Resize image**. With **Lock aspect ratio** on, type either width or height. A 4,000 × 3,000 image becomes 1,600 × 1,200 when you enter a width of 1,600. Unlock the ratio only if you want independent dimensions. You can combine resizing with compression.
3. Tap **Preview**. Compare the actual encoded size with the original. A different format can make the file larger. Tap the preview image to zoom in and check details such as edges and lettering. Return, adjust the settings and preview again.
4. Choose **Save a copy** when the result fits. Use [Go to same folder](operations.md#save-beside-an-original) where offered to choose a nearby destination. **Overwrite original** is a separate option where supported.

## Audio and video

Choose **Player**. Tap the picture to show the controls. Use the timeline to seek, the curved arrows to skip ten seconds, **Repeat** to loop the file and **Playback speed** to choose a rate from 0.25× to 3×. Use **Audio track** for an audio file or **Audio and subtitles** for a video to select a language or commentary track. Select **Off** under **Audio** for silent playback.

Playback depends on the codecs available on your Android device. Two MP4 files can use different codecs. If a track is marked unsupported, check for another track in the same file. To keep only the soundtrack, see [File conversion](#file-conversion).

### Video gestures and rotation

| Gesture | Action |
| --- | --- |
| Double-tap on the left or right | Skip back or forward ten seconds. Keep tapping to skip farther. |
| Double-tap in the middle | Pause or resume. |
| Swipe horizontally | Seek through the video. Check the time shown before lifting your finger. |
| Swipe vertically on the left | Adjust brightness for playback. |
| Swipe vertically on the right | Adjust the device’s media volume. |

Use **⋮ → Gestures** or **Settings → Video player → Gestures** to turn **Double tap controls**, **Swipe to seek**, **Volume gesture** or **Brightness gesture** off individually. If playback jumps while you adjust the volume, start the swipe on the right and move straight up or down.

**Lock the picture** prevents accidental input. Touch the locked picture to bring up the unlock control. **Turn the picture** switches between portrait and landscape. **Keep this way up** holds the current orientation. Tap **Let it turn again** to release it.

### Background play and picture in picture

Use Home or switch apps to continue playback outside Luna. Back or **Close** exits the player and stops playback.

- For audio, **Background play** starts enabled. Change it in the player or **Settings → Audio player**.
- For video, **Settings → Video player → Default exit behavior** offers **Picture in picture** (the default), **Background play** for just the sound or **Off**. The player also has separate picture-in-picture and headphone buttons for the current session.
- On Android 17 and later, enabling background playback can show the playback notification while the viewer is still open.
- Under **Settings → Advanced → Playback**, you can allow background playback and picture in picture independently while [app lock](settings.md#app-lock) is active. Both start enabled. Picture in picture also requires Android support and permission. It is unavailable for videos in vaults. Locking a vault stops its playback.

### Subtitles

Open **Audio and subtitles** in the video player.

1. Choose an embedded subtitle track, select a file under **Subtitle files in this folder** or use **Choose subtitle file**. Luna supports SRT, WebVTT, TTML and ASS/SSA. For a vault video, the nearby files must be in the same vault and the external picker is unavailable.
2. Watch a line of dialogue. If the words appear late, tap **−0.25 s** to bring them forward. If they appear early, tap **+0.25 s** to delay them. **Reset timing** returns to the original timing.
3. For a readable embedded track, tap **View text** to open the dialogue. Switch on **Metadata** for information about the track. **Save as…** exports the displayed view as a text file. To convert a separate SRT or WebVTT file with its timings, use [Convert file](#file-conversion).

<p align="center">
  <a href="../.github/images/subtitle-text.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/subtitle-text.png">
    <img src="../.github/images/subtitle-text.png" width="42%" alt="Embedded English subtitles with timestamps, a Metadata switch and Save as action"></picture></a>
  <a href="../.github/images/subtitle-timing.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/subtitle-timing.png">
    <img src="../.github/images/subtitle-timing.png" width="42%" alt="Metadata view showing the subtitle track, language, duration and individual timed samples"></picture></a>
</p>

### Subtitle appearance

Open **Appearance** in the track picker or **Settings → Video player → Subtitle appearance**. Changes apply immediately and carry over to other videos. Turn off **Custom appearance** to return to the file’s styling and the device’s caption defaults.

<p align="center">
  <a href="../.github/images/subtitle-style.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/subtitle-style.png">
    <img src="../.github/images/subtitle-style.png" width="39%" alt="Subtitle appearance preview with bold yellow text at 120 percent and a custom color field"></picture></a>
</p>

- For better contrast over bright scenes, turn on **Custom appearance**. Choose a font, **Bold text**, **Text size** from 50% to 200% and a light **Text color**. Try a dark **Text edge → Outline** and adjust **Outline thickness**. You can also choose a shadow or use **Background color** with **Background opacity**.
- If different speakers are color-coded, enable **Keep text colors**. Turn it off for a uniform color. **Keep emphasis** and **Keep relative text sizes** preserve other styling independently.
- To keep captions above text at the bottom of a video, choose **Position → Top**. With **Top** or **Bottom**, **Vertical margin** moves text away from that edge. **From file** honors positions in the subtitle track and applies the margin to lines without a position.

Ordinary dialogue uses the caption settings. Picture subtitles keep their own appearance. Luna uses libass for authored ASS and SSA effects, including animations, drawings and fonts attached to Matroska files.

### Cut a video

Cutting requires a video outside a vault. If **Cut video** is disabled, let playback start and check that the timeline shows the duration and lets you seek.

1. Choose the audio track you want to keep, or **Off** for a silent clip. If you plan to include subtitles, select the track and check its timing and appearance first. Choose **⋮ → Cut video** on a seekable video.
2. In **Cut**, play or scrub to the first scene and tap **Set start**. Repeat with **Set end**. Use the range slider, type precise times or step backward and forward by a frame. Stepping uses frame presentation times. The first step may need to scan the file.
3. Use **Go to start** and **Go to end** to check the boundaries. Tap **Play clip** to preview the range. In landscape the playback and marking controls stay beside the tabs.
4. In **Export**, enter the name and choose how to handle subtitles. Select **Verify (SHA-256)** if you want Luna to check the written file. Tap **Save clip** and choose where to save the MP4.

<p align="center">
  <a href="../.github/images/video-cut.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/video-cut.png">
    <img src="../.github/images/video-cut.png" width="42%" alt="Cut video with the range set from 8.250 to 31.400 seconds and Play clip available"></picture></a>
  <a href="../.github/images/video-export.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="../.github/images/dark/video-export.png">
    <img src="../.github/images/video-export.png" width="42%" alt="Export tab with the MP4 filename, Burn in subtitles selected and Verify enabled"></picture></a>
</p>

**No subtitles** copies the compressed video and selected audio without re-encoding them. The end falls on an encoded frame boundary. To start between keyframes, the MP4 can include earlier frames and instructions for a player to skip them. **Those earlier frames remain in the file.** Players that ignore the instructions may show them. Avoid this method if the earlier footage must be removed for privacy. If the codecs cannot be copied into MP4, Luna reports the problem.

**Burn in subtitles** draws the selected embedded or external subtitles onto the picture permanently. This re-encodes the video and can reduce quality. The selected audio stays unchanged. Some codecs or subtitle layouts may be unsupported.

Keep the clip screen open while Luna prepares the subtitles and renders the video. Closing it or having Android recreate the screen interrupts rendering. **Cancel** returns to the editor with your cut settings intact. Once the save is in **Operations**, you can leave the player.

### Video metadata and sharing clean copies

For one MP4, M4V or MOV video, choose **More → Clear metadata**. Pick a destination and save. Luna removes container tags and copies the encoded audio and video. Those streams can still contain embedded metadata.

To share cleaned copies directly, select the files and choose **More → Share without metadata**. For photos, choose at least one category to remove. For videos, check **Video container tags**. A mixed selection requires both choices before **Continue** becomes available. The originals keep their metadata. Check the visible content and filenames too. A street sign or a name printed in the image remains visible.

---

[← Documents, code and data](documents.md) · [Back to top](#photos-conversion-and-playback) · [User guide](../GUIDE.md) · Next → [Sharing and Android integration](android.md)
