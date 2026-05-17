package com.jetzhu.aac.stt

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 简易 WAV 解析:支持 PCM linear 16-bit mono 16kHz。
 * 不做格式校验,只用在 Step 3.3 测试 jfk.wav。
 * 生产录音是 Opus,Step 3.4 的 OpusDecoder 才是正餐。
 */
object WavReader {

    /**
     * 返回 float32 PCM(范围 [-1, 1]),从 InputStream 一次性读完。
     * @param assumedHeaderSize WAV header 通常 44 字节;非标准 WAV 可能不同,本函数不解析 fmt chunk
     */
    fun readPcm16Mono(input: InputStream, assumedHeaderSize: Int = 44): FloatArray {
        val all = input.readBytes()
        require(all.size > assumedHeaderSize) { "WAV 太小: ${all.size}" }
        val dataBytes = all.size - assumedHeaderSize
        val nSamples = dataBytes / 2
        val buf = ByteBuffer.wrap(all, assumedHeaderSize, dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(nSamples)
        for (i in 0 until nSamples) {
            out[i] = buf.short.toFloat() / 32768.0f
        }
        return out
    }
}
