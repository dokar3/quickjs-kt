cmake_minimum_required(VERSION 3.22)

project(quickjs_native_operations C)

if (NOT DEFINED JAVA_HOME)
    message(FATAL_ERROR "JAVA_HOME is required")
endif ()
if (NOT DEFINED QUICKJS_LIBRARY)
    message(FATAL_ERROR "QUICKJS_LIBRARY is required")
endif ()
if (NOT DEFINED QUICKJS_HEADER_DIR)
    message(FATAL_ERROR "QUICKJS_HEADER_DIR is required")
endif ()
if (NOT DEFINED NATIVE_OUTPUT_DIR)
    message(FATAL_ERROR "NATIVE_OUTPUT_DIR is required")
endif ()

if (WIN32)
    set(JAVA_PLATFORM_INCLUDE_DIR "win32")
elseif (APPLE)
    set(JAVA_PLATFORM_INCLUDE_DIR "darwin")
elseif (UNIX)
    set(JAVA_PLATFORM_INCLUDE_DIR "linux")
else()
    message(FATAL_ERROR "Unsupported platform")
endif()

add_library(quickjs_native_operations SHARED native_operations.c)

target_include_directories(quickjs_native_operations PRIVATE
        "${QUICKJS_HEADER_DIR}"
        "${JAVA_HOME}/include"
        "${JAVA_HOME}/include/${JAVA_PLATFORM_INCLUDE_DIR}"
)

set(QUICKJS_LINK_LIBRARY "${QUICKJS_LIBRARY}")
if (WIN32 AND MSVC)
    if ("${QUICKJS_LIBRARY}" MATCHES "\\.[dD][lL][lL]$")
        get_filename_component(QUICKJS_LIB_NAME "${QUICKJS_LIBRARY}" NAME)
        set(IMPLIB_DEF "${CMAKE_CURRENT_BINARY_DIR}/quickjs.def")
        set(IMPLIB_LIB "${CMAKE_CURRENT_BINARY_DIR}/quickjs.lib")

        find_program(DUMPBIN_EXECUTABLE dumpbin)
        find_program(LIB_EXECUTABLE lib)

        if (DUMPBIN_EXECUTABLE AND LIB_EXECUTABLE)
            execute_process(
                COMMAND "${DUMPBIN_EXECUTABLE}" /EXPORTS "${QUICKJS_LIBRARY}"
                OUTPUT_VARIABLE DUMPBIN_OUT
                RESULT_VARIABLE DUMPBIN_RES
            )
            if (DUMPBIN_RES EQUAL 0)
                file(WRITE "${IMPLIB_DEF}" "LIBRARY \"${QUICKJS_LIB_NAME}\"\nEXPORTS\n")
                string(REPLACE "\r\n" "\n" DUMPBIN_OUT "${DUMPBIN_OUT}")
                string(REPLACE "\n" ";" DUMPBIN_LINES "${DUMPBIN_OUT}")
                foreach(line ${DUMPBIN_LINES})
                    if (line MATCHES "^ +[0-9]+ +[0-9A-Fa-f]+ +[0-9A-Fa-f]+ +[A-Za-z0-9_]+")
                        string(REGEX REPLACE "^ +([0-9]+) +[0-9A-Fa-f]+ +[0-9A-Fa-f]+ +([A-Za-z0-9_]+).*" "\\1" ORD "${line}")
                        string(REGEX REPLACE "^ +([0-9]+) +[0-9A-Fa-f]+ +[0-9A-Fa-f]+ +([A-Za-z0-9_]+).*" "\\2" FUNC_NAME "${line}")
                        file(APPEND "${IMPLIB_DEF}" "    ${FUNC_NAME} @${ORD}\n")
                    endif()
                endforeach()

                if (CMAKE_SIZEOF_VOID_P EQUAL 8)
                    set(LIB_MACHINE_FLAG "/machine:x64")
                else()
                    set(LIB_MACHINE_FLAG "/machine:x86")
                endif()

                execute_process(
                    COMMAND "${LIB_EXECUTABLE}" "/def:${IMPLIB_DEF}" "/out:${IMPLIB_LIB}" "${LIB_MACHINE_FLAG}"
                    RESULT_VARIABLE LIB_RES
                )
                if (LIB_RES EQUAL 0)
                    set(QUICKJS_LINK_LIBRARY "${IMPLIB_LIB}")
                endif()
            endif()
        endif()
    endif()
endif()

target_link_libraries(quickjs_native_operations PRIVATE "${QUICKJS_LINK_LIBRARY}")
get_filename_component(QUICKJS_LIBRARY_DIR "${QUICKJS_LIBRARY}" DIRECTORY)

set_target_properties(quickjs_native_operations PROPERTIES
        LIBRARY_OUTPUT_DIRECTORY "${NATIVE_OUTPUT_DIR}"
        RUNTIME_OUTPUT_DIRECTORY "${NATIVE_OUTPUT_DIR}"
        ARCHIVE_OUTPUT_DIRECTORY "${NATIVE_OUTPUT_DIR}"
        LIBRARY_OUTPUT_DIRECTORY_DEBUG "${NATIVE_OUTPUT_DIR}"
        RUNTIME_OUTPUT_DIRECTORY_DEBUG "${NATIVE_OUTPUT_DIR}"
        ARCHIVE_OUTPUT_DIRECTORY_DEBUG "${NATIVE_OUTPUT_DIR}"
        LIBRARY_OUTPUT_DIRECTORY_RELEASE "${NATIVE_OUTPUT_DIR}"
        RUNTIME_OUTPUT_DIRECTORY_RELEASE "${NATIVE_OUTPUT_DIR}"
        ARCHIVE_OUTPUT_DIRECTORY_RELEASE "${NATIVE_OUTPUT_DIR}"
        BUILD_RPATH "${QUICKJS_LIBRARY_DIR}"
        INSTALL_RPATH "${QUICKJS_LIBRARY_DIR}"
)

if (WIN32)
    set_target_properties(quickjs_native_operations PROPERTIES PREFIX "")
endif ()
