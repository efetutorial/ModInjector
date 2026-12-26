module;

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>
#include <optional>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>
#include <classfile_constants.h>
#include <jni.h>
#include <jvmti.h>

module modinjector.class_file;

import modinjector.environment;
import modinjector.errors;
import modinjector.handles;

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
    const auto *entry = pool.data();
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
    return std::ranges::any_of(names, [&](const auto &name) { return bytes.contains(name); });
}

std::optional<ConstantPool> ReadConstantPool(jclass clazz) {
    ConstantPool pool = {};
    if (jvmti->GetConstantPool(clazz, &pool.count, &pool.size, std::out_ptr(pool.bytes)) != JVMTI_ERROR_NONE) return std::nullopt;
    return pool;
}

std::string ClassName(jclass clazz) {
    JvmtiMemory<char> signature; // Lpackage/Name;
    Check(jvmti->GetClassSignature(clazz, std::out_ptr(signature), nullptr), "get the name of a class");
    const auto view = std::string_view(signature.get());
    return std::string(view.starts_with('L') ? view.substr(1, view.size() - 2) : view);
}

std::vector<LocalRef<jclass>> LoadedClasses(JNIEnv *env) {
    jint count = 0;
    JvmtiMemory<jclass> classes;
    Check(jvmti->GetLoadedClasses(&count, std::out_ptr(classes)), "get loaded classes");
    std::vector<LocalRef<jclass>> result;
    result.reserve(count);
    for (jint i = 0; i < count; i++) result.emplace_back(env, classes[i]);
    return result;
}

bool AnyMethod(jclass clazz, bool ifNotLinked, const std::function<bool(jmethodID)> &test) {
    jint count = 0;
    JvmtiMemory<jmethodID> methods;
    if (jvmti->GetClassMethods(clazz, &count, std::out_ptr(methods)) != JVMTI_ERROR_NONE) return ifNotLinked;
    return std::any_of(methods.get(), methods.get() + count, test);
}

// Is there instanceof or checkcast for one of the names (operands may look like opcodes, an extra match is harmless)
bool ChecksType(jclass clazz, jint constants, std::string_view pool, const std::vector<std::string> &names) {
    const auto classNames = ClassNames(constants, pool);
    return AnyMethod(clazz, true, [&](jmethodID method) {
        jint length = 0;
        JvmtiMemory<unsigned char> code;
        if (jvmti->GetBytecodes(method, &length, std::out_ptr(code)) != JVMTI_ERROR_NONE) return false; // abstract or native
        for (jint i = 0; i + 2 < length; i++) {
            if (code[i] != JVM_OPC_checkcast && code[i] != JVM_OPC_instanceof) continue;
            const auto index = U2(reinterpret_cast<const char *>(&code[i + 1]));
            if (index < constants && std::ranges::contains(names, classNames[index])) return true;
        }
        return false;
    });
}

std::string ToString(JNIEnv *env, jstring string) {
    if (!string) throw std::invalid_argument("A string is null");
    std::string value(env->GetStringUTFLength(string) + 1, '\0'); // GetStringUTFRegion may write the final zero
    env->GetStringUTFRegion(string, 0, env->GetStringLength(string), value.data());
    CheckJava(env);
    value.pop_back();
    return value;
}

std::vector<std::string> ToStrings(JNIEnv *env, jobjectArray array) {
    std::vector<std::string> result;
    for (jsize i = 0; i < env->GetArrayLength(array); i++) {
        LocalRef<jstring> string(env, env->GetObjectArrayElement(array, i));
        result.push_back(ToString(env, string));
    }
    return result;
}
