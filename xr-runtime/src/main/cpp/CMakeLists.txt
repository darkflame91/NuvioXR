cmake_minimum_required(VERSION 3.22.1)
project(nuvio_xr LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Khronos OpenXR loader for Android, imported through prefab (org.khronos.openxr:openxr_loader_for_android).
# Provides OpenXR::openxr_loader (libopenxr_loader.so) and the OpenXR headers.
find_package(OpenXR REQUIRED CONFIG)

# Surroundings: every scene source in env/ (also compiled for the desktop by xr-scripts/envpreview/build.sh).
file(GLOB NUVIO_ENV_SOURCES CONFIGURE_DEPENDS ${CMAKE_CURRENT_SOURCE_DIR}/env/*.cpp)

add_library(nuvio_xr SHARED
        ${NUVIO_ENV_SOURCES}
        nuvio_xr_jni.cpp
        xr_session_runner.cpp
        egl_context.cpp
        xr_probe.cpp
        xr_capabilities.cpp
        quad_renderer.cpp
        quad_layers.cpp
        depth_range.cpp
        glow_layer.cpp
        glow_renderer.cpp
        xr_input.cpp
        xr_passthrough.cpp
        xr_environment.cpp
        foveation.cpp
        perf_metrics.cpp
        zipdepth_ort.cpp)

# The glow's light is computed on the render thread; unoptimised (debug builds) that would take milliseconds.
set_source_files_properties(glow_layer.cpp PROPERTIES COMPILE_OPTIONS "-O2")

# ONNX Runtime C API headers (1.28.2, MIT), downloaded SHA-pinned by xr-runtime/build.gradle.kts (ortHeaders). Header
# only: libonnxruntime.so (from the app's sherpa-onnx AAR) is dlopen()ed at run time, never linked.
if(NOT NUVIO_ORT_INCLUDE_DIR)
    message(FATAL_ERROR "NUVIO_ORT_INCLUDE_DIR not set (xr-runtime/build.gradle.kts passes it)")
endif()
target_include_directories(nuvio_xr PRIVATE ${NUVIO_ORT_INCLUDE_DIR})

target_compile_definitions(nuvio_xr PRIVATE
        XR_USE_PLATFORM_ANDROID
        XR_USE_GRAPHICS_API_OPENGL_ES
        XR_USE_TIMESPEC)

target_compile_options(nuvio_xr PRIVATE -Wall -Wextra -Wno-missing-field-initializers -Werror=return-type -fvisibility=hidden)

target_link_libraries(nuvio_xr
        OpenXR::openxr_loader
        android
        log
        EGL
        GLESv3
        dl)

# 16 KB page alignment (required for Android 15+ devices with 16 KB pages; harmless elsewhere).
target_link_options(nuvio_xr PRIVATE "-Wl,-z,max-page-size=16384")

# AV1 in software: uses the libavcodec.so of the app's mpv at run time (dlopen, never linked).
add_library(nuvio_av1 SHARED av1/av1_jni.cpp av1/av1_decoder.cpp av1/av1_frames.cpp)
target_compile_options(nuvio_av1 PRIVATE -Wall -Wextra -Werror=return-type -fvisibility=hidden)
# Per-pixel work: also optimised in debug builds.
set_source_files_properties(av1/av1_frames.cpp PROPERTIES COMPILE_OPTIONS "-O3")
target_link_libraries(nuvio_av1 android log dl)
target_link_options(nuvio_av1 PRIVATE "-Wl,-z,max-page-size=16384")
