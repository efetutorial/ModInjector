cmake_minimum_required(VERSION 3.28)
project(modinjector CXX)

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_CXX_SCAN_FOR_MODULES ON)

if (NOT CMAKE_BUILD_TYPE AND NOT CMAKE_CONFIGURATION_TYPES)
    set(CMAKE_BUILD_TYPE Release)
endif ()

set(JAVA_HOME "$ENV{JAVA_HOME}" CACHE PATH "JDK 17 or newer")
set(MOD_JAR "" CACHE FILEPATH "Fabric mod to pack")
option(MODINJECTOR_TESTS "Build tests, a mod is not needed for them" OFF)
set(CORE_JAR "${CMAKE_CURRENT_SOURCE_DIR}/../core/build/libs/core.jar" CACHE FILEPATH "Java part of the injector")

find_program(JAVA_COMMAND java HINTS "${JAVA_HOME}/bin" NO_DEFAULT_PATH)
if (NOT JAVA_COMMAND OR NOT EXISTS "${JAVA_HOME}/include/jvmti.h")
    message(FATAL_ERROR "No JDK in \"${JAVA_HOME}\", set JAVA_HOME or pass -DJAVA_HOME=...")
endif ()
if (NOT MOD_JAR AND NOT MODINJECTOR_TESTS)
    message(FATAL_ERROR "Pass the mod: -DMOD_JAR=/path/to/mod.jar")
endif ()
if (MOD_JAR AND NOT EXISTS "${MOD_JAR}")
    message(FATAL_ERROR "No ${MOD_JAR}")
endif ()
if (MOD_JAR AND NOT EXISTS "${CORE_JAR}")
    message(FATAL_ERROR "No ${CORE_JAR}, run \"gradlew build\" first")
endif ()

if (WIN32)
    set(PLATFORM_SOURCES platform_windows.cc)
    set(JNI_PLATFORM win32)
elseif (APPLE)
    set(PLATFORM_SOURCES platform_unix.cc platform_macos.cc)
    set(JNI_PLATFORM darwin)
elseif (CMAKE_SYSTEM_NAME MATCHES "Linux|Android")
    set(PLATFORM_SOURCES platform_unix.cc platform_linux.cc)
    set(JNI_PLATFORM linux)
else ()
    message(FATAL_ERROR "Only Windows, Linux, Android and macOS are supported")
endif ()
list(TRANSFORM PLATFORM_SOURCES PREPEND "${CMAKE_CURRENT_SOURCE_DIR}/src/")

# The injector library with the Java part and the mod inside
function(add_injector NAME CORE MOD)
    set(EMBEDDED "${CMAKE_CURRENT_BINARY_DIR}/generated/${NAME}/embedded.cc")
    cmake_path(GET EMBEDDED PARENT_PATH EMBEDDED_DIR)
    file(MAKE_DIRECTORY "${EMBEDDED_DIR}")
    add_custom_command(
            OUTPUT "${EMBEDDED}"
            COMMAND "${JAVA_COMMAND}" "${PROJECT_SOURCE_DIR}/Pack.java" "${CORE}" "${MOD}" "${EMBEDDED}"
            DEPENDS "${PROJECT_SOURCE_DIR}/Pack.java" "${CORE}" "${MOD}"
            VERBATIM
    )

    add_library(${NAME} SHARED
            ${PROJECT_SOURCE_DIR}/src/class_file.cc
            ${PROJECT_SOURCE_DIR}/src/class_hooks.cc
            ${PROJECT_SOURCE_DIR}/src/environment.cc
            ${PROJECT_SOURCE_DIR}/src/errors.cc
            ${PROJECT_SOURCE_DIR}/src/field_stream.cc
            ${PROJECT_SOURCE_DIR}/src/fields.cc
            ${PROJECT_SOURCE_DIR}/src/hotspot.cc
            ${PROJECT_SOURCE_DIR}/src/injector.cc
            ${PROJECT_SOURCE_DIR}/src/opened_classes.cc
            ${PLATFORM_SOURCES}
            ${PROJECT_SOURCE_DIR}/src/redefinition.cc
            ${PROJECT_SOURCE_DIR}/src/virtual_methods.cc
            "${EMBEDDED}"
    )
    target_sources(${NAME} PRIVATE FILE_SET CXX_MODULES BASE_DIRS "${PROJECT_SOURCE_DIR}/src" FILES
            ${PROJECT_SOURCE_DIR}/src/class_file.ixx
            ${PROJECT_SOURCE_DIR}/src/class_hooks.ixx
            ${PROJECT_SOURCE_DIR}/src/embedded.ixx
            ${PROJECT_SOURCE_DIR}/src/environment.ixx
            ${PROJECT_SOURCE_DIR}/src/errors.ixx
            ${PROJECT_SOURCE_DIR}/src/field_stream.ixx
            ${PROJECT_SOURCE_DIR}/src/fields.ixx
            ${PROJECT_SOURCE_DIR}/src/handles.ixx
            ${PROJECT_SOURCE_DIR}/src/hotspot.ixx
            ${PROJECT_SOURCE_DIR}/src/injector.ixx
            ${PROJECT_SOURCE_DIR}/src/opened_classes.ixx
            ${PROJECT_SOURCE_DIR}/src/platform.ixx
            ${PROJECT_SOURCE_DIR}/src/redefinition.ixx
            ${PROJECT_SOURCE_DIR}/src/virtual_methods.ixx
    )
    target_include_directories(${NAME} PRIVATE "${JAVA_HOME}/include" "${JAVA_HOME}/include/${JNI_PLATFORM}")

    if (WIN32)
        target_link_libraries(${NAME} PRIVATE user32)
        if (MINGW)
            target_link_options(${NAME} PRIVATE -static)
        endif ()
    else ()
        find_package(Threads REQUIRED)
        set_target_properties(${NAME} PROPERTIES CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON)
        target_link_libraries(${NAME} PRIVATE Threads::Threads ${CMAKE_DL_LIBS})
        if (CMAKE_CXX_COMPILER_ID STREQUAL "GNU") # players may have only an older library of GCC
            target_link_options(${NAME} PRIVATE -static-libstdc++ -static-libgcc)
        endif ()
        if (APPLE)
            target_link_options(${NAME} PRIVATE -Wl,-exported_symbol,_Agent_OnAttach)
        else ()
            target_link_options(${NAME} PRIVATE -Wl,--exclude-libs,ALL)
        endif ()
    endif ()
endfunction()

if (MOD_JAR)
    add_injector(modinjector "${CORE_JAR}" "${MOD_JAR}")
endif ()
if (MODINJECTOR_TESTS)
    enable_testing()
    add_subdirectory(tests)
endif ()
