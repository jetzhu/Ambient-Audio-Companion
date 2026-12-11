package com.jetzhu.aac.ui.qr

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** 二维码:在手机上画给别的设备扫(比如验证器 App 的设置链接)。只在本机画,不经过网络。 */
object QrCode {
    /** 一格一点的矩阵,四周留 4 格空白(扫码器需要);容错 M 级 */
    fun matrix(text: String, margin: Int = 4): BitMatrix =
        QRCodeWriter().encode(
            text, BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to margin, EncodeHintType.CHARACTER_SET to "UTF-8"),
        )

    /** 黑白像素(ARGB),一格一点;放大交给界面,用最近邻不糊边 */
    fun pixels(m: BitMatrix): IntArray =
        IntArray(m.width * m.height) { i -> if (m.get(i % m.width, i / m.width)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
}

/** 白底黑码,深色主题下也一样(扫码器认白底) */
@Composable
fun QrImage(text: String, contentDescription: String?, modifier: Modifier = Modifier, size: Dp = 220.dp) {
    val bitmap = remember(text) {
        val m = QrCode.matrix(text)
        Bitmap.createBitmap(QrCode.pixels(m), m.width, m.height, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    Box(modifier.background(Color.White).padding(4.dp)) {
        Image(bitmap, contentDescription, Modifier.size(size), filterQuality = FilterQuality.None)
    }
}
