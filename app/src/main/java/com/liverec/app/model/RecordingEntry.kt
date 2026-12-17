package com.liverec.app.model

import android.net.Uri

data class RecordingEntry(
    val id: String,
    val fileName: String,
    val durationText: String,
    val sizeBytes: Long,
    val destinationLabel: String,
    val contentUri: Uri
) {
    fun formattedDetails(): String {
        val mb = sizeBytes / (1024.0 * 1024.0)
        return String.format("%s • %.1f Mo • %s", durationText, mb, destinationLabel)
    }
}
