package com.nuvio.tv.ui.screens.player

import org.junit.Assert.*
import org.junit.Test

class NextEpisodePrefixRangeTest {
    @Test fun acceptsExactCap() {
        assertEquals(NextEpisodePrefixRange(32 * 1024 * 1024, 200_000_000),
            NextEpisodePrefixRange.parse("bytes 0-33554431/200000000", 32 * 1024 * 1024))
    }
    @Test fun acceptsCompleteShortFile() {
        assertEquals(NextEpisodePrefixRange(100, 100), NextEpisodePrefixRange.parse("bytes 0-99/100", 128))
    }
    @Test fun rejectsMissingShiftedOversizedShortAndUnknownRanges() {
        listOf(null, "bytes 1-127/1000", "bytes 0-128/1000", "bytes 0-63/1000",
            "bytes 0-127/*", "bytes 0-127/127", "bytes 0-9223372036854775808/999").forEach {
            assertNull(it, NextEpisodePrefixRange.parse(it, 128))
        }
        assertNull(NextEpisodePrefixRange.parse("bytes 0-0/1", 0))
    }
}
