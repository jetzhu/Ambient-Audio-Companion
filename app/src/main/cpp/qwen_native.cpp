// Qwen3-ASR JNI 桥接 — 仿 aac_native.cpp 模式。
// 输入:Kotlin 层送来 16kHz mono float32 PCM(归一化到 [-1, 1])。
// 输出:转写文本 + tokens + 时延信息(后者用于 RTF 监控)。

#include <jni.h>
#include <string>
#include <vector>
#include <android/log.h>

#include "qwen3_asr.h"

#define LOG_TAG "Qwen-Native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

extern "C" JNIEXPORT jstring JNICALL
Java_com_jetzhu_aac_stt_NativeQwen_helloFromNative(JNIEnv *env, jclass) {
    return env->NewStringUTF("Hello from Qwen3-ASR (NDK 26, arm64-v8a)");
}

// 加载 GGUF 模型;返回 Qwen3ASR* 包装的 jlong(0 失败)
extern "C" JNIEXPORT jlong JNICALL
Java_com_jetzhu_aac_stt_NativeQwen_nativeInitContext(
        JNIEnv *env, jclass, jstring jModelPath) {
    const char *path = env->GetStringUTFChars(jModelPath, nullptr);
    LOGI("加载 Qwen3-ASR 模型: %s", path);

    auto *ctx = new qwen3_asr::Qwen3ASR();
    bool ok = ctx->load_model(path);
    env->ReleaseStringUTFChars(jModelPath, path);
    if (!ok) {
        LOGE("Qwen3-ASR 模型加载失败: %s", ctx->get_error().c_str());
        delete ctx;
        return 0;
    }
    LOGI("Qwen3-ASR 模型加载成功, ctx=%p", (void *) ctx);
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT void JNICALL
Java_com_jetzhu_aac_stt_NativeQwen_nativeFreeContext(
        JNIEnv *, jclass, jlong ctxPtr) {
    if (ctxPtr == 0) return;
    auto *ctx = reinterpret_cast<qwen3_asr::Qwen3ASR *>(ctxPtr);
    delete ctx;
    LOGI("Qwen3-ASR context 释放, ctx=%p", (void *) ctx);
}

// 转写。返回 SttSegment[](单段 — Qwen 输出整段文本,无逐句分割)。
// language: "auto"/""(自动) 或 "zh"/"en" 等代码。
// max_tokens: 0 用默认 1024。
extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_jetzhu_aac_stt_NativeQwen_nativeTranscribe(
        JNIEnv *env, jclass,
        jlong ctxPtr, jfloatArray jSamples, jstring jLang,
        jint jThreads, jint jMaxTokens) {
    if (ctxPtr == 0) {
        LOGE("nativeTranscribe: ctxPtr=0");
        return nullptr;
    }
    auto *ctx = reinterpret_cast<qwen3_asr::Qwen3ASR *>(ctxPtr);

    const jsize n_samples = env->GetArrayLength(jSamples);
    float *samples = env->GetFloatArrayElements(jSamples, nullptr);

    qwen3_asr::transcribe_params params;
    params.n_threads = jThreads > 0 ? jThreads : 2;
    params.max_tokens = jMaxTokens > 0 ? jMaxTokens : 1024;
    if (jLang) {
        const char *lang = env->GetStringUTFChars(jLang, nullptr);
        if (lang) {
            std::string s(lang);
            if (s != "auto" && !s.empty()) params.language = s;
            env->ReleaseStringUTFChars(jLang, lang);
        }
    }
    params.print_progress = false;
    params.print_timing = false;

    LOGI("Qwen 开始转写: n_samples=%d, lang=%s, threads=%d, max_tokens=%d",
         n_samples, params.language.empty() ? "auto" : params.language.c_str(),
         params.n_threads, params.max_tokens);

    auto result = ctx->transcribe(samples, n_samples, params);
    env->ReleaseFloatArrayElements(jSamples, samples, JNI_ABORT);

    if (!result.success) {
        LOGE("Qwen 转写失败: %s", result.error_msg.c_str());
        return nullptr;
    }

    LOGI("Qwen 转写完成: %zu tokens, mel=%lldms enc=%lldms dec=%lldms total=%lldms",
         result.tokens.size(),
         (long long) result.t_mel_ms, (long long) result.t_encode_ms,
         (long long) result.t_decode_ms, (long long) result.t_total_ms);

    // 构造 SttSegment[1] — 整段输出,startMs=0, endMs = audio duration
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
    const int64_t audio_ms = (int64_t) n_samples * 1000 / 16000;
    jstring jText = env->NewStringUTF(result.text.c_str());
    jstring jDetectedLang = env->NewStringUTF(
            params.language.empty() ? "" : params.language.c_str());
    jobject seg = env->NewObject(
            segClass, ctor,
            jText, (jlong) 0, (jlong) audio_ms,
            (jfloat) 1.0f, jDetectedLang, nullptr);
    jobjectArray result_arr = env->NewObjectArray(1, segClass, seg);
    env->DeleteLocalRef(jText);
    env->DeleteLocalRef(jDetectedLang);
    env->DeleteLocalRef(seg);
    return result_arr;
}
