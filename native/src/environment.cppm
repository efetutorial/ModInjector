module;

#include <cstddef>
#include <jni.h>
#include <jvmti.h>

export module modinjector.environment;

export {
    extern JavaVM *jvm;
    extern jvmtiEnv *jvmti;
    extern JNIEnv *env; // of the library thread
    extern jobject knotClassLoader;

    [[noreturn]] void Fail(const char *message);
    void ConnectToJvm();
    void EnableJvmti();
    jclass LoadClass(const char *name); // nullptr when there is no such class
}
