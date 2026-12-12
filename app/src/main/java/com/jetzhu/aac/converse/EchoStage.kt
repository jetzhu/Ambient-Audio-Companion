package com.jetzhu.aac.converse

/**
 * 给识别的那一份声音在喂进识别器之前过的一道(CONV-5、C0):对话时去掉 AAC 自己的声音。
 * 只处理给识别的那一份;录进时间线的原样(编码器那一路不经过这里)。
 */
fun interface EchoStage {
    /** 麦克风的一帧和它的采集时刻 → 给识别用的那一份,长度必须相同(识别按样本数算时间)。不许改传进来的数组。 */
    fun process(mic: FloatArray, capturedAtMs: Long): FloatArray

    companion object {
        /** 没有对话时:原样 */
        val PASS_THROUGH = EchoStage { mic, _ -> mic }
    }
}
