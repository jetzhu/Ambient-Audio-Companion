// AAC native 入口。Step 3.2 仅 hello world,验证 NDK 链路通。
// 后续 Step 3.3 会加入 whisper.cpp 的 JNI 桥接。

#include <jni.h>
#include <string>
#include <android/log.h>

#define LOG_TAG "AAC-Native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

extern "C" JNIEXPORT jstring JNICALL
Java_com_jetzhu_aac_stt_NativeWhisper_helloFromNative(JNIEnv *env, jclass /* clazz */) {
    LOGI("helloFromNative 被调用");
    std::string msg = "Hello from C++ (NDK 26, arm64-v8a)";
    return env->NewStringUTF(msg.c_str());
}
