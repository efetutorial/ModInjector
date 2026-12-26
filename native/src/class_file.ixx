module;

#include <cstdint>
#include <functional>
#include <optional>
#include <string>
#include <string_view>
#include <vector>
#include <jni.h>
#include <jvmti.h>

export module modinjector.class_file;

import modinjector.handles;

export {
    struct ConstantPool {
        jint count; // one more than the last index
        jint size;
        JvmtiMemory<unsigned char> bytes;

        std::string_view View() const { return {reinterpret_cast<const char *>(bytes.get()), static_cast<size_t>(size)}; }
    };

    bool IsJvmInternal(std::string_view name); // the rewritten code itself depends on these packages
    uint16_t U2(const char *data);
    std::vector<std::string_view> ClassNames(jint constants, std::string_view pool, bool allStrings = false);
    std::string Utf8Constant(const std::string &value);
    bool ContainsAny(std::string_view bytes, const std::vector<std::string> &names);

    std::optional<ConstantPool> ReadConstantPool(jclass clazz); // nothing for arrays, primitives and classes that are not linked
    std::string ClassName(jclass clazz); // package/Name, not for arrays and primitives
    std::vector<LocalRef<jclass>> LoadedClasses(JNIEnv *env);
    bool ChecksType(jclass clazz, jint constants, std::string_view pool, const std::vector<std::string> &names);
    bool AnyMethod(jclass clazz, bool ifNotLinked, const std::function<bool(jmethodID)> &test);

    std::string ToString(JNIEnv *env, jstring string);
    std::vector<std::string> ToStrings(JNIEnv *env, jobjectArray array);
}
