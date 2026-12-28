cmake_minimum_required(VERSION 3.22)

project(readalong_with_qwen3_tts LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(QWEN3_TTS_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../external/qwen3-tts.cpp")
set(GGML_DIR "${QWEN3_TTS_ROOT}/ggml")

# Forward the installed package location explicitly into nested Android CMake.
if (DEFINED ENV{SPIRV_HEADERS_CMAKE_DIR} AND EXISTS "$ENV{SPIRV_HEADERS_CMAKE_DIR}/SPIRV-HeadersConfig.cmake")
    set(SPIRV-Headers_DIR "$ENV{SPIRV_HEADERS_CMAKE_DIR}" CACHE PATH "SPIRV-Headers package directory" FORCE)
endif()

set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
if (NOT DEFINED QWEN3_ANDROID_OPENMP)
    set(QWEN3_ANDROID_OPENMP OFF)
endif()
if (ANDROID_ABI STREQUAL "x86_64")
    set(QWEN3_ANDROID_VULKAN OFF CACHE BOOL "" FORCE)
elseif (NOT DEFINED QWEN3_ANDROID_VULKAN)
    set(QWEN3_ANDROID_VULKAN ON)
endif()
if (NOT DEFINED QWEN3_ANDROID_OPENCL)
    set(QWEN3_ANDROID_OPENCL OFF)
endif()
set(GGML_OPENMP ${QWEN3_ANDROID_OPENMP} CACHE BOOL "" FORCE)
set(GGML_VULKAN ${QWEN3_ANDROID_VULKAN} CACHE BOOL "" FORCE)
set(GGML_OPENCL ${QWEN3_ANDROID_OPENCL} CACHE BOOL "" FORCE)
if (QWEN3_ANDROID_VULKAN AND CMAKE_HOST_WIN32 AND NOT DEFINED GGML_VULKAN_HOST_C_COMPILER)
    file(GLOB _qwen3_msvc_cl
        "C:/Program Files (x86)/Microsoft Visual Studio/2022/BuildTools/VC/Tools/MSVC/*/bin/Hostx64/x64/cl.exe"
        "C:/Program Files/Microsoft Visual Studio/2022/BuildTools/VC/Tools/MSVC/*/bin/Hostx64/x64/cl.exe"
    )
    list(SORT _qwen3_msvc_cl)
    list(REVERSE _qwen3_msvc_cl)
    if (_qwen3_msvc_cl)
        list(GET _qwen3_msvc_cl 0 _qwen3_host_cl)
        get_filename_component(_qwen3_host_cl_dir "${_qwen3_host_cl}" DIRECTORY)
        set(GGML_VULKAN_HOST_C_COMPILER "${_qwen3_host_cl}" CACHE FILEPATH "" FORCE)
        set(GGML_VULKAN_HOST_CXX_COMPILER "${_qwen3_host_cl}" CACHE FILEPATH "" FORCE)
        set(GGML_VULKAN_HOST_LINKER "${_qwen3_host_cl_dir}/link.exe" CACHE FILEPATH "" FORCE)
    endif()
endif()
if (QWEN3_ANDROID_VULKAN AND CMAKE_HOST_SYSTEM_NAME STREQUAL "Linux")
    set(_qwen3_glslc "${CMAKE_ANDROID_NDK}/shader-tools/linux-x86_64/glslc")
    set(_qwen3_ndk_sysroot "${CMAKE_ANDROID_NDK}/toolchains/llvm/prebuilt/linux-x86_64/sysroot")
    if (EXISTS "${_qwen3_glslc}")
        set(Vulkan_GLSLC_EXECUTABLE "${_qwen3_glslc}" CACHE FILEPATH "" FORCE)
    endif()
    # Android NDK ships the C Vulkan headers, but not the C++ vulkan.hpp wrapper.
    # Prefer the separately installed Khronos Vulkan-Headers package when supplied.
    if (DEFINED ENV{QWEN3_VULKAN_HEADERS_INCLUDE_DIR} AND
        EXISTS "$ENV{QWEN3_VULKAN_HEADERS_INCLUDE_DIR}/vulkan/vulkan.hpp")
        set(Vulkan_INCLUDE_DIR "$ENV{QWEN3_VULKAN_HEADERS_INCLUDE_DIR}" CACHE PATH "" FORCE)
    else()
        set(Vulkan_INCLUDE_DIR "${_qwen3_ndk_sysroot}/usr/include" CACHE PATH "" FORCE)
    endif()
    # API 26 is the app's minimum supported Android version and guarantees
    # VK_KHR_get_physical_device_properties2 in libvulkan. The API 24 NDK stub
    # does not provide the promoted Vulkan 1.1 core entry point.
    find_library(_qwen3_vulkan_library NAMES vulkan
        PATHS "${_qwen3_ndk_sysroot}/usr/lib/aarch64-linux-android/26"
              "${_qwen3_ndk_sysroot}/usr/lib/aarch64-linux-android"
        NO_DEFAULT_PATH)
    if (_qwen3_vulkan_library)
        set(Vulkan_LIBRARY "${_qwen3_vulkan_library}" CACHE FILEPATH "" FORCE)
    endif()
endif()
if (QWEN3_ANDROID_VULKAN AND CMAKE_HOST_WIN32)
    set(_qwen3_glslc "${CMAKE_ANDROID_NDK}/shader-tools/windows-x86_64/glslc.exe")
    if (EXISTS "${_qwen3_glslc}")
        set(Vulkan_GLSLC_EXECUTABLE "${_qwen3_glslc}" CACHE FILEPATH "" FORCE)
    endif()
endif()
add_subdirectory("${GGML_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/ggml")

# SPIRV-Headers installs the unified SPIR-V C++ headers separately from Vulkan-Headers.
# ggml-vulkan includes <spirv/unified1/spirv.hpp> directly, so propagate that include
# directory explicitly to the Vulkan backend target on hosted Android builds.
if (QWEN3_ANDROID_VULKAN AND DEFINED ENV{SPIRV_HEADERS_INCLUDE_DIR} AND
    EXISTS "$ENV{SPIRV_HEADERS_INCLUDE_DIR}/spirv/unified1/spirv.hpp" AND
    TARGET ggml-vulkan)
    target_include_directories(ggml-vulkan PRIVATE "$ENV{SPIRV_HEADERS_INCLUDE_DIR}")
endif()

# The Android API-26 Vulkan loader exports the KHR entry point, but its NDK
# link stub does not export the promoted Vulkan 1.1 core symbol. ggml calls the
# core spelling in three places. Rewrite only those call sites to the equivalent
# KHR entry point; do not use a global preprocessor alias, which also rewrites
# Vulkan-Hpp declarations and creates duplicate C++ dispatch members.
if (ANDROID AND QWEN3_ANDROID_VULKAN)
    set(_qwen3_vulkan_source "${GGML_DIR}/src/ggml-vulkan/ggml-vulkan.cpp")
    if (EXISTS "${_qwen3_vulkan_source}")
        file(READ "${_qwen3_vulkan_source}" _qwen3_vulkan_source_text)
        string(REPLACE
            "vkGetPhysicalDeviceFeatures2("
            "vkGetPhysicalDeviceFeatures2KHR("
            _qwen3_vulkan_source_text
            "${_qwen3_vulkan_source_text}")
        file(WRITE "${_qwen3_vulkan_source}" "${_qwen3_vulkan_source_text}")
    endif()
endif()

# The pinned llama.cpp submodule reuses the already-built GGML targets above.
# Keeping one GGML runtime avoids duplicate backend copies beside the Qwen3-TTS runtime.
set(LLAMA_CPP_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../external/llama.cpp")
if (NOT EXISTS "${LLAMA_CPP_ROOT}/CMakeLists.txt")
    message(FATAL_ERROR "Missing llama.cpp submodule. Run git submodule update --init --recursive.")
endif()
set(LLAMA_USE_SYSTEM_GGML OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_HTTPLIB OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
add_subdirectory("${LLAMA_CPP_ROOT}" "${CMAKE_CURRENT_BINARY_DIR}/llama.cpp")

find_package(Threads REQUIRED)

function(qwen3_link_ggml target_name)
    target_link_libraries(${target_name} PUBLIC ggml ggml-base ggml-cpu)
    if (QWEN3_ANDROID_VULKAN)
        target_link_libraries(${target_name} PUBLIC ggml-vulkan)
        target_compile_definitions(${target_name} PUBLIC QWEN3_TTS_VULKAN_ENABLED)
    endif()
    if (QWEN3_ANDROID_OPENCL)
        target_link_libraries(${target_name} PUBLIC ggml-opencl)
        target_compile_definitions(${target_name} PUBLIC QWEN3_TTS_OPENCL_ENABLED)
    endif()
endfunction()

add_library(text_tokenizer STATIC
    "${QWEN3_TTS_ROOT}/src/text_tokenizer.cpp"
    "${QWEN3_TTS_ROOT}/src/gguf_loader.cpp"
    "${QWEN3_TTS_ROOT}/src/tokenizer_unicode.cpp"
    "${QWEN3_TTS_ROOT}/src/tokenizer_unicode_data.cpp"
)
target_include_directories(text_tokenizer PUBLIC "${QWEN3_TTS_ROOT}/src" "${GGML_DIR}/include")
qwen3_link_ggml(text_tokenizer)
target_link_libraries(text_tokenizer PUBLIC Threads::Threads)

add_library(tts_transformer STATIC
    "${QWEN3_TTS_ROOT}/src/gguf_loader.cpp"
    "${QWEN3_TTS_ROOT}/src/tts_transformer.cpp"
    "${QWEN3_TTS_ROOT}/src/transformer/transformer_cache.cpp"
    "${QWEN3_TTS_ROOT}/src/transformer/transformer_debug.cpp"
    "${QWEN3_TTS_ROOT}/src/transformer/transformer_embeddings.cpp"
    "${QWEN3_TTS_ROOT}/src/transformer/transformer_graph_code_pred.cpp"
    "${QWEN3_TTS_ROOT}/src/transformer/transformer_graph_talker.cpp"
    "${QWEN3_TTS_ROOT}/src/transformer/transformer_loader.cpp"
    "${QWEN3_TTS_ROOT}/src/transformer/transformer_loader_metadata.cpp"
    "${QWEN3_TTS_ROOT}/src/transformer/transformer_loader_tensors.cpp"
    "${QWEN3_TTS_ROOT}/src/transformer/transformer_runtime.cpp"
    "${QWEN3_TTS_ROOT}/src/transformer/transformer_runtime_code_pred.cpp"
    "${QWEN3_TTS_ROOT}/src/transformer/transformer_generate.cpp"
    "${QWEN3_TTS_ROOT}/src/coreml_code_predictor_stub.cpp"
)
target_include_directories(tts_transformer PUBLIC "${QWEN3_TTS_ROOT}/src" "${GGML_DIR}/include")
qwen3_link_ggml(tts_transformer)
target_link_libraries(tts_transformer PUBLIC Threads::Threads)

add_library(audio_tokenizer_encoder STATIC
    "${QWEN3_TTS_ROOT}/src/audio_tokenizer_encoder.cpp"
    "${QWEN3_TTS_ROOT}/src/encoder/encoder_frontend.cpp"
    "${QWEN3_TTS_ROOT}/src/encoder/encoder_graph.cpp"
    "${QWEN3_TTS_ROOT}/src/encoder/encoder_loader.cpp"
    "${QWEN3_TTS_ROOT}/src/encoder/encoder_runtime.cpp"
    "${QWEN3_TTS_ROOT}/src/gguf_loader.cpp"
)
target_include_directories(audio_tokenizer_encoder PUBLIC "${QWEN3_TTS_ROOT}/src" "${GGML_DIR}/include")
qwen3_link_ggml(audio_tokenizer_encoder)
target_link_libraries(audio_tokenizer_encoder PUBLIC Threads::Threads)

add_library(speech_tokenizer_encoder STATIC
    "${QWEN3_TTS_ROOT}/src/speech_tokenizer_encoder.cpp"
    "${QWEN3_TTS_ROOT}/src/gguf_loader.cpp"
)
target_include_directories(speech_tokenizer_encoder PUBLIC "${QWEN3_TTS_ROOT}/src" "${GGML_DIR}/include")
qwen3_link_ggml(speech_tokenizer_encoder)
target_link_libraries(speech_tokenizer_encoder PUBLIC Threads::Threads)

add_library(audio_tokenizer_decoder STATIC
    "${QWEN3_TTS_ROOT}/src/decoder/decoder_cache.cpp"
    "${QWEN3_TTS_ROOT}/src/decoder/decoder_graph.cpp"
    "${QWEN3_TTS_ROOT}/src/decoder/decoder_layers.cpp"
    "${QWEN3_TTS_ROOT}/src/decoder/decoder_loader.cpp"
    "${QWEN3_TTS_ROOT}/src/decoder/decoder_runtime.cpp"
    "${QWEN3_TTS_ROOT}/src/gguf_loader.cpp"
)
target_include_directories(audio_tokenizer_decoder PUBLIC "${QWEN3_TTS_ROOT}/src" "${GGML_DIR}/include")
qwen3_link_ggml(audio_tokenizer_decoder)
target_link_libraries(audio_tokenizer_decoder PUBLIC Threads::Threads)

add_library(qwen3_tts STATIC
    "${QWEN3_TTS_ROOT}/src/common/audio_io.cpp"
    "${QWEN3_TTS_ROOT}/src/common/icl_prompt_io.cpp"
    "${QWEN3_TTS_ROOT}/src/common/speaker_embedding_io.cpp"
    "${QWEN3_TTS_ROOT}/src/pipeline/pipeline_models.cpp"
    "${QWEN3_TTS_ROOT}/src/pipeline/pipeline_runtime.cpp"
    "${QWEN3_TTS_ROOT}/src/pipeline/pipeline_synthesize.cpp"
    "${QWEN3_TTS_ROOT}/src/qwen3_tts.cpp"
    "${QWEN3_TTS_ROOT}/src/qwen3_tts_c.cpp"
)
target_include_directories(qwen3_tts PUBLIC "${QWEN3_TTS_ROOT}/src" "${GGML_DIR}/include")
target_link_libraries(qwen3_tts PUBLIC
    text_tokenizer
    tts_transformer
    audio_tokenizer_encoder
    speech_tokenizer_encoder
    audio_tokenizer_decoder
    Threads::Threads
)
target_compile_definitions(qwen3_tts PRIVATE QWEN3_TTS_EXPORT)

add_library(qwen3_tts_jni SHARED
    "${QWEN3_TTS_ROOT}/src/qwen3_tts_jni.cpp"
)
target_include_directories(qwen3_tts_jni PRIVATE "${QWEN3_TTS_ROOT}/src")
target_compile_definitions(qwen3_tts_jni PRIVATE QWEN3_TTS_STATIC)
target_link_libraries(qwen3_tts_jni PRIVATE qwen3_tts log)
target_compile_options(qwen3_tts_jni PRIVATE -O3)
target_link_options(qwen3_tts_jni PRIVATE "-Wl,-z,max-page-size=16384")
foreach(_qwen_target text_tokenizer tts_transformer audio_tokenizer_encoder speech_tokenizer_encoder audio_tokenizer_decoder qwen3_tts)
    target_compile_options(${_qwen_target} PRIVATE -O3)
endforeach()


# Existing ReadAlong Whistle transcription runtime. The pinned Needle binary is ARM64-only.
# The x86_64 Android emulator is used for database, Compose, archive, and llama JNI tests; it
# intentionally omits Whistle, whose real-device integration tests are gated to ARM64 devices.
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(NEEDLE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/needle/prebuilt/android-arm64)
    add_library(needle STATIC IMPORTED)
    set_target_properties(needle PROPERTIES IMPORTED_LOCATION ${NEEDLE_DIR}/libneedle.a)
    add_library(readalong_whistle SHARED whistle_jni.cpp)
    target_include_directories(readalong_whistle PRIVATE ${NEEDLE_DIR})
    target_compile_options(readalong_whistle PRIVATE -O3)
    target_link_libraries(readalong_whistle PRIVATE needle android log)
    target_link_options(readalong_whistle PRIVATE "-Wl,-z,max-page-size=16384")
    target_link_options(readalong_whistle PRIVATE "-Wl,--wrap=fopen" "-Wl,--wrap=_ZNSt6__ndk16thread20hardware_concurrencyEv")
elseif(ANDROID_ABI STREQUAL "x86_64")
    message(STATUS "Skipping ARM64-only Whistle/Needle runtime for x86_64 emulator tests.")
else()
    message(FATAL_ERROR "ReadAlong supports arm64-v8a for device builds and x86_64 for emulator tests.")
endif()

# On-device text-analysis engine (Qwen3 0.6B GGUF via llama.cpp).
add_library(readalong_llama_jni SHARED llama_analysis_jni.cpp)
target_include_directories(readalong_llama_jni PRIVATE "${LLAMA_CPP_ROOT}/include")
target_link_libraries(readalong_llama_jni PRIVATE llama log android)
target_compile_options(readalong_llama_jni PRIVATE -O3)
target_link_options(readalong_llama_jni PRIVATE "-Wl,-z,max-page-size=16384")
