# The on-device executor's native library (docs/09 §3): llama.cpp, pinned as a git submodule
# in third_party/llama.cpp, plus a thin engine and its JNI face. Everything is linked into
# one libff_executor.so.
cmake_minimum_required(VERSION 3.22.1)
project(ff_executor LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(FF_LLAMA_DIR "${CMAKE_CURRENT_LIST_DIR}/../../../../third_party/llama.cpp" CACHE PATH "llama.cpp checkout")
if(NOT EXISTS "${FF_LLAMA_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "third_party/llama.cpp is empty. Run: git submodule update --init --depth 1")
endif()

# Only the library: no tools, no server, no examples, no HTTP.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    # What the Snapdragon 855 has (Cortex-A76/A55): ARMv8.2 with dot product and half floats.
    # exec/CpuInfo.kt checks for both before this library is loaded.
    set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
endif()

add_subdirectory("${FF_LLAMA_DIR}" llama.cpp EXCLUDE_FROM_ALL)

add_library(ff_executor SHARED ff_engine.cpp ff_executor_jni.cpp)
target_compile_options(ff_executor PRIVATE -Wall -Wextra)
target_link_libraries(ff_executor PRIVATE llama ggml)
if(ANDROID)
    target_link_libraries(ff_executor PRIVATE log)
    # Android 15+ devices can have 16 KB pages.
    target_link_options(ff_executor PRIVATE "-Wl,-z,max-page-size=16384")
endif()
