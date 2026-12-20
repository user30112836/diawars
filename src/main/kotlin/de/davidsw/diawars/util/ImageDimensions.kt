package de.davidsw.diawars.util

/**
 * Reads an image's pixel dimensions from its header without decoding it.
 *
 * Upload finishers must call this before `ImageIO.read`: a tiny compressed
 * file can claim enormous dimensions (decompression bomb) and decoding it
 * would allocate gigabytes before any post-decode size check could run.
 */
object ImageDimensions {

    /** Width/height from a PNG IHDR or JPEG SOF segment, or null for other data. */
    fun read(bytes: ByteArray): Pair<Int, Int>? = pngDimensions(bytes) ?: jpegDimensions(bytes)

    /** PNG width/height sit at fixed offsets in the IHDR chunk. */
    private fun pngDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 24) return null
        val magic = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        if (!bytes.copyOfRange(0, 8).contentEquals(magic)) return null
        fun u32(off: Int): Int = ((bytes[off].toInt() and 0xFF) shl 24) or
            ((bytes[off + 1].toInt() and 0xFF) shl 16) or
            ((bytes[off + 2].toInt() and 0xFF) shl 8) or
            (bytes[off + 3].toInt() and 0xFF)
        return u32(16) to u32(20)
    }

    /** Walks JPEG segments to the first start-of-frame, which carries the dimensions. */
    private fun jpegDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 4) return null
        if (bytes[0].toInt() and 0xFF != 0xFF || bytes[1].toInt() and 0xFF != 0xD8) return null
        fun u16(off: Int): Int = ((bytes[off].toInt() and 0xFF) shl 8) or (bytes[off + 1].toInt() and 0xFF)
        var i = 2
        while (i < bytes.size) {
            if (bytes[i].toInt() and 0xFF != 0xFF) return null
            while (i < bytes.size && bytes[i].toInt() and 0xFF == 0xFF) i++
            if (i >= bytes.size) return null
            val marker = bytes[i].toInt() and 0xFF
            i++
            // Standalone markers carry no length field.
            if (marker == 0x01 || marker in 0xD0..0xD9) continue
            if (i + 1 >= bytes.size) return null
            val length = u16(i)
            if (length < 2) return null
            // Start-of-frame markers (baseline/extended/progressive/lossless/...);
            // C4 = DHT, C8 = JPG, CC = DAC are not frames.
            if (marker in SOF_MARKERS) {
                if (i + 6 >= bytes.size) return null
                // Segment data: precision (1 byte), height (2), width (2).
                return u16(i + 5) to u16(i + 3)
            }
            if (marker == 0xDA) return null // start of scan before any frame
            i += length
        }
        return null
    }

    private val SOF_MARKERS = setOf(
        0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7,
        0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF,
    )
}
