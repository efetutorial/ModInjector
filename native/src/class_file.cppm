module;

#include <cstdint>
#include <functional>
#include <string>
#include <string_view>
#include <vector>
#include <jni.h>

export module modinjector.class_file;

export {
    bool IsJvmInternal(std::string_view name); // the rewritten code itself depends on these packages
    uint16_t U2(const char *data);
    std::vector<std::string_view> ClassNames(jint constants, std::string_view pool, bool allStrings = false);
    std::string Utf8Constant(const std::string &value);
    bool ContainsAny(std::string_view bytes, const std::vector<std::string> &names);
    bool ChecksType(jclass clazz, jint constants, std::string_view pool, const std::vector<std::string> &names);
    bool AnyMethod(jclass clazz, bool ifNotLinked, const std::function<bool(jmethodID)> &test);

    std::string ToString(JNIEnv *env, jstring string);
    std::vector<std::string> ToStrings(JNIEnv *env, jobjectArray array);
}
