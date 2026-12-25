package com.lunaexplorer.app.ui

import com.lunaexplorer.core.PsdDocument
import com.lunaexplorer.core.PsdLayer
import java.io.OutputStream

internal fun writePsdPng(document: PsdDocument, layers: List<PsdLayer>, approximate: Boolean,
    output: OutputStream, checkCancelled: () -> Unit, onProgress: (Int) -> Unit) {
    val budget = if (approximate || layers != document.layers) 384 * 1024 else 512 * 1024
    document.withRenderedRows(layers, checkCancelled) { readRows ->
        var reported = -1
        writePhotoPng(document.width, document.height, output, { first, count ->
            val progress = first * 100 / document.height
            if (progress > reported) {
                onProgress(progress)
                reported = progress
            }
            readRows(first, count)
        }, checkCancelled, stripPixelBudget = budget)
        onProgress(100)
    }
}
