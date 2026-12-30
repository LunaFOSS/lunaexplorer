package com.lunaexplorer.app.ui

internal enum class SaveStatus(val title: String, val clipTitle: String = title) {
    QUEUED("Save queued", "Clip queued"),
    RUNNING("Saving…", "Saving clip…"),
    SUCCEEDED("Saved", "Clip saved"),
    CONFLICT("Name conflict"),
    PARTIAL("Partially saved", "Clip needs attention"),
    CANCELLED("Save cancelled", "Clip cancelled"),
    INTERRUPTED("Save interrupted", "Saving interrupted"),
    RESOLVED("Continue in Operations"),
    FAILED("Could not save", "Could not save clip"),
    UNKNOWN("Save status unavailable", "Clip status unavailable");

    val waiting get() = this == QUEUED || this == RUNNING
    val saved get() = this == SUCCEEDED
    val failed get() = this == FAILED || this == PARTIAL || this == INTERRUPTED

    fun pdfMessage(searchable: Boolean = false): String = when {
        this == CONFLICT -> "PDF save conflict"
        saved && searchable -> "Searchable PDF saved"
        this == FAILED -> if (searchable) "Could not save the searchable PDF" else "Could not save the PDF"
        else -> title
    }
}

// A newly queued operation can precede its first published row.
internal fun saveStatus(status: String?): SaveStatus = if (status == null) SaveStatus.QUEUED
    else SaveStatus.entries.firstOrNull { it.name.equals(status, ignoreCase = true) } ?: SaveStatus.UNKNOWN
