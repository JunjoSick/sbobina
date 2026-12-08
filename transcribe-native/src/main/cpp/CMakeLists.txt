cmake_minimum_required(VERSION 3.22)
project(transcribe_cohere C CXX)

# Always build optimised, even for debug APK variants (same policy as :app's whisper.cpp build).
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)

# Keep ggml and transcribe.cpp symbols internal to libtranscribe_cohere.so so they cannot collide
# with :app's libtranscribe_whisper.so in the same process, and ensure static archives are PIC.
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)

set(TRANSCRIBE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/transcribe.cpp)

set(TRANSCRIBE_BUILD_SHARED     OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_TESTS      OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_EXAMPLES   OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_TOOLS      OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_INSTALL          OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_METAL            OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_VULKAN           OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_CUDA             OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_HIP              OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_USE_OPENMP       OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_USE_SYSTEM_BLAS  OFF CACHE BOOL "" FORCE)

set(GGML_NATIVE       OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP       OFF CACHE BOOL "" FORCE)
set(GGML_CPU_KLEIDIAI OFF CACHE BOOL "" FORCE)
# Deliberately omit +i8mm here: ggml-cpu.c undefines GGML_USE_LLAMAFILE whenever
# __ARM_FEATURE_MATMUL_INT8 is defined, and transcribe.cpp mmaps weights straight from GGUF rather
# than repacking them into a CPU_REPACK buffer. Keeping dotprod + fp16 keeps tinyBLAS's ARM
# dotprod Q8_0 GEMM kernels active, avoiding a 1.2-2.1x CPU slowdown on Armv8.2+/Armv9 cores.
set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)

add_subdirectory(${TRANSCRIBE_DIR} transcribe EXCLUDE_FROM_ALL)

add_library(transcribe_cohere SHARED transcribe_jni.cpp)
target_compile_features(transcribe_cohere PRIVATE cxx_std_17)
target_compile_options(transcribe_cohere PRIVATE -O3 -Wall -Wextra)
target_include_directories(transcribe_cohere PRIVATE ${TRANSCRIBE_DIR}/include)
target_link_libraries(transcribe_cohere PRIVATE transcribe log)
# Hide every symbol pulled from static archives (libtranscribe.a, libggml*.a) so only JNIEXPORT
# entry points are visible in the dynamic symbol table.
target_link_options(transcribe_cohere PRIVATE -Wl,--exclude-libs,ALL)
