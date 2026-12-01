package tech.capullo.source.radiobrowser.shazam

/** The length of a transport stream packet (ISO/IEC 13818-1, 2.4.3.2). */
private const val TS_PACKET_BYTES = 188

/** The byte every transport stream packet starts with (ISO/IEC 13818-1, 2.4.3.2). */
private const val TS_SYNC_BYTE = 0x47.toByte()

/**
 * How many packets in a row must start with [TS_SYNC_BYTE] before data counts as a transport
 * stream. It is the number the platform asks for before `MediaExtractor` reads a file as one
 * (frameworks/av `MPEG2TSExtractor.cpp`, `SniffMPEG2TS`, android11-release, read 2026-12-01).
 * Fewer here would keep data whole that the platform does not take for a transport stream; more
 * would cut a stream that it does take.
 */
private const val TS_SNIFF_PACKETS = 5

private fun isTransportStream(data: ByteArray): Boolean {
    if (data.size <= (TS_SNIFF_PACKETS - 1) * TS_PACKET_BYTES) return false
    return (0 until TS_SNIFF_PACKETS).all { data[it * TS_PACKET_BYTES] == TS_SYNC_BYTE }
}

/**
 * Where the first segment of an HLS stream starts for the platform's extractor.
 *
 * A transport stream is kept whole: the extractor knows it by the sync byte at every 188th byte
 * from byte 0, and the stuffing of its first table (`FF FF`) reads as a frame start to
 * [findFrameStart]. Cut there, at byte 45, 21 and 12 of three stations' segments, the file was
 * refused with "Failed to instantiate extractor" on Android 11 and 15, and the same bytes uncut
 * gave an AAC track (2026-12-01). Packed audio (RFC 8216, 3.4: ADTS or MP3 behind an ID3 tag)
 * starts at its first frame, as before.
 */
internal fun segmentStart(segment: ByteArray): Int {
    if (isTransportStream(segment)) return 0
    return findFrameStart(segment, segment.size)
}

// Scan for first recognizable audio frame sync to discard Icecast/stream preamble bytes.
// ADTS AAC: 0xFF followed by 0xF0-0xFF (12-bit sync = 0xFFF).
// MP3:      0xFF followed by 0xE0-0xFF (11-bit sync = 0xFFE), but check layer bits too.
internal fun findFrameStart(buf: ByteArray, size: Int): Int {
    for (i in 0 until size - 3) {
        if (buf[i] != 0xFF.toByte()) continue
        val b1 = buf[i + 1].toInt() and 0xFF
        if (b1 and 0xF0 == 0xF0) return i // ADTS AAC (0xFFF sync)
        if (b1 and 0xE0 == 0xE0 && b1 and 0x06 != 0x00) return i // MP3 (0xFFE + non-free layer)
    }
    return 0
}
