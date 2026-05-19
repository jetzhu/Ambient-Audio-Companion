cmake_minimum_required(VERSION 3.22.1)
project(aac_native LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(WHISPER_DIR ${CMAKE_CURRENT_SOURCE_DIR}/whisper)

# whisper.cpp + ggml(CPU backend only)— 上游 v1.7.4 vendor 子集
set(WHISPER_SOURCES
        ${WHISPER_DIR}/src/whisper.cpp
        ${WHISPER_DIR}/ggml/src/ggml.c
        ${WHISPER_DIR}/ggml/src/ggml-alloc.c
        ${WHISPER_DIR}/ggml/src/ggml-backend.cpp
        ${WHISPER_DIR}/ggml/src/ggml-backend-reg.cpp
        ${WHISPER_DIR}/ggml/src/ggml-quants.c
        ${WHISPER_DIR}/ggml/src/ggml-threading.cpp
        ${WHISPER_DIR}/ggml/src/ggml-opt.cpp
        ${WHISPER_DIR}/ggml/src/ggml-cpu/ggml-cpu.c
        ${WHISPER_DIR}/ggml/src/ggml-cpu/ggml-cpu.cpp
        ${WHISPER_DIR}/ggml/src/ggml-cpu/ggml-cpu-aarch64.cpp
        ${WHISPER_DIR}/ggml/src/ggml-cpu/ggml-cpu-hbm.cpp
        ${WHISPER_DIR}/ggml/src/ggml-cpu/ggml-cpu-quants.c
        ${WHISPER_DIR}/ggml/src/ggml-cpu/ggml-cpu-traits.cpp
        # llamafile sgemm 被 ggml-cpu.c 无条件调用(矩阵乘加速,有 ARM NEON 实现)
        ${WHISPER_DIR}/ggml/src/ggml-cpu/llamafile/sgemm.cpp
)

add_library(aac_native SHARED
        aac_native.cpp
        ${WHISPER_SOURCES}
)

# Pixel 6a Tensor G1 / Nova 9 SD778G 都是 ARMv8.2-A 含 FP16 支持
target_compile_options(aac_native PRIVATE
        -march=armv8.2-a+fp16
        -O3
        -ffunction-sections
        -fdata-sections
)

target_compile_definitions(aac_native PRIVATE
        GGML_USE_CPU
)

target_include_directories(aac_native PRIVATE
        ${WHISPER_DIR}
        ${WHISPER_DIR}/src
        ${WHISPER_DIR}/include
        ${WHISPER_DIR}/ggml/include
        ${WHISPER_DIR}/ggml/src
        ${WHISPER_DIR}/ggml/src/ggml-cpu
)

find_library(LOG_LIB log)
find_library(ANDROID_LIB android)
target_link_libraries(aac_native ${LOG_LIB} ${ANDROID_LIB})

# Android 15+ 推荐 16KB page size 对齐,消除"App Compatibility"警告
target_link_options(aac_native PRIVATE
        "-Wl,-z,max-page-size=16384"
        "-Wl,-z,common-page-size=16384"
)

# ======================================================================
# Qwen3-ASR — 独立 .so 避免与 whisper 的 ggml(1.7.4)符号冲突
# qwen3-asr.cpp 用的是更新的 ggml(0.9.5+),含 flash_attn_ext 等新算子。
# 两个 .so 各自静态链 ggml,符号被 hidden,不会跨 .so 污染。
# ======================================================================
set(QWEN_DIR ${CMAKE_CURRENT_SOURCE_DIR}/qwen3-asr)

# 关闭 ggml 子项目里多余的东西,避免编译爆炸
set(GGML_NATIVE        OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP        OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE        OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS   OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS  OFF CACHE BOOL "" FORCE)
add_subdirectory(${QWEN_DIR}/ggml ${CMAKE_CURRENT_BINARY_DIR}/qwen_ggml EXCLUDE_FROM_ALL)

add_library(qwen_asr_native SHARED
        qwen_native.cpp
        ${QWEN_DIR}/src/qwen3_asr.cpp
        ${QWEN_DIR}/src/audio_encoder.cpp
        ${QWEN_DIR}/src/text_decoder.cpp
        ${QWEN_DIR}/src/mel_spectrogram.cpp
        ${QWEN_DIR}/src/audio_injection.cpp
        ${QWEN_DIR}/src/gguf_loader.cpp
)

target_compile_options(qwen_asr_native PRIVATE
        -march=armv8.2-a+fp16
        -O3
        -ffunction-sections
        -fdata-sections
)

target_include_directories(qwen_asr_native PRIVATE
        ${QWEN_DIR}/src
        ${QWEN_DIR}/ggml/include
)

target_link_libraries(qwen_asr_native PRIVATE
        ggml ggml-base ggml-cpu
        ${LOG_LIB} ${ANDROID_LIB}
)

target_link_options(qwen_asr_native PRIVATE
        "-Wl,-z,max-page-size=16384"
        "-Wl,-z,common-page-size=16384"
)
