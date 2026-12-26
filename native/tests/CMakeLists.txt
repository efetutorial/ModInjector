# unit: parsers of HotSpot and class file data, without a JVM
add_executable(unit_tests unit.cc "${PROJECT_SOURCE_DIR}/src/field_stream.cc")
target_sources(unit_tests PRIVATE FILE_SET CXX_MODULES BASE_DIRS "${PROJECT_SOURCE_DIR}/src" FILES "${PROJECT_SOURCE_DIR}/src/field_stream.ixx")
target_include_directories(unit_tests PRIVATE "${JAVA_HOME}/include" "${JAVA_HOME}/include/${JNI_PLATFORM}")
add_test(NAME unit COMMAND unit_tests)

# jvm: the real library with a small Java part (java/core) is loaded into a JVM that looks like the game (java/game)
find_program(JAVAC_COMMAND javac HINTS "${JAVA_HOME}/bin" NO_DEFAULT_PATH REQUIRED)
find_program(JAR_COMMAND jar HINTS "${JAVA_HOME}/bin" NO_DEFAULT_PATH REQUIRED)
set(GAME_CLASSES "${CMAKE_CURRENT_BINARY_DIR}/game")
set(CORE_CLASSES "${CMAKE_CURRENT_BINARY_DIR}/core")
set(TEST_CORE_JAR "${CMAKE_CURRENT_BINARY_DIR}/core.jar")
set(TEST_MOD_JAR "${CMAKE_CURRENT_BINARY_DIR}/mod.jar")
set(NATIVES_JAVA "${PROJECT_SOURCE_DIR}/../core/src/main/java/modinjector/Natives.java")
file(GLOB GAME_JAVA CONFIGURE_DEPENDS java/game/game/*.java java/game/game/knot/*.java)
file(GLOB CORE_JAVA CONFIGURE_DEPENDS java/core/modinjector/*.java)
add_custom_command(
        OUTPUT "${TEST_CORE_JAR}" "${TEST_MOD_JAR}"
        COMMAND "${CMAKE_COMMAND}" -E rm -rf "${GAME_CLASSES}" "${CORE_CLASSES}"
        COMMAND "${JAVAC_COMMAND}" -d "${GAME_CLASSES}" ${GAME_JAVA}
        COMMAND "${JAVAC_COMMAND}" -cp "${GAME_CLASSES}" -d "${CORE_CLASSES}" ${CORE_JAVA} "${NATIVES_JAVA}"
        COMMAND "${JAR_COMMAND}" cf "${TEST_CORE_JAR}" -C "${CORE_CLASSES}" .
        COMMAND "${JAR_COMMAND}" cf "${TEST_MOD_JAR}" -C "${CMAKE_CURRENT_SOURCE_DIR}" fabric.mod.json
        DEPENDS ${GAME_JAVA} ${CORE_JAVA} "${NATIVES_JAVA}" fabric.mod.json
        VERBATIM
)
add_injector(modinjector_test "${TEST_CORE_JAR}" "${TEST_MOD_JAR}")
add_test(NAME jvm COMMAND "${JAVA_COMMAND}" -Xcheck:jni -cp "${GAME_CLASSES}" game.Main "$<TARGET_FILE:modinjector_test>")
set_tests_properties(jvm PROPERTIES TIMEOUT 180)
