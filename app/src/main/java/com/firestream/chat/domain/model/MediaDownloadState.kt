package com.firestream.chat.domain.model

/**
 * Live state of a media file download, keyed by `messageId`.
 *
 * `null` in the repository's `downloadStates` map means idle (either already
 * downloaded locally, not started yet, or waiting for auto-download conditions).
 */
sealed interface MediaDownloadState {
    /** Active transfer; [progress] is `0f..1f` once byte length is known, `null` while connecting or unknown size. */
    data class Downloading(val progress: Float?) : MediaDownloadState

    /** Non-cancellation failure of the last download attempt; cleared on retry or completion. */
    data class Failed(val message: String?) : MediaDownloadState
}
