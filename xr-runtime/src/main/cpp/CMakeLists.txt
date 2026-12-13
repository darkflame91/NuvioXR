cmake_minimum_required(VERSION 3.22.1)
project(nuvio_xr LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Khronos OpenXR loader for Android, imported through prefab (org.khronos.openxr:openxr_loader_for_android).
# Provides OpenXR::openxr_loader (libopenxr_loader.so) and the OpenXR headers.
find_package(OpenXR REQUIRED CONFIG)

add_library(nuvio_xr SHARED
        nuvio_xr_jni.cpp
        xr_session_runner.cpp
        egl_context.cpp
        xr_probe.cpp
        xr_capabilities.cpp
        quad_renderer.cpp
        quad_layers.cpp
        xr_input.cpp
        xr_passthrough.cpp
        foveation.cpp)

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
        GLESv3)

# 16 KB page alignment (required for Android 15+ devices with 16 KB pages; harmless elsewhere).
target_link_options(nuvio_xr PRIVATE "-Wl,-z,max-page-size=16384")
