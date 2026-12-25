cmake_minimum_required(VERSION 3.20)
project(modinjector CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if (NOT CMAKE_BUILD_TYPE AND NOT CMAKE_CONFIGURATION_TYPES)
    set(CMAKE_BUILD_TYPE Release)
endif ()

set(JAVA_HOME "$ENV{JAVA_HOME}" CACHE PATH "JDK 17 or newer")
set(MOD_JAR "" CACHE FILEPATH "Fabric mod to pack")
set(CORE_JAR "${CMAKE_CURRENT_SOURCE_DIR}/../core/build/libs/core.jar" CACHE FILEPATH "Java part of the injector")

find_program(JAVA_COMMAND java HINTS "${JAVA_HOME}/bin" NO_DEFAULT_PATH)
if (NOT JAVA_COMMAND OR NOT EXISTS "${JAVA_HOME}/include/jvmti.h")
    message(FATAL_ERROR "No JDK in \"${JAVA_HOME}\", set JAVA_HOME or pass -DJAVA_HOME=...")
endif ()
if (NOT EXISTS "${MOD_JAR}")
    message(FATAL_ERROR "Pass the mod: -DMOD_JAR=/path/to/mod.jar")
endif ()
if (NOT EXISTS "${CORE_JAR}")
    message(FATAL_ERROR "No ${CORE_JAR}, run \"gradlew build\" first")
endif ()

if (WIN32)
    set(PLATFORM windows)
    set(JNI_PLATFORM win32)
elseif (CMAKE_SYSTEM_NAME STREQUAL "Linux")
    set(PLATFORM linux)
    set(JNI_PLATFORM linux)
else ()
    message(FATAL_ERROR "Only Windows and Linux are supported")
endif ()

set(EMBEDDED "${CMAKE_CURRENT_BINARY_DIR}/generated/embedded.h")
file(MAKE_DIRECTORY "${CMAKE_CURRENT_BINARY_DIR}/generated")
add_custom_command(
        OUTPUT "${EMBEDDED}"
        COMMAND "${JAVA_COMMAND}" "${CMAKE_CURRENT_SOURCE_DIR}/Pack.java" "${CORE_JAR}" "${MOD_JAR}" "${EMBEDDED}"
        DEPENDS Pack.java "${CORE_JAR}" "${MOD_JAR}"
        VERBATIM
)

add_library(modinjector SHARED
        src/class_file.cpp
        src/class_hooks.cpp
        src/environment.cpp
        src/fields.cpp
        src/hotspot.cpp
        src/injector.cpp
        src/opened_classes.cpp
        src/platform_${PLATFORM}.cpp
        src/redefinition.cpp
        src/virtual_methods.cpp
        "${EMBEDDED}"
)
target_include_directories(modinjector PRIVATE "${JAVA_HOME}/include" "${JAVA_HOME}/include/${JNI_PLATFORM}" "${CMAKE_CURRENT_BINARY_DIR}/generated")

if (WIN32)
    target_link_libraries(modinjector PRIVATE user32)
else ()
    find_package(Threads REQUIRED)
    set_target_properties(modinjector PROPERTIES CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON)
    target_link_libraries(modinjector PRIVATE Threads::Threads ${CMAKE_DL_LIBS} -static-libstdc++ -static-libgcc -Wl,--exclude-libs,ALL)
endif ()
