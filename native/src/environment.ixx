module;

#include <jni.h>
#include <jvmti.h>

export module modinjector.environment;

export {
    extern JavaVM *jvm;
    extern jvmtiEnv *jvmti;
    extern JNIEnv *env; // of the library thread, natives get their own one
    extern jobject knotClassLoader;

    // Both throw std::runtime_error with a message for the user
    void ConnectToJvm();
    void EnableJvmti();
    jclass LoadClass(const char *name); // nullptr when there is no such class
}
