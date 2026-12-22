package com.msandh.stickermaker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot
import kotlin.random.Random

class ChatFingerprintTest {

    /** A sticker-like picture: transparent background, a shape, and some text-like stripes. */
    private fun sticker(size: Int, cx: Double, cy: Double, color: Int, stripes: Int, seed: Int = 0): IntArray {
        val rnd = Random(seed)
        return IntArray(size * size) { i ->
            val x = (i % size).toDouble() / size
            val y = (i / size).toDouble() / size
            val inShape = hypot(x - cx, y - cy) < 0.32
            when {
                inShape && ((y * stripes).toInt() % 2 == 0) -> (0xFF shl 24) or color
                inShape -> (0xFF shl 24) or 0x202020
                y > 0.85 && x in 0.2..0.8 && rnd.nextInt(3) > 0 -> 0xFFFFFFFF.toInt()
                else -> 0 // transparent
            }
        }
    }

    private fun scaleNearest(src: IntArray, from: Int, to: Int) = IntArray(to * to) { i ->
        src[(i / to * from / to) * from + (i % to * from / to)]
    }

    private fun noisy(src: IntArray, amount: Int, seed: Int): IntArray {
        val rnd = Random(seed)
        return IntArray(src.size) { i ->
            val p = src[i]
            if ((p ushr 24) == 0) p else {
                fun ch(shift: Int) = (((p shr shift) and 0xFF) + rnd.nextInt(-amount, amount + 1)).coerceIn(0, 255)
                (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
            }
        }
    }

    @Test fun sameImageHasIdenticalLook() {
        val a = sticker(512, 0.5, 0.45, 0xE04040, 6)
        assertEquals(0, ChatFingerprint.distance(ChatFingerprint.look(a, 512, 512), ChatFingerprint.look(a.copyOf(), 512, 512)))
    }

    @Test fun reSavedOrResizedCopyLooksTheSame() {
        val a = sticker(512, 0.5, 0.45, 0xE04040, 6)
        val look = ChatFingerprint.look(a, 512, 512)
        val noisyLook = ChatFingerprint.look(noisy(a, 6, 1), 512, 512)
        val smallLook = ChatFingerprint.look(scaleNearest(a, 512, 256), 256, 256)
        assertTrue(ChatFingerprint.distance(look, noisyLook) <= ChatFingerprint.SAME_LOOK_BITS)
        assertTrue(ChatFingerprint.distance(look, smallLook) <= ChatFingerprint.SAME_LOOK_BITS)
    }

    @Test fun differentStickersLookDifferent() {
        val looks = listOf(
            sticker(512, 0.5, 0.45, 0xE04040, 6),
            sticker(512, 0.35, 0.5, 0xE04040, 6),
            sticker(512, 0.5, 0.45, 0x40A0E0, 3),
            sticker(512, 0.6, 0.6, 0x30C060, 9, seed = 5),
        ).map { ChatFingerprint.look(it, 512, 512) }
        for (i in looks.indices) for (j in i + 1 until looks.size) {
            val d = ChatFingerprint.distance(looks[i], looks[j])
            assertTrue("stickers $i and $j too similar ($d bits)", d > ChatFingerprint.SAME_LOOK_BITS * 2)
        }
    }

    @Test fun sameStickerRules() {
        val look = ChatFingerprint.look(sticker(512, 0.5, 0.45, 0xE04040, 6), 512, 512)
        val other = ChatFingerprint.look(sticker(512, 0.6, 0.6, 0x30C060, 9, seed = 5), 512, 512)
        val a = ChatFingerprint.Print("aa", look, animated = false)
        assertTrue(ChatFingerprint.sameSticker(a, ChatFingerprint.Print("bb", look.copyOf(), false)))
        assertFalse("still vs animated", ChatFingerprint.sameSticker(a, ChatFingerprint.Print("bb", look.copyOf(), true)))
        assertTrue("identical bytes", ChatFingerprint.sameSticker(a, ChatFingerprint.Print("aa", other, true)))
        assertFalse(ChatFingerprint.sameSticker(a, ChatFingerprint.Print("cc", other, false)))
    }

    @Test fun lookHexRoundTrip() {
        val look = ChatFingerprint.look(sticker(300, 0.4, 0.5, 0x123456, 5), 300, 300)
        val hex = ChatFingerprint.lookToHex(look)
        assertEquals(64, hex.length)
        assertTrue(look.contentEquals(ChatFingerprint.lookFromHex(hex)))
        assertNull(ChatFingerprint.lookFromHex("abc"))
    }

    private fun webpHeader(chunk: String, extra: ByteArray): ByteArray {
        val b = ByteArray(40)
        "RIFF".toByteArray().copyInto(b, 0)
        "WEBP".toByteArray().copyInto(b, 8)
        chunk.toByteArray().copyInto(b, 12)
        extra.copyInto(b, 20)
        return b
    }

    @Test fun readsAnimatedWebpHeader() {
        // VP8X: flags (animation bit 0x02), 3 reserved bytes, width-1 and height-1 as 24-bit.
        val info = ChatFingerprint.webpInfo(webpHeader("VP8X", byteArrayOf(0x12, 0, 0, 0, 0xFF.toByte(), 1, 0, 0xFF.toByte(), 1, 0)))
        assertEquals(ChatFingerprint.WebpInfo(animated = true, width = 512, height = 512), info)
        val still = ChatFingerprint.webpInfo(webpHeader("VP8X", byteArrayOf(0x10, 0, 0, 0, 0xFF.toByte(), 1, 0, 0xFF.toByte(), 1, 0)))
        assertEquals(false, still?.animated)
        assertNull(ChatFingerprint.webpInfo("GIF89a not a webp at all, just text here".toByteArray()))
    }

    @Test fun readsEmbeddedEmojis() {
        val json = """{"sticker-pack-id":"com.x.pack","sticker-pack-name":"Cats","emojis":["😂","🔥","😂"]}"""
        val bytes = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0) + json.toByteArray() + byteArrayOf(0, 1, 2, 3)
        assertEquals(listOf("😂", "🔥"), ChatFingerprint.embeddedEmojis(bytes))
        val escaped = """{"emojis":["\ud83d\ude02"]}""".toByteArray()
        assertEquals(listOf("😂"), ChatFingerprint.embeddedEmojis(escaped))
        assertEquals(emptyList<String>(), ChatFingerprint.embeddedEmojis("no tags".toByteArray()))
    }
}
