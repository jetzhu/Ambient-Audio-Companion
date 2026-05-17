# whisper.cpp vendor 子集

来源:[whisper.cpp v1.7.4](https://github.com/ggerganov/whisper.cpp/releases/tag/v1.7.4)
License:MIT(见 LICENSE 文件)

## 包含的文件
- `src/whisper.cpp` + `include/whisper.h`(主体)
- `ggml/` — 只保留 CPU backend,删除 cuda / metal / vulkan / sycl / cann / blas / amx / hip / kompute / musa / rpc
- `ggml/src/ggml-cpu/amx/*.h` 保留(被 ggml-cpu.cpp 无条件 `#include`,但函数实现在 `#if __AMX_INT8__` 内,ARM 上 dead code 消除)
- `ggml/src/ggml-cpu/llamafile/sgemm.{cpp,h}` 保留(ggml-cpu.c 无条件调 `llamafile_sgemm`,有 ARM NEON 优化)

## 升级流程
1. 下载新 whisper.cpp tarball 到 `/tmp/`
2. 重新跑 `git rm -r app/src/main/cpp/whisper/` 然后按本目录原始拷贝流程重新 vendor
3. 比较 `examples/whisper.android/lib/src/main/jni/whisper/CMakeLists.txt` 的源清单,同步到我们的 `app/src/main/cpp/CMakeLists.txt`
