package com.jetzhu.aac.converse

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.jetzhu.aac.core.Logger

/**
 * AAC 的声音从哪里出来(第 8.5 节,C8):戴着耳机时它到不了麦克风,不用关闸,开口可以打断。
 *
 * - Android 13 起直接问"助手这类声音现在从哪个设备出"(`getAudioDevicesForAttributes`);更早的(S21 的 Android 12)
 *   只能看接着哪些设备来推。有疑问时按外放算。
 * - 蓝牙音箱、车机在系统里也是 A2DP,分不出来:对话里 AAC 连着两次刚开口不到 1 秒就被"打断",
 *   或者打断它的话就是它自己的话,这次对话剩下的时间按外放算([suspectSpeaker])。
 * - 拔掉耳机(系统的 AUDIO_BECOMING_NOISY):AAC 立刻停下,免得突然从喇叭里出声。
 */
object OutputRoute {
    private const val TAG = "OutputRoute"
    @Volatile private var am: AudioManager? = null
    @Volatile private var phones = false
    /** 这次对话里认定其实是外放(蓝牙音箱之类) */
    @Volatile var suspectSpeaker = false
    /** 模拟器测试:当作戴着耳机(真机上不用) */
    @Volatile var debugForcePhones = false

    private val headphoneTypes = buildSet {
        add(AudioDeviceInfo.TYPE_WIRED_HEADSET); add(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
        add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP); add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        add(AudioDeviceInfo.TYPE_USB_HEADSET)
        if (Build.VERSION.SDK_INT >= 28) add(AudioDeviceInfo.TYPE_HEARING_AID)
        if (Build.VERSION.SDK_INT >= 31) add(AudioDeviceInfo.TYPE_BLE_HEADSET)
    }

    /** 现在 AAC 的声音是不是进耳机(不是外放) */
    val private: Boolean get() = (phones || debugForcePhones) && !suspectSpeaker

    fun init(context: Context) {
        if (am != null) return
        val app = context.applicationContext
        val m = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am = m
        val main = Handler(Looper.getMainLooper())
        m.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = update()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = update()
        }, main)
        // 拔耳机:先停下 AAC(系统也会发这条给放音乐的 App)
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (i?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && SpeechOut.speaking.value) {
                    Logger.i(TAG, "耳机拔了,AAC 停下")
                    ConversationController.stopSpeaking()
                }
            }
        }, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        update()
    }

    private fun update() {
        val m = am ?: return
        val now = try {
            if (Build.VERSION.SDK_INT >= 33) {
                val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                m.getAudioDevicesForAttributes(attrs).any { it.type in headphoneTypes }
            } else {
                m.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in headphoneTypes }
            }
        } catch (e: Exception) { false }
        if (now != phones) Logger.i(TAG, if (now) "AAC 的声音进耳机" else "AAC 的声音外放")
        phones = now
    }

    /** 对话开始时:重新看一次,忘掉上次对话里"其实是外放"的判断 */
    fun newConversation(context: Context) {
        init(context)
        update()
        suspectSpeaker = false
        selfInterrupts = 0
    }

    private var selfInterrupts = 0

    /**
     * 戴耳机时被打断了一次:[msIntoSentence] = 这一句开口多久被打断,[ownWords] = 打断它的话就是它自己的话。
     * 像是蓝牙音箱(自己打断自己)时返回 true,并且这次对话剩下的时间按外放算。
     */
    fun onInterruptedOnPhones(msIntoSentence: Long, ownWords: Boolean): Boolean {
        if (ownWords) selfInterrupts = 2 else if (msIntoSentence < 1_000) selfInterrupts++
        if (selfInterrupts >= 2 && !suspectSpeaker) {
            suspectSpeaker = true
            Logger.i(TAG, "像是蓝牙音箱(自己打断自己),这次对话按外放算")
            return true
        }
        return false
    }
}
