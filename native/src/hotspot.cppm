module;

#include <cstdint>
#include <cstring>
#include <jni.h>

export module modinjector.hotspot;

export {
    constexpr int JAVA_MODIFIERS = 0xFFF; // JVM_ACC_PUBLIC to JVM_ACC_STRICT, the bits above are not compared

    template<typename T>
    T Read(const char *address) {
        T value;
        memcpy(&value, address, sizeof(T));
        return value;
    }

    template<typename T>
    void Write(char *address, T value) {
        memcpy(address, &value, sizeof(T));
    }

    // Layout of loaded classes. Offsets come from the tables HotSpot exports for its serviceability agent, -1 when this JVM has no such field.
    int64_t VmField(const char *type, const char *field); // value of a static int
    int64_t VmSize(const char *type);
    char *KlassOf(JNIEnv *env, jclass clazz);
    char *MethodAddress(JNIEnv *env, jclass clazz, jmethodID method);
}
