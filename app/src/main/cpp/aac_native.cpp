// AAC native JNI 桥接 — whisper.cpp 调用入口。
// 设计:Kotlin 提供已解码的 16kHz mono float32 PCM,native 端只做模型加载/释放/推理。
//      Opus 解码由 Kotlin 层(MediaCodec)负责,避免 native 重复实现。

#include <jni.h>
#include <string>
#include <vector>
#include <android/log.h>

#include "whisper.h"
#include <vector>

#define LOG_TAG "AAC-Native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

extern "C" JNIEXPORT jstring JNICALL
Java_com_jetzhu_aac_stt_NativeWhisper_helloFromNative(JNIEnv *env, jclass) {
    return env->NewStringUTF("Hello from C++ (NDK 26, arm64-v8a)");
}

// 加载模型;返回 whisper_context* 包装的 jlong(0 表示失败)
extern "C" JNIEXPORT jlong JNICALL
Java_com_jetzhu_aac_stt_NativeWhisper_nativeInitContext(
        JNIEnv *env, jclass, jstring jModelPath) {
    const char *path = env->GetStringUTFChars(jModelPath, nullptr);
    LOGI("加载 Whisper 模型: %s", path);

    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false; // 玩具版 CPU only

    whisper_context *ctx = whisper_init_from_file_with_params(path, cparams);
    env->ReleaseStringUTFChars(jModelPath, path);

    if (!ctx) {
        LOGE("Whisper 模型加载失败");
        return 0;
    }
    LOGI("Whisper 模型加载成功, ctx=%p", (void *) ctx);
    return reinterpret_cast<jlong>(ctx);
}

// 检测一段 PCM 的主导语言。返回 ISO 639-1 code(如 "zh"/"en"),失败返回 null。
// 调用比 nativeTranscribe 便宜很多:只跑一次 pcm_to_mel + encoder + 1 token decode。
// 限制:输入超过 30s 自动截到前 30s(Whisper context window 上限)。
extern "C" JNIEXPORT jstring JNICALL
Java_com_jetzhu_aac_stt_NativeWhisper_nativeDetectLanguage(
        JNIEnv *env, jclass, jlong ctxPtr, jfloatArray jSamples, jint jThreads) {
    if (ctxPtr == 0) return nullptr;
    auto *ctx = reinterpret_cast<whisper_context *>(ctxPtr);

    const jsize total = env->GetArrayLength(jSamples);
    const int limit = 16000 * 30; // Whisper 单 window 上限
    const int n = total < limit ? total : limit;
    const int n_threads = jThreads > 0 ? jThreads : 2;

    float *samples = env->GetFloatArrayElements(jSamples, nullptr);
    int rc = whisper_pcm_to_mel(ctx, samples, n, n_threads);
    env->ReleaseFloatArrayElements(jSamples, samples, JNI_ABORT);
    if (rc != 0) {
        LOGE("whisper_pcm_to_mel 失败: %d", rc);
        return nullptr;
    }
    if (whisper_encode(ctx, 0, n_threads) != 0) {
        LOGE("whisper_encode 失败");
        return nullptr;
    }
    const int max_id = whisper_lang_max_id();
    std::vector<float> probs(max_id + 1, 0.0f);
    const int detected = whisper_lang_auto_detect(ctx, 0, n_threads, probs.data());
    if (detected < 0) {
        LOGE("whisper_lang_auto_detect 失败: %d", detected);
        return nullptr;
    }
    const char *lang = whisper_lang_str(detected);
    const float prob = (detected >= 0 && detected <= max_id) ? probs[detected] : -1.0f;
    LOGI("检测到语言: %s (id=%d, prob=%.3f)", lang ? lang : "?", detected, prob);
    if (!lang) return nullptr;
    // 返回 "code:prob" 字符串,Kotlin 解析。低置信度由上层决定 fallback。
    char buf[32];
    snprintf(buf, sizeof(buf), "%s:%.3f", lang, prob);
    return env->NewStringUTF(buf);
}

extern "C" JNIEXPORT void JNICALL
Java_com_jetzhu_aac_stt_NativeWhisper_nativeFreeContext(
        JNIEnv *, jclass, jlong ctxPtr) {
    if (ctxPtr == 0) return;
    auto *ctx = reinterpret_cast<whisper_context *>(ctxPtr);
    whisper_free(ctx);
    LOGI("Whisper context 释放, ctx=%p", (void *) ctx);
}

// 转写:samples 必须是 16kHz mono float32(范围 [-1, 1])。
// 返回 SttSegment[];失败返回 null。
extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_jetzhu_aac_stt_NativeWhisper_nativeTranscribe(
        JNIEnv *env, jclass,
        jlong ctxPtr, jfloatArray jSamples, jstring jLang, jint jThreads,
        jint jAudioCtxTokens) {

    if (ctxPtr == 0) {
        LOGE("nativeTranscribe: ctxPtr=0");
        return nullptr;
    }
    auto *ctx = reinterpret_cast<whisper_context *>(ctxPtr);

    jsize n_samples = env->GetArrayLength(jSamples);
    float *samples = env->GetFloatArrayElements(jSamples, nullptr);

    // language:null/"auto" 都让 whisper 自检测
    const char *lang = nullptr;
    if (jLang) {
        lang = env->GetStringUTFChars(jLang, nullptr);
        if (lang && std::string(lang) == "auto") {
            env->ReleaseStringUTFChars(jLang, lang);
            lang = nullptr;
        }
    }

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.print_progress = false;
    params.print_realtime = false;
    params.print_timestamps = false;
    params.print_special = false;
    params.translate = false;
    params.language = lang;       // nullptr → auto detect
    params.n_threads = jThreads > 0 ? jThreads : 4;
    params.no_context = true;     // 不依赖跨切片 context
    params.single_segment = false;
    params.suppress_blank = true;
    params.detect_language = (lang == nullptr);
    // no_speech_thold 调优:
    // - 显式 lang(zh/en):0.2 让 Whisper 更激进识别(我们 Step 3 实测有效)
    // - auto detect:用默认 0.6,**0.2 + detect_language 会触发 temperature fallback
    //   循环导致单 batch 慢 10x(jet 实测自动模式 5-7 分钟不出)**
    params.no_speech_thold = params.detect_language ? 0.6f : 0.2f;
    // 对抗 repetition hallucination:温度递增更激进,decoder 进 loop 时更快 retry
    params.temperature_inc = 0.4f;
    // audio_ctx 默认 0 = 用模型最大(1500 frames = 30s);小值加速但截断长音频
    if (jAudioCtxTokens > 0) {
        params.audio_ctx = jAudioCtxTokens;
    }

    LOGI("开始 whisper_full: n_samples=%d, lang=%s, threads=%d, audio_ctx=%d",
         n_samples, lang ? lang : "auto", params.n_threads, params.audio_ctx);

    int rc = whisper_full(ctx, params, samples, n_samples);
    env->ReleaseFloatArrayElements(jSamples, samples, JNI_ABORT);
    if (lang) env->ReleaseStringUTFChars(jLang, lang);

    if (rc != 0) {
        LOGE("whisper_full 失败: rc=%d", rc);
        return nullptr;
    }

    int n_segments = whisper_full_n_segments(ctx);
    LOGI("转写完成: %d 个 segment", n_segments);

    // 检测到的语言
    int detectedId = whisper_full_lang_id(ctx);
    const char *detectedLang = whisper_lang_str(detectedId);
    jstring jDetectedLang = env->NewStringUTF(detectedLang ? detectedLang : "");

    // 构造 SttSegment[] 返回
    // SttSegment(text: String, startMs: Long, endMs: Long,
    //            confidence: Float, language: String?, speakerId: String?)
    jclass segClass = env->FindClass("com/jetzhu/aac/stt/SttSegment");
    if (!segClass) {
        LOGE("FindClass SttSegment 失败");
        return nullptr;
    }
    jmethodID ctor = env->GetMethodID(
            segClass, "<init>",
            "(Ljava/lang/String;JJFLjava/lang/String;Ljava/lang/String;)V");
    if (!ctor) {
        LOGE("GetMethodID SttSegment.<init> 失败");
        return nullptr;
    }

    jobjectArray result = env->NewObjectArray(n_segments, segClass, nullptr);
    for (int i = 0; i < n_segments; ++i) {
        const char *text = whisper_full_get_segment_text(ctx, i);
        // whisper 时间单位是 10ms tick
        int64_t t0_ms = whisper_full_get_segment_t0(ctx, i) * 10;
        int64_t t1_ms = whisper_full_get_segment_t1(ctx, i) * 10;

        jstring jText = env->NewStringUTF(text ? text : "");
        jobject seg = env->NewObject(
                segClass, ctor,
                jText, (jlong) t0_ms, (jlong) t1_ms,
                (jfloat) 0.0f, jDetectedLang, nullptr);
        env->SetObjectArrayElement(result, i, seg);
        env->DeleteLocalRef(jText);
        env->DeleteLocalRef(seg);
    }
    env->DeleteLocalRef(jDetectedLang);
    return result;
}
