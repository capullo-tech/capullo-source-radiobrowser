package tech.capullo.source.radiobrowser.shazam

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The first segment of an HLS stream is cut at its first audio frame before the platform reads
 * it. A transport stream must not be cut: the platform then refuses the file.
 */
class FrameStartTest {

    /**
     * The first packet of a segment of Radio Italia SMI (2026-12-01): 21 bytes of a program
     * association table, then stuffing to the packet's end.
     */
    private val tablePacket = ByteArray(188) { i ->
        val table = intArrayOf(
            0x47, 0x40, 0x00, 0x19, 0x00, 0x00, 0xB0, 0x0D, 0x11, 0x11, 0xC1, 0x00, 0x00, 0x00,
            0x01, 0xE1, 0xE0, 0x6A, 0xCD, 0x6E, 0x74,
        )
        (if (i < table.size) table[i] else 0xFF).toByte()
    }

    @Test
    fun `a transport stream is kept whole`() {
        val segment = tablePacket + ByteArray(7 * 188) { i -> if (i % 188 == 0) 0x47 else 0 }

        // What made the defect: the table's stuffing reads as a frame start.
        assertEquals(21, findFrameStart(segment, segment.size))
        assertEquals(0, segmentStart(segment))
    }

    @Test
    fun `packed audio starts at its first frame, behind the ID3 tag`() {
        // An ID3v2.4 tag with 63 bytes of content, then ADTS frames (0xFFF1).
        val tag = "ID3".toByteArray() + byteArrayOf(4, 0, 0, 0, 0, 0, 63) + ByteArray(63)
        val frames = ByteArray(2048) { i ->
            when (i % 512) {
                0 -> 0xFF.toByte()
                1 -> 0xF1.toByte()
                else -> 0
            }
        }

        assertEquals(tag.size, segmentStart(tag + frames))
    }
}
