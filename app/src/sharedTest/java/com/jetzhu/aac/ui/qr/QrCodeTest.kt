package com.jetzhu.aac.ui.qr

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Test

/** 画出来的码要能读回同一个链接(验证器 App 扫的就是它) */
class QrCodeTest {
    private fun roundTrip(text: String): String {
        val m = QrCode.matrix(text)
        val scale = 4                                  // 放大几倍再读,像真的屏幕
        val w = m.width * scale
        val big = IntArray(w * w) { i -> QrCode.pixels(m)[(i / w / scale) * m.width + (i % w) / scale] }
        val bmp = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w, w, big)))
        return QRCodeReader().decode(bmp).text
    }

    @Test fun otpauthLink_readsBackExactly() {
        val uri = "otpauth://totp/AAC:eavision?secret=JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP&issuer=AAC&algorithm=SHA1&digits=6&period=30"
        assertEquals(uri, roundTrip(uri))
    }

    @Test fun chineseNames_readBackExactly() {
        val uri = "otpauth://totp/AAC:%E6%B5%8B%E8%AF%95%E7%94%B2?secret=JBSWY3DPEHPK3PXP&issuer=AAC"
        assertEquals(uri, roundTrip(uri))
        assertEquals("测试甲的电脑", roundTrip("测试甲的电脑"))
    }

    @Test fun hasTheQuietZoneScannersNeed() {
        val m = QrCode.matrix("otpauth://totp/x?secret=ABC")
        for (i in 0 until m.width) for (k in 0 until 4) {
            assertEquals(false, m.get(i, k)); assertEquals(false, m.get(k, i))
        }
    }
}
