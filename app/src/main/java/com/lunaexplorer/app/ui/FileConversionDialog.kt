package com.lunaexplorer.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.lunaexplorer.app.storage.EncodedAudioFormat
import com.lunaexplorer.app.storage.encodedAudioChoices
import com.lunaexplorer.core.AudioConversionFormat
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.SubtitleConversionFormat
import com.lunaexplorer.core.TableConversionFormat

private sealed interface ConversionInput {
    data object Image : ConversionInput
    class Table(val format: TableConversionFormat) : ConversionInput
    class Subtitle(val format: SubtitleConversionFormat) : ConversionInput
    class Audio(val pcm: AudioConversionFormat?, val encoded: List<EncodedAudioFormat>) : ConversionInput
}

/** The action and the dialog must agree about which converter can read a file. */
private fun conversionInput(entry: Entry): ConversionInput? {
    if (canConvertImage(entry)) return ConversionInput.Image
    TableConversionFormat.forEntry(entry)?.let { return ConversionInput.Table(it) }
    val pcm = AudioConversionFormat.forEntry(entry)
    if (pcm == null) {
        SubtitleConversionFormat.forEntry(entry)?.let { return ConversionInput.Subtitle(it) }
    }
    val encoded = encodedAudioChoices(entry).filterNot { pcm != null && it == EncodedAudioFormat.WAV }
    return if (pcm != null || encoded.isNotEmpty()) ConversionInput.Audio(pcm, encoded) else null
}

internal fun canConvertFile(entry: Entry): Boolean = conversionInput(entry) != null

@Composable
internal fun FileConversionDialog(entry: Entry, reduce: Boolean, viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    val input = remember(entry) { conversionInput(entry) } ?: return
    if (input == ConversionInput.Image) {
        ImageConversionDialog(entry, reduce, viewModel, onDismiss)
        return
    }
    if (reduce) return
    val options = remember(entry, input, viewModel) {
        when (input) {
            ConversionInput.Image -> emptyList()
            is ConversionInput.Table -> (TableConversionFormat.entries - input.format).map { output ->
                FileConversionChoice(output.label, output.extension) { folder, name, confirmed ->
                    viewModel.files.saveTableConversion(entry, input.format, output, folder, name, confirmed)
                }
            }
            is ConversionInput.Subtitle -> (SubtitleConversionFormat.entries - input.format).map { output ->
                FileConversionChoice(output.label, output.extension) { folder, name, confirmed ->
                    viewModel.files.saveSubtitleConversion(entry, input.format, output, folder, name, confirmed)
                }
            }
            is ConversionInput.Audio -> buildList {
                input.pcm?.let { pcm ->
                    for (output in AudioConversionFormat.entries - pcm) {
                        add(FileConversionChoice(output.label, output.extension) { folder, name, confirmed ->
                            viewModel.files.saveAudioConversion(entry, pcm, output, folder, name, confirmed)
                        })
                    }
                }
                for (output in input.encoded) {
                    add(FileConversionChoice(output.label, output.extension) { folder, name, confirmed ->
                        viewModel.files.saveEncodedAudio(entry, output, folder, name, confirmed)
                    })
                }
            }
        }
    }
    val note = if (input is ConversionInput.Table && input.format == TableConversionFormat.JSON)
        "JSON must be an array of string arrays." else null
    FileConversionChoices(entry, options, note, viewModel, onDismiss)
}
