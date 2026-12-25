module;

#include <functional>
#include <string_view>
#include <vector>
#include <jni.h>
#include <jvmti.h>

export module modinjector.redefinition;

export {
    // All classes at once: each call stops the game for tens of milliseconds
    jvmtiError Retransform(JNIEnv *env, std::vector<jclass> classes);
    void RetransformMatching(JNIEnv *env, const std::function<bool(jclass, jint, std::string_view)> &filter);

    jobjectArray JNICALL RedefineClasses(JNIEnv *env, jclass, jobjectArray targets, jobjectArray contents);
    jbyteArray JNICALL ClassBytes(JNIEnv *env, jclass, jclass target);
}
