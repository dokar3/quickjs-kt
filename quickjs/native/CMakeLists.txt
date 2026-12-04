cmake_minimum_required(VERSION 3.22)

string(REPLACE \\ / CURRENT_DIR ${CMAKE_CURRENT_LIST_DIR})

# Check cmake arguments
if (NOT DEFINED TARGET_PLATFORM)
    message(FATAL_ERROR "'TARGET_PLATFORM' is no set.")
endif ()
# Library type
if (NOT DEFINED LIBRARY_TYPE)
    message(FATAL_ERROR "'LIBRARY_TYPE' is not set.")
endif ()
if (NOT (LIBRARY_TYPE STREQUAL "shared" OR LIBRARY_TYPE STREQUAL "static"))
    message(FATAL_ERROR "'LIBRARY_TYPE' can only be 'shared' or 'static'.")
endif ()
# JNI
option(BUILD_WITH_JNI "Build with the JNI bridge" ON)

function(configure_jni include_sub_dir)
    if (NOT DEFINED PLATFORM_JAVA_HOME)
        message(FATAL_ERROR "'PLATFORM_JAVA_HOME' is no set!")
    endif ()
    string(REPLACE \\ / PLATFORM_JAVA_HOME ${PLATFORM_JAVA_HOME})
    set(JAVA_HOME ${PLATFORM_JAVA_HOME})
    set(ENV{JAVA_HOME} "${JAVA_HOME}")
    include_directories(${JAVA_HOME}/include ${JAVA_HOME}/include/${include_sub_dir})
    set(JAVA_AWT_LIBRARY NotNeeded)
    set(JAVA_JVM_LIBRARY NotNeeded)
    find_package(JNI REQUIRED)
endfunction()

# All sources
set(all_sources "")

# Cross compiling
if (TARGET_PLATFORM STREQUAL "linux_x64")
    set(CMAKE_TOOLCHAIN_FILE "${CURRENT_DIR}/cmake/zig-toolchain-linux_x64.cmake")
    if (BUILD_WITH_JNI)
        configure_jni("linux")
    endif ()
elseif (TARGET_PLATFORM STREQUAL "linux_aarch64")
    set(CMAKE_TOOLCHAIN_FILE "${CURRENT_DIR}/cmake/zig-toolchain-linux_aarch64.cmake")
    if (BUILD_WITH_JNI)
        configure_jni("linux")
    endif ()
elseif (TARGET_PLATFORM STREQUAL "macos_x64")
    set(CMAKE_TOOLCHAIN_FILE "${CURRENT_DIR}/cmake/zig-toolchain-macos_x64.cmake")
    if (BUILD_WITH_JNI)
        configure_jni("darwin")
    endif ()
elseif (TARGET_PLATFORM STREQUAL "macos_aarch64")
    set(CMAKE_TOOLCHAIN_FILE "${CURRENT_DIR}/cmake/zig-toolchain-macos_aarch64.cmake")
    if (BUILD_WITH_JNI)
        configure_jni("darwin")
    endif ()
elseif (TARGET_PLATFORM STREQUAL "ios_x64")
    set(CMAKE_SYSTEM_NAME "iOS")
    set(CMAKE_OSX_ARCHITECTURES "x86_64")
elseif (TARGET_PLATFORM STREQUAL "ios_aarch64")
    set(CMAKE_SYSTEM_NAME "iOS")
    set(CMAKE_OSX_ARCHITECTURES "arm64")
elseif (TARGET_PLATFORM STREQUAL "ios_simulator_aarch64")
    set(CMAKE_SYSTEM_NAME "iOS")
    set(CMAKE_OSX_ARCHITECTURES "arm64")
elseif (TARGET_PLATFORM STREQUAL "tvos_aarch64")
    set(CMAKE_SYSTEM_NAME "tvOS")
    set(CMAKE_OSX_ARCHITECTURES "arm64")
elseif (TARGET_PLATFORM STREQUAL "tvos_simulator_aarch64")
    set(CMAKE_SYSTEM_NAME "tvOS")
    set(CMAKE_OSX_ARCHITECTURES "arm64")
elseif (TARGET_PLATFORM STREQUAL "windows_x64")
    if (BUILD_WITH_JNI)
        configure_jni("win32")
    endif ()
    set(CMAKE_TOOLCHAIN_FILE "${CURRENT_DIR}/cmake/zig-toolchain-windows_x64.cmake")
    include_directories("winpthreads/include")
    if (BUILD_WITH_JNI)
        # pthread for Windows
        file(GLOB_RECURSE pthread_sources
                "winpthreads/src/*.c"
                "winpthreads/src/*.S"
        )
        list(APPEND all_sources ${pthread_sources})
    endif ()
    # For QuickJS
    add_compile_definitions(CONFIG_WIN32)
    # Add stack check implementation and exports definition
    list(APPEND all_sources "common/stack_chk.c" "quickjs.def")
elseif (TARGET_PLATFORM STREQUAL "android")
    add_compile_definitions(CONFIG_ANDROID)
endif ()

# The iOS and tvOS branches above set the system and arch but not the minimum deployment
# target, so the compiler defaults to the SDK's own version. Pin a stable one.
if (CMAKE_SYSTEM_NAME STREQUAL "iOS" OR CMAKE_SYSTEM_NAME STREQUAL "tvOS")
    set(CMAKE_OSX_DEPLOYMENT_TARGET "15.0" CACHE STRING "Minimum iOS and tvOS deployment target")
endif ()

project(quickjs)

set(CMAKE_C_STANDARD 99)
set(CMAKE_CXX_STANDARD 11)

# QuickJS version define, Gradle cmake cFlags doesn't work on Windows (maybe)
file(READ "quickjs/VERSION" VERSION_CONTENT)
string(STRIP "${VERSION_CONTENT}" CONFIG_VERSION)
add_compile_definitions(CONFIG_VERSION=\"${CONFIG_VERSION}\")

# QuickJS BigNum
add_compile_definitions(CONFIG_BIGNUM)

include_directories("quickjs" "common")

if (BUILD_WITH_JNI)
    include_directories(
            "c-vector"
            "jni"
            "jni/mapping")
endif ()

# Apply the patch proposed in bellard/quickjs#596 to a build copy of the pinned source.
find_package(Git REQUIRED)
set(quickjs_patched_dir "${CMAKE_CURRENT_BINARY_DIR}/quickjs-patched")
configure_file("quickjs/quickjs.c" "${quickjs_patched_dir}/quickjs.c" COPYONLY)
configure_file("cmake/quickjs-596.patch" "${quickjs_patched_dir}/quickjs-596.patch" @ONLY NEWLINE_STYLE LF)
# Prevent git apply from finding the enclosing checkout and skipping the patch.
execute_process(
        COMMAND "${GIT_EXECUTABLE}" --git-dir=.quickjs-patch-git-dir apply --no-index quickjs-596.patch
        WORKING_DIRECTORY "${quickjs_patched_dir}"
        COMMAND_ERROR_IS_FATAL ANY
)

# QuickJS sources
set(quickjs_sources
        "quickjs/cutils.c"
        "quickjs/dtoa.c"
        "quickjs/libregexp.c"
        "quickjs/libunicode.c"
        "${quickjs_patched_dir}/quickjs.c"
        "common/quickjs_version.c"
        "common/quickjs_interrupt.c"
        "common/quickjs_module_import.c"
)
list(APPEND all_sources ${quickjs_sources})

if (BUILD_WITH_JNI)
    # Bridge sources
    file(GLOB_RECURSE bridge_sources CONFIGURE_DEPENDS
            "jni/*.c"
            "jni/mapping/*.c")
    list(APPEND all_sources ${bridge_sources})
endif ()

if (LIBRARY_TYPE STREQUAL "shared")
    add_library(quickjs SHARED ${all_sources})
    if (TARGET_PLATFORM STREQUAL "android")
        target_link_libraries(quickjs log)
        target_link_options(quickjs PRIVATE -Wl,-z,max-page-size=16384)
    endif ()
elseif (LIBRARY_TYPE STREQUAL "static")
    add_library(quickjs STATIC ${all_sources})
endif ()
