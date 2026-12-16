package com.nuvio.tv.ui.screens.player

/** Strict 206 range validation; reject ignored, shifted, oversized or unknown-length responses. */
internal data class NextEpisodePrefixRange(val length: Int, val total: Long) {
    companion object {
        private val pattern = Regex("bytes 0-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)
        fun parse(header: String?, cap: Int): NextEpisodePrefixRange? {
            if (cap <= 0) return null
            val result = pattern.matchEntire(header?.trim().orEmpty()) ?: return null
            val end = result.groupValues[1].toLongOrNull() ?: return null
            val total = result.groupValues[2].toLongOrNull() ?: return null
            if (end < 0 || end >= cap || total <= end) return null
            // Short responses are only valid when the entire file is shorter than the cap.
            if (end + 1 != minOf(cap.toLong(), total)) return null
            return NextEpisodePrefixRange((end + 1).toInt(), total)
        }
    }
}
