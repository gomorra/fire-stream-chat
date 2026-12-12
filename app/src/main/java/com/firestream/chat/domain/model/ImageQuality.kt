package com.firestream.chat.domain.model

enum class ImageQuality {
    STANDARD, // 1600 px long edge, JPEG q80 (~200–400 KB)
    HIGH,     // Up to 4096 px long edge, JPEG q90 (~1–2.5 MB)
    ORIGINAL, // Actual original file (lossless metadata strip unless includePhotoMetadata=true)
    ;

    val isHdBadge: Boolean
        get() = this != STANDARD
}
