module;

#include <stdexcept>
#include <string>
#include <jni.h>
#include <jvmti.h>

module modinjector.environment;

import modinjector.class_file;
import modinjector.errors;
import modinjector.handles;
import modinjector.platform;

JavaVM *jvm = nullptr;
jvmtiEnv *jvmti = nullptr;
JNIEnv *env = nullptr;
jobject knotClassLoader = nullptr;

static jobject CallGetter(jobject object, const char *type, const char *name, const char *desc) {
    LocalRef<jclass> clazz(env, env->FindClass(type));
    CheckJava(env);
    jmethodID method = env->GetMethodID(clazz, name, desc);
    CheckJava(env);
    jobject result = env->CallObjectMethod(object, method);
    CheckJava(env);
    return result;
}

static LocalRef<jobjectArray> AllThreads() {
    LocalRef<jclass> threadClass(env, env->FindClass("java/lang/Thread"));
    CheckJava(env);
    jmethodID getAllStackTraces = env->GetStaticMethodID(threadClass, "getAllStackTraces", "()Ljava/util/Map;");
    CheckJava(env);
    LocalRef<jobject> traces(env, env->CallStaticObjectMethod(threadClass, getAllStackTraces));
    CheckJava(env);
    LocalRef<jobject> threads(env, CallGetter(traces, "java/util/Map", "keySet", "()Ljava/util/Set;"));
    return {env, CallGetter(threads, "java/util/Set", "toArray", "()[Ljava/lang/Object;")};
}

// Threads of the game have the class loader of Fabric as their context class loader
static LocalRef<jobject> FindKnotInThreads() {
    LocalRef<jobjectArray> threads = AllThreads();
    for (jsize i = 0; i < env->GetArrayLength(threads); i++) {
        LocalRef<jobject> thread(env, env->GetObjectArrayElement(threads, i));
        LocalRef<jobject> loader(env, CallGetter(thread, "java/lang/Thread", "getContextClassLoader", "()Ljava/lang/ClassLoader;"));
        if (!loader) continue;
        LocalRef<jclass> loaderClass(env, env->GetObjectClass(loader));
        LocalRef<jstring> name(env, CallGetter(loaderClass, "java/lang/Class", "getName", "()Ljava/lang/String;"));
        if (ToString(env, name).contains("knot")) return loader;
    }
    return {env, nullptr};
}

void ConnectToJvm() {
    jsize count = 0;
    auto getCreatedVms = reinterpret_cast<jint (JNICALL *)(JavaVM **, jsize, jsize *)>(JvmSymbol("JNI_GetCreatedJavaVMs"));
    if (!getCreatedVms || getCreatedVms(&jvm, 1, &count) != JNI_OK || count == 0) throw std::runtime_error("Failed to get the JVM");

    jint result = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (result == JNI_EDETACHED) result = jvm->AttachCurrentThread(reinterpret_cast<void **>(&env), nullptr);
    if (result != JNI_OK) {
        env = nullptr;
        throw std::runtime_error("Failed to attach to the JVM");
    }

    LocalRef<jobject> loader = FindKnotInThreads();
    if (!loader) throw std::runtime_error("Fabric Loader is not found in this process");
    knotClassLoader = env->NewGlobalRef(loader);
}

void EnableJvmti() {
    if (jvm->GetEnv(reinterpret_cast<void **>(&jvmti), JVMTI_VERSION_1_2) != JNI_OK) throw std::runtime_error("Failed to get JVMTI");

    jvmtiCapabilities capabilities = {};
    capabilities.can_redefine_classes = 1;
    capabilities.can_retransform_classes = 1;
    capabilities.can_redefine_any_class = 1;
    capabilities.can_get_constant_pool = 1;
    capabilities.can_get_bytecodes = 1;
    capabilities.can_generate_compiled_method_load_events = 1;
    if (jvmti->AddCapabilities(&capabilities) != JVMTI_ERROR_NONE) throw std::runtime_error("This JVM does not allow changing loaded classes");
}

jclass LoadClass(const char *name) {
    LocalRef<jclass> loaderClass(env, env->FindClass("java/lang/ClassLoader"));
    CheckJava(env);
    jmethodID loadClass = env->GetMethodID(loaderClass, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    CheckJava(env);
    LocalRef<jstring> javaName(env, env->NewStringUTF(name));
    CheckJava(env);
    jobject result = env->CallObjectMethod(knotClassLoader, loadClass, (jstring) javaName);
    if (!env->ExceptionCheck()) return static_cast<jclass>(result);
    env->ExceptionClear();
    return nullptr;
}
