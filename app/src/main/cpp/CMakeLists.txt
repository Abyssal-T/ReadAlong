cmake_minimum_required(VERSION 3.22)

project(readalong_transcription LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# ReadAlong's on-device speech-to-text runtime. The pinned Needle binary is ARM64-only.
# x86_64 is used for database, Compose, archive, and instrumentation tests.
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(NEEDLE_DIR ${CMAKE_CURRENT_LIST_DIR}/../../../../third_party/needle/prebuilt/android-arm64)
    if(NOT EXISTS "${NEEDLE_DIR}/libneedle.a")
        message(FATAL_ERROR "Missing ARM64 Needle runtime at ${NEEDLE_DIR}/libneedle.a")
    endif()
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
