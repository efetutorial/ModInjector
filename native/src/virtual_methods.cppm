module;

#include <vector>
#include <jni.h>
#include <jvmti.h>

export module modinjector.virtual_methods;

export {
    bool Contains(JNIEnv *env, const std::vector<jclass> &classes, jclass clazz);
    bool IsPatched(JNIEnv *env, jclass clazz);
    bool IsPatchHolder(JNIEnv *env, jclass clazz);
    void RestorePatches(JNIEnv *env, const std::vector<jclass> &classes); // a redefinition rebuilds the tables of a class

    void JNICALL ClassPrepareHook(jvmtiEnv *, JNIEnv *env, jthread, jclass clazz);
    jboolean JNICALL PatchVirtual(JNIEnv *env, jclass, jclass target, jclass parent, jobject original, jclass holder, jobject replacement);
}
