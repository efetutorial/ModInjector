module;

#include <memory>
#include <utility>
#include <jni.h>
#include <jvmti.h>

export module modinjector.handles;

import modinjector.environment;

// Owners of everything that has to be given back to the JVM
export {
    struct JvmtiDeallocator {
        void operator()(void *memory) const { jvmti->Deallocate(static_cast<unsigned char *>(memory)); }
    };

    // Results of JVMTI functions, pass std::out_ptr(memory) to them
    template<typename T>
    using JvmtiMemory = std::unique_ptr<T[], JvmtiDeallocator>;

    // Local references live until a native returns. This one is for loops and for the library thread, which never returns to Java.
    template<typename T>
    class LocalRef {
        JNIEnv *env;
        T value;

    public:
        LocalRef(JNIEnv *env, jobject value) : env(env), value(static_cast<T>(value)) {}
        LocalRef(LocalRef &&other) noexcept : env(other.env), value(std::exchange(other.value, nullptr)) {}
        LocalRef &operator=(LocalRef &&other) noexcept {
            std::swap(env, other.env);
            std::swap(value, other.value);
            return *this;
        }
        ~LocalRef() { if (value) env->DeleteLocalRef(value); }

        operator T() const { return value; }
    };

    // Changes a variable until the end of the block
    template<typename T>
    class ScopedValue {
        T &variable;
        T previous;

    public:
        ScopedValue(T &variable, T value) : variable(variable), previous(std::exchange(variable, value)) {}
        ScopedValue(const ScopedValue &) = delete;
        ScopedValue &operator=(const ScopedValue &) = delete;
        ~ScopedValue() { variable = previous; }
    };
}
