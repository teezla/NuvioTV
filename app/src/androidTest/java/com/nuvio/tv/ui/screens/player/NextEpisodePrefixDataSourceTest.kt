package com.nuvio.tv.ui.screens.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class NextEpisodePrefixDataSourceTest {
    private val url = "https://example.test/episode.mkv"
    private val media = ByteArray(20) { it.toByte() }
    private class FakeUpstream(private val bytes: ByteArray) : DataSource {
        var opened: DataSpec? = null
        private var pos = 0
        private var end = 0
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long {
            opened = dataSpec
            pos = dataSpec.position.toInt()
            end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) bytes.size else minOf(bytes.size, pos + dataSpec.length.toInt())
            return (end - pos).toLong()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val n = minOf(end - pos, length)
            if (n <= 0) return C.RESULT_END_OF_INPUT
            bytes.copyInto(buffer, offset, pos, pos + n)
            pos += n
            return n
        }
        override fun getUri(): Uri? = opened?.uri
        override fun close() = Unit
    }
    private fun source(upstream: FakeUpstream): NextEpisodeVideoBuffer.PrefixDataSource =
        NextEpisodeVideoBuffer.PrefixDataSource(upstream, AtomicReference(
            NextEpisodeVideoBuffer.Prefix("next-video", url, emptyMap(), media.copyOf(8), media.size.toLong(), 0)
        ))
    private fun spec(position: Long = 0, length: Long = C.LENGTH_UNSET.toLong(), address: String = url): DataSpec =
        DataSpec.Builder().setUri(address).setPosition(position).setLength(length).build()

    @Test fun cachedBytesThenExactUpstreamContinuation() {
        val upstream = FakeUpstream(media)
        val ds = source(upstream)
        val buffer = ByteArray(20)
        assertEquals(20L, ds.open(spec()))
        assertEquals(8, ds.read(buffer, 0, 20))
        assertNull(upstream.opened)
        assertEquals(12, ds.read(buffer, 8, 12))
        assertEquals(8L, upstream.opened?.position)
        assertEquals(12L, upstream.opened?.length)
        assertArrayEquals(media, buffer)
        assertEquals(C.RESULT_END_OF_INPUT, ds.read(buffer, 0, 1))
        ds.close()
    }

    @Test fun finiteCachedRangeDoesNotOpenNetwork() {
        val upstream = FakeUpstream(media)
        val ds = source(upstream)
        val buffer = ByteArray(3)
        assertEquals(3L, ds.open(spec(2, 3)))
        assertEquals(3, ds.read(buffer, 0, 3))
        assertArrayEquals(byteArrayOf(2, 3, 4), buffer)
        assertEquals(C.RESULT_END_OF_INPUT, ds.read(buffer, 0, 1))
        assertNull(upstream.opened)
        ds.close()
    }

    @Test fun seekingOutsidePrefixFallsBack() {
        val upstream = FakeUpstream(media)
        val ds = source(upstream)
        assertEquals(10L, ds.open(spec(10)))
        assertEquals(10L, upstream.opened?.position)
        ds.close()
    }

    @Test fun differentUriNeverConsumesCachedBytes() {
        val upstream = FakeUpstream(media)
        val ds = source(upstream)
        ds.open(spec(address = "https://example.test/different.mkv"))
        assertNotNull(upstream.opened)
        ds.close()
    }
    @Test fun finiteRangeCrossesPrefixAtCorrectOffset() {
        val upstream = FakeUpstream(media)
        val ds = source(upstream)
        val buffer = ByteArray(6)
        assertEquals(6L, ds.open(spec(5, 6)))
        assertEquals(3, ds.read(buffer, 0, 6))
        assertEquals(3, ds.read(buffer, 3, 3))
        assertEquals(8L, upstream.opened?.position)
        assertEquals(3L, upstream.opened?.length)
        assertArrayEquals(byteArrayOf(5, 6, 7, 8, 9, 10), buffer)
        ds.close()
    }

    @Test fun repeatedOpenUsesUpstreamAfterFirstConsumer() {
        val upstream = FakeUpstream(media)
        val ds = source(upstream)
        ds.open(spec())
        ds.close()
        ds.open(spec())
        assertEquals(0L, upstream.opened?.position)
        ds.close()
    }
}
