package com.msandh.stickermaker

import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min

/**
 * Pure logic (no Android APIs, so it's unit-tested on the JVM) for recognising stickers
 * received in WhatsApp: file facts, embedded emoji tags, and fingerprints for spotting the
 * same sticker even if WhatsApp saved it slightly differently.
 */
object ChatFingerprint {
    data class WebpInfo(val animated: Boolean, val width: Int, val height: Int)

    /** A sticker's identity: exact bytes ([sha]) and what it looks like ([look], 256 bits). */
    data class Print(val sha: String, val look: LongArray, val animated: Boolean) {
        override fun equals(other: Any?) = other is Print && sha == other.sha
        override fun hashCode() = sha.hashCode()
    }

    /** Max differing bits (of 256) for two looks to count as the same sticker. */
    const val SAME_LOOK_BITS = 10
    private const val HASH_W = 17
    private const val HASH_H = 16

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Reads size and the animation flag from a WebP header; null if it isn't a WebP. */
    fun webpInfo(b: ByteArray): WebpInfo? {
        fun fourcc(at: Int) = if (b.size >= at + 4) String(b, at, 4, Charsets.ISO_8859_1) else ""
        fun u8(at: Int) = b[at].toInt() and 0xFF
        fun u16(at: Int) = u8(at) or (u8(at + 1) shl 8)
        fun u24(at: Int) = u16(at) or (u8(at + 2) shl 16)
        if (b.size < 30 || fourcc(0) != "RIFF" || fourcc(8) != "WEBP") return null
        return when (fourcc(12)) {
            "VP8X" -> WebpInfo(animated = u8(20) and 0x02 != 0, width = u24(24) + 1, height = u24(27) + 1)
            "VP8L" -> {
                val bits = u8(21) or (u8(22) shl 8) or (u8(23) shl 16) or (u8(24) shl 24)
                WebpInfo(false, (bits and 0x3FFF) + 1, ((bits shr 14) and 0x3FFF) + 1)
            }
            "VP8 " -> WebpInfo(false, u16(26) and 0x3FFF, u16(28) and 0x3FFF)
            else -> null
        }
    }

    /**
     * Emoji tags WhatsApp stores inside received stickers (an EXIF JSON like
     * {"sticker-pack-id":…,"emojis":["😂"]}). Empty if there are none.
     */
    fun embeddedEmojis(bytes: ByteArray): List<String> {
        val text = String(bytes, Charsets.UTF_8)
        val array = Regex("\"emojis\"\\s*:\\s*\\[([^\\]]{0,200})\\]").find(text)?.groupValues?.get(1) ?: return emptyList()
        return Regex("\"((?:[^\"\\\\]|\\\\.){1,32})\"").findAll(array)
            .map { unescape(it.groupValues[1]).trim() }
            .filter { it.isNotEmpty() && it.none { c -> c == '\uFFFD' } }
            .distinct()
            .take(3)
            .toList()
    }

    private fun unescape(s: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                val n = s[i + 1]
                if (n == 'u' && i + 5 < s.length) {
                    s.substring(i + 2, i + 6).toIntOrNull(16)?.let { out.append(it.toChar()) }
                    i += 6
                    continue
                }
                out.append(n)
                i += 2
                continue
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    /**
     * 256-bit difference hash of an image given as ARGB pixels. Transparent areas count as
     * mid-grey, so a cut-out and the same cut-out re-saved give the same look.
     */
    fun look(argb: IntArray, width: Int, height: Int): LongArray {
        require(width > 0 && height > 0 && argb.size >= width * height) { "bad image" }
        val grey = DoubleArray(HASH_W * HASH_H)
        for (gy in 0 until HASH_H) {
            val y0 = gy * height / HASH_H
            val y1 = max(y0 + 1, (gy + 1) * height / HASH_H)
            for (gx in 0 until HASH_W) {
                val x0 = gx * width / HASH_W
                val x1 = max(x0 + 1, (gx + 1) * width / HASH_W)
                var sum = 0.0
                var n = 0
                for (y in y0 until min(y1, height)) {
                    for (x in x0 until min(x1, width)) {
                        val p = argb[y * width + x]
                        val a = ((p ushr 24) and 0xFF) / 255.0
                        val lum = 0.299 * ((p shr 16) and 0xFF) + 0.587 * ((p shr 8) and 0xFF) + 0.114 * (p and 0xFF)
                        sum += lum * a + 128.0 * (1 - a)
                        n++
                    }
                }
                grey[gy * HASH_W + gx] = if (n > 0) sum / n else 128.0
            }
        }
        val bits = LongArray(4)
        var bit = 0
        for (gy in 0 until HASH_H) {
            for (gx in 0 until HASH_W - 1) {
                if (grey[gy * HASH_W + gx] > grey[gy * HASH_W + gx + 1] + 1.0) {
                    bits[bit / 64] = bits[bit / 64] or (1L shl (bit % 64))
                }
                bit++
            }
        }
        return bits
    }

    fun distance(a: LongArray, b: LongArray): Int = a.indices.sumOf { java.lang.Long.bitCount(a[it] xor b[it]) }

    fun sameSticker(a: Print, b: Print): Boolean =
        a.sha == b.sha || (a.animated == b.animated && distance(a.look, b.look) <= SAME_LOOK_BITS)

    fun lookToHex(look: LongArray): String = look.joinToString("") { "%016x".format(it) }

    fun lookFromHex(hex: String): LongArray? {
        if (hex.length != 64) return null
        return LongArray(4) { i -> java.lang.Long.parseUnsignedLong(hex.substring(i * 16, i * 16 + 16), 16) }
    }
}
