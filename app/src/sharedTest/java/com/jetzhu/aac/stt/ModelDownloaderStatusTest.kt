package com.jetzhu.aac.stt

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 下载被取消(离开设置页、系统停了下载任务)以后的状态:不能停在"下载中 / 排队中"
 * (设置页那几个状态下不给按钮,刷新也跳过它们)。
 */
class ModelDownloaderStatusTest {
    @Test
    fun a_stopped_download_lands_on_a_state_that_offers_a_button() {
        assertEquals(ModelDownloader.Status.Pending, ModelDownloader.statusAfterStop(ready = false, unmetered = true, userInitiated = true))
        assertEquals(ModelDownloader.Status.Pending, ModelDownloader.statusAfterStop(ready = false, unmetered = false, userInitiated = true))
        assertEquals(ModelDownloader.Status.Pending, ModelDownloader.statusAfterStop(ready = false, unmetered = true, userInitiated = false))
        // 自动下载在计费网络上被停:等 Wi-Fi
        assertEquals(ModelDownloader.Status.WaitingWifi, ModelDownloader.statusAfterStop(ready = false, unmetered = false, userInitiated = false))
        assertEquals(ModelDownloader.Status.Ready, ModelDownloader.statusAfterStop(ready = true, unmetered = false, userInitiated = false))
    }
}
