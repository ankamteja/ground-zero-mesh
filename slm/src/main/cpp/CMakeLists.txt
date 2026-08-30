cmake_minimum_required(VERSION 3.22.1)
project(gzmslm CXX C)

# ---------------------------------------------------------------------------------------
# llama.cpp, pinned as a submodule at tag b6100.
#
# Pinned rather than floating on purpose. This is the one dependency in the project whose
# upstream renames public functions between releases (llama_new_context_with_model became
# llama_init_from_model; llama_token_is_eog became llama_vocab_is_eog), so an unpinned
# submodule means a build that compiled on Tuesday fails on Wednesday for reasons that have
# nothing to do with anything anyone here changed. Moving the pin is a deliberate commit.
# ---------------------------------------------------------------------------------------

set(LLAMA_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS    OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL           OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP          OFF CACHE BOOL "" FORCE)  # the NDK ships no libomp for every ABI

# Build the CPU backend only.
#
# There is a real temptation to reach for the GPU or NPU here. Neither is taken: OpenCL on
# Android needs a vendor ICD this app cannot assume, and the NPU paths (QNN, Hexagon) need
# per-SoC SDKs and a per-SoC model conversion. A phone in a disaster is whatever phone the
# person had, so the backend has to be the one that exists on all of them. The battery gate
# is calibrated against this decision — see PowerPolicy.SLM_DRAW_MA.
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_OPENCL OFF CACHE BOOL "" FORCE)

# arm64 dot-product and matrix extensions, where the toolchain offers them. These are what
# make a 0.5B model answer in seconds rather than in a minute, and every 64-bit Android
# device since roughly 2017 has the first two.
if (CMAKE_ANDROID_ARCH_ABI STREQUAL "arm64-v8a")
    set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
    add_compile_options(-march=armv8.2-a+dotprod+fp16)
endif()

add_subdirectory(llama.cpp EXCLUDE_FROM_ALL)

add_library(gzmslm SHARED gzm_llama.cpp)

target_link_libraries(gzmslm PRIVATE llama android log)
target_compile_features(gzmslm PRIVATE cxx_std_17)
target_compile_options(gzmslm PRIVATE -fexceptions -O3)
