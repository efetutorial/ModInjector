module;

#include <atomic>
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

    // Other threads of the JVM read this memory without locks: they see the old value or the new one, never a mix.
    // The address must be aligned, like every field of HotSpot.
    template<typename T>
    void Write(char *address, T value) {
        std::atomic_ref<T>(*reinterpret_cast<T *>(address)).store(value, std::memory_order_release);
    }

    // Layout of loaded classes. Offsets come from the tables HotSpot exports for its serviceability agent, -1 when this JVM has no such field.
    int64_t VmField(const char *type, const char *field); // value of a static int
    int64_t VmSize(const char *type);
    char *KlassOf(JNIEnv *env, jclass clazz); // nullptr when the layout is unknown
    char *MethodAddress(JNIEnv *env, jclass clazz, jmethodID method);
}
