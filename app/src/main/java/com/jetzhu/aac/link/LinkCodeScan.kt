package com.jetzhu.aac.link

import com.journeyapps.barcodescanner.ScanOptions

/**
 * 扫电脑端显示的二维码(`python -m aac_companion.link code --qr`)来填直连码,省得手抄两百多个字。
 *
 * 二维码里就是直连码那一串字。识别在手机上做(ZXing),不联网;画面不保存,也不记"扫过什么"。
 * 扫到的东西是钥匙:不写日志。
 */
object LinkCodeScan {

    /** 打开取景界面的参数:只认二维码,不响提示音,不存图 */
    fun options(prompt: String): ScanOptions = ScanOptions()
        .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
        .setPrompt(prompt)
        .setBeepEnabled(false)
        .setBarcodeImageEnabled(false)
        .setOrientationLocked(false)

    /** 扫到的是直连码就返回它(去掉首尾空白);不是(别的二维码、没扫到)返回 null */
    fun accept(scanned: String?): String? = scanned?.trim()?.takeIf { LinkCode.parse(it) != null }
}
