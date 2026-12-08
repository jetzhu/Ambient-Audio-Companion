package com.jetzhu.aac.link

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 电脑画的二维码,手机认不认得出来。
 *
 * [ROWS] 是**电脑端(Python,`link/qr.py`)画出来的点阵**,和 `companion/tests/link_test.py` 里的 `QR_ROWS` 是同一份:
 * 那边的测试保证"电脑现在画出来的就是这份",这边用 App 里的扫码库(ZXing)把它解回文字,再认成直连码。
 * 相机取景那一段(对焦、光线、屏幕反光)这里测不到,要拿真手机对着屏幕扫。
 */
class LinkCodeQrTest {

    /** 把点阵画成一张图(每格 [scale] 个像素,四周留白 4 格),交给 ZXing 解 */
    private fun decode(rows: List<String> = ROWS, scale: Int = 4, inverted: Boolean = false): String {
        val n = rows.size
        val size = (n + 8) * scale
        val dark = if (inverted) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        val light = if (inverted) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        val pixels = IntArray(size * size) { light }
        for (r in 0 until n) {
            val bits = rows[r].toLong(16)
            for (c in 0 until n) {
                if ((bits shr (n - 1 - c)) and 1L == 0L) continue
                for (y in 0 until scale) for (x in 0 until scale) {
                    pixels[((r + 4) * scale + y) * size + (c + 4) * scale + x] = dark
                }
            }
        }
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(size, size, pixels)))
        return QRCodeReader().decode(bitmap, mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))).text
    }

    @Test
    fun the_code_drawn_by_the_computer_is_read_back_as_the_same_link_code() {
        val text = decode()
        val code = LinkCode.parse(text)
        assertNotNull("解出来的是直连码", code)
        assertEquals("https://example.org/aac-mailbox", code!!.mailbox)
        assertEquals(RelayCipherTest.SECRET, code.secret)
        assertEquals(listOf("stun:example.org:3478"), code.stun)
        assertEquals(INVITE, code.invite)
        // 两边生成的直连码是同一串字(电脑端 linkcode.make,手机端 LinkCode.encode)
        assertEquals(LinkCode("https://example.org/aac-mailbox", RelayCipherTest.SECRET, listOf("stun:example.org:3478"), INVITE).encode(), text)
    }

    @Test
    fun small_and_large_renderings_both_decode() {
        val expected = decode()
        for (scale in listOf(2, 3, 8)) assertEquals("每格 $scale 像素", expected, decode(scale = scale))
    }

    @Test
    fun what_was_scanned_is_accepted_only_if_it_is_a_link_code() {
        val text = decode()
        assertEquals(text, LinkCodeScan.accept(text))
        assertEquals("首尾的空白和换行去掉", text, LinkCodeScan.accept("  $text\n"))
        assertNull("别的二维码(网址)", LinkCodeScan.accept("https://example.org/"))
        assertNull("只有邀请码", LinkCodeScan.accept(INVITE))
        assertNull("截掉一段的直连码", LinkCodeScan.accept(text.dropLast(40)))
        assertNull(LinkCodeScan.accept(""))
        assertNull("没扫就退出来", LinkCodeScan.accept(null))
    }

    @Test
    fun the_scanner_is_asked_for_qr_codes_only_and_keeps_no_image() {
        val extras = LinkCodeScan.options("对准二维码").moreExtras
        assertEquals(false, extras["BEEP_ENABLED"])
        assertEquals(false, extras["BARCODE_IMAGE_ENABLED"])
        assertEquals("对准二维码", extras["PROMPT_MESSAGE"])
    }

    companion object {
        const val INVITE = "aacinv1.TTTTTTTTTTTTTTTTTTTTTTTT"

        /** 53 × 53 格,一行一个十六进制数(最高位是最左边一格,1 = 黑)。和 companion/tests/link_test.py 的 QR_ROWS 同一份 */
        val ROWS: List<String> = """
        1fdf7555577c7f 1053a9da565641 174f3fd79a5a5d 174eab9aaaad5d 1750d7dff44c5d 105fd911daec41
        1fd5555555557f 00155851c3fd00 1cdd357f99d7f3 1cb13a82bab2a9 0f556e75f4d3ad 0f36ba29158998
        1bde55679d5bd8 1b206aa8999aa5 0adae74996b3e5 030c9489f8ca48 004ad75d51db9a 1c228296abba85
        01dc565dadbc91 0aaf06a9c3181b 0ac37459d19617 05a320aaa93abc 15db3759001ed9 00a3766a4addfa
        05fa357f595ff9 0f113a31ba0b11 0b5fe955f21151 1710f6f1983d1a 1bff65df5113ff 010f62daa8a8e5
        0a74ec77abfa61 0c978662c27750 167cf5761d5782 1ca98abaa892a9 196bf6bd9a10d1 1a8584a6877eda
        166cd445d7b7bb 10b4e6189abaa0 094b25fd989755 01176a76514551 1b673575595669 0c20029a9ab869
        1bfa7e25de5851 0c1ecaaa70e990 0277d75fb59bf0 001b6291a9a11c 1fcd1975e6e359 10524ab17b4d19
        174f877f939dfb 174486999aab3a 175566d7ee195c 1056ba5381eba8 1fd90f59511ddd
        """.trim().split(Regex("\\s+"))
    }
}
