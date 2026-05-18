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
