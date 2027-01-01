cmake_minimum_required(VERSION 3.22.1)

project(emucorec-jni LANGUAGES C CXX)

# Google Play requires 16 KiB page size support: keep every ELF load segment aligned
# even when a toolchain default changes.
add_link_options("-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# The JNI GLUE, not the emulator core. Produces libemucorec-jni.so, which
# System.loadLibrary("emucorec-jni") brings up; it then dlopen()s the core
# (libemucorec-core.so, shipped as a prebuilt in jniLibs) and forwards to its
# emucorec_* entry points. The JNI methods bind to com.sbro.emucorec.core.Ps3Core.
add_library(emucorec-jni SHARED
    emucorec-jni.cpp
)

target_link_libraries(emucorec-jni
    android
    log
)

# Optional Adreno custom Vulkan driver support (bylaws/libadrenotools submodule).
# Builds companion hook shared libs (libhook_impl.so, libmain_hook.so,
# libfile_redirect_hook.so) packaged into nativeLibraryDir alongside the glue.
set(ADRENOTOOLS_DIR "${CMAKE_CURRENT_SOURCE_DIR}/libadrenotools")
if(ANDROID_ABI STREQUAL "arm64-v8a" AND EXISTS "${ADRENOTOOLS_DIR}/CMakeLists.txt")
    add_subdirectory("${ADRENOTOOLS_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/libadrenotools")
    target_include_directories(emucorec-jni PRIVATE "${ADRENOTOOLS_DIR}/include")
    target_link_libraries(emucorec-jni adrenotools)
    target_compile_definitions(emucorec-jni PRIVATE EMUCOREC_HAVE_ADRENOTOOLS=1)
endif()
