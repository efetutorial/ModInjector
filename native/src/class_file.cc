module;

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <string>
#include <string_view>
#include <vector>
#include <classfile_constants.h>
#include <jni.h>
#include <jvmti.h>

module modinjector.class_file;

import modinjector.environment;

bool IsJvmInternal(std::string_view name) {
    return name.rfind("java/lang/", 0) == 0 || name.rfind("jdk/", 0) == 0 || name.rfind("sun/", 0) == 0;
}

uint16_t U2(const char *data) {
    return (uint8_t) data[0] << 8 | (uint8_t) data[1];
}

// Class names (or all strings) by their index in the constant pool
std::vector<std::string_view> ClassNames(jint constants, std::string_view pool, bool allStrings) {
    std::vector<int> indexes(constants);
    std::vector<std::string_view> strings(constants), names(constants);
    const char *entry = pool.data();
    for (jint i = 1; i < constants; i++) {
        int size = 4; // bytes after the tag, 4 in most entries (JVMS 4.4)
        switch (*entry) {
            case JVM_CONSTANT_Utf8: size = 2 + U2(entry + 1); strings[i] = {entry + 3, (size_t) size - 2}; break;
            case JVM_CONSTANT_Class: indexes[i] = U2(entry + 1); size = 2; break;
            case JVM_CONSTANT_Long: case JVM_CONSTANT_Double: size = 8; i++; break; // takes two indexes
            case JVM_CONSTANT_String: case JVM_CONSTANT_MethodType: case JVM_CONSTANT_Module: case JVM_CONSTANT_Package: size = 2; break;
            case JVM_CONSTANT_MethodHandle: size = 3; break;
        }
        entry += 1 + size;
    }
    if (allStrings) return strings;
    for (jint i = 1; i < constants; i++) if (indexes[i]) names[i] = strings[indexes[i]];
    return names;
}

// CONSTANT_Utf8_info
std::string Utf8Constant(const std::string &value) {
    return std::string{(char) JVM_CONSTANT_Utf8, (char) (value.size() >> 8), (char) value.size()} + value;
}

bool ContainsAny(std::string_view bytes, const std::vector<std::string> &names) {
    return std::ranges::any_of(names, [&](const std::string &name) { return bytes.contains(name); });
}

bool AnyMethod(jclass clazz, bool ifNotLinked, const std::function<bool(jmethodID)> &test) {
    jint count = 0;
    jmethodID *methods = nullptr;
    if (jvmti->GetClassMethods(clazz, &count, &methods) != JVMTI_ERROR_NONE) return ifNotLinked;
    bool result = std::any_of(methods, methods + count, test);
    jvmti->Deallocate(reinterpret_cast<unsigned char *>(methods));
    return result;
}

// Is there instanceof or checkcast for one of the names (operands may look like opcodes, an extra match is harmless)
bool ChecksType(jclass clazz, jint constants, std::string_view pool, const std::vector<std::string> &names) {
    auto classNames = ClassNames(constants, pool);
    return AnyMethod(clazz, true, [&](jmethodID method) {
        jint length = 0;
        unsigned char *code = nullptr;
        if (jvmti->GetBytecodes(method, &length, &code) != JVMTI_ERROR_NONE) return false;
        bool found = false;
        for (jint i = 0; i + 2 < length && !found; i++) {
            if (code[i] != JVM_OPC_checkcast && code[i] != JVM_OPC_instanceof) continue;
            int index = U2(reinterpret_cast<char *>(code) + i + 1);
            found = index < constants && std::ranges::contains(names, classNames[index]);
        }
        jvmti->Deallocate(code);
        return found;
    });
}

std::string ToString(JNIEnv *env, jstring string) {
    const char *chars = env->GetStringUTFChars(string, nullptr);
    std::string value(chars);
    env->ReleaseStringUTFChars(string, chars);
    return value;
}

std::vector<std::string> ToStrings(JNIEnv *env, jobjectArray array) {
    std::vector<std::string> result;
    for (jsize i = 0; i < env->GetArrayLength(array); i++) {
        jstring string = (jstring) env->GetObjectArrayElement(array, i);
        result.push_back(ToString(env, string));
        env->DeleteLocalRef(string);
    }
    return result;
}
