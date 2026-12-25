module;

#include <cstddef>
#include <cstring>
#include <jni.h>
#include <jvmti.h>

module modinjector.environment;

import modinjector.platform;

JavaVM *jvm = nullptr;
jvmtiEnv *jvmti = nullptr;
JNIEnv *env = nullptr;
jobject knotClassLoader = nullptr;

void Fail(const char *message) {
    ShowMessage(message);
    ExitLibraryThread();
}

static jobject FindKnotInThreads() {
    jclass threadClass = env->FindClass("java/lang/Thread");
    jclass classLoaderClass = env->FindClass("java/lang/ClassLoader");

    jmethodID getAllStackTraces = env->GetStaticMethodID(threadClass, "getAllStackTraces", "()Ljava/util/Map;");
    jobject threadsMap = env->CallStaticObjectMethod(threadClass, getAllStackTraces);

    jclass mapClass = env->FindClass("java/util/Map");
    jmethodID keySetMethod = env->GetMethodID(mapClass, "keySet", "()Ljava/util/Set;");
    jobject threadSet = env->CallObjectMethod(threadsMap, keySetMethod);

    jclass setClass = env->FindClass("java/util/Set");
    jmethodID toArrayMethod = env->GetMethodID(setClass, "toArray", "()[Ljava/lang/Object;");
    jobjectArray threadArray = (jobjectArray) env->CallObjectMethod(threadSet, toArrayMethod);

    jint threadCount = env->GetArrayLength(threadArray);
    jmethodID getContextCL = env->GetMethodID(threadClass, "getContextClassLoader", "()Ljava/lang/ClassLoader;");

    jobject resultCL = nullptr;

    for (int i = 0; i < threadCount; i++) {
        jobject thread = env->GetObjectArrayElement(threadArray, i);
        jobject cl = env->CallObjectMethod(thread, getContextCL);

        if (cl != nullptr) {
            jclass clObjClass = env->GetObjectClass(cl);
            jclass classClazz = env->FindClass("java/lang/Class");
            jmethodID getName = env->GetMethodID(classClazz, "getName", "()Ljava/lang/String;");
            jstring clName = (jstring) env->CallObjectMethod(clObjClass, getName);

            const char *nameStr = env->GetStringUTFChars(clName, nullptr);
            bool isKnot = (strstr(nameStr, "knot") != nullptr);

            env->ReleaseStringUTFChars(clName, nameStr);

            env->DeleteLocalRef(clName);
            env->DeleteLocalRef(clObjClass);
            env->DeleteLocalRef(classClazz);

            if (isKnot) {
                resultCL = cl;
                env->DeleteLocalRef(thread);
                break;
            }
            env->DeleteLocalRef(cl);
        }
        env->DeleteLocalRef(thread);
    }

    env->DeleteLocalRef(threadArray);
    env->DeleteLocalRef(threadSet);
    env->DeleteLocalRef(threadsMap);
    env->DeleteLocalRef(threadClass);
    env->DeleteLocalRef(classLoaderClass);
    env->DeleteLocalRef(mapClass);
    env->DeleteLocalRef(setClass);

    return resultCL;
}

void ConnectToJvm() {
    jsize count = 0;
    auto getCreatedVms = reinterpret_cast<jint (JNICALL *)(JavaVM **, jsize, jsize *)>(JvmSymbol("JNI_GetCreatedJavaVMs"));
    if (!getCreatedVms || getCreatedVms(&jvm, 1, &count) != JNI_OK || count == 0) Fail("Failed to get the JVM");

    jint result = jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (result == JNI_EDETACHED) result = jvm->AttachCurrentThread(reinterpret_cast<void **>(&env), nullptr);
    if (result != JNI_OK) Fail("Failed to attach to the JVM");

    jobject loader = FindKnotInThreads();
    if (!loader || env->ExceptionCheck()) {
        env->ExceptionClear();
        Fail("Fabric Loader is not found in this process");
    }
    knotClassLoader = env->NewGlobalRef(loader);
}

void EnableJvmti() {
    if (jvm->GetEnv(reinterpret_cast<void **>(&jvmti), JVMTI_VERSION_1_2) != JNI_OK) Fail("Failed to get JVMTI");

    jvmtiCapabilities capabilities = {};
    capabilities.can_redefine_classes = 1;
    capabilities.can_retransform_classes = 1;
    capabilities.can_redefine_any_class = 1;
    capabilities.can_get_constant_pool = 1;
    capabilities.can_get_bytecodes = 1;
    capabilities.can_generate_compiled_method_load_events = 1;
    if (jvmti->AddCapabilities(&capabilities) != JVMTI_ERROR_NONE) Fail("This JVM does not allow changing loaded classes");
}

jclass LoadClass(const char *name) {
    jmethodID loadClass = env->GetMethodID(env->FindClass("java/lang/ClassLoader"), "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    jclass result = (jclass) env->CallObjectMethod(knotClassLoader, loadClass, env->NewStringUTF(name));
    if (!env->ExceptionCheck()) return result;
    env->ExceptionClear();
    return nullptr;
}
