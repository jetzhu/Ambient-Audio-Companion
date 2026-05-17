cmake_minimum_required(VERSION 3.22.1)
project(aac_native LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Step 3.2 脚手架阶段:只编 aac_native.cpp 一个 JNI 入口
# Step 3.3 起会加入 whisper.cpp + ggml 源码
add_library(aac_native SHARED
        aac_native.cpp
)

find_library(log-lib log)
target_link_libraries(aac_native ${log-lib})
