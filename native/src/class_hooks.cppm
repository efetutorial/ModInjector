module;

#include <vector>
#include <jni.h>

export module modinjector.class_hooks;

export {
    extern thread_local std::vector<jbyte> *capturedClass; // where to put the class file instead of transforming the class

    void EnableHooks(jclass rewriter); // the class with GameRewriter.rewrite

    void JNICALL WatchClasses(JNIEnv *env, jclass, jobjectArray types, jobjectArray methods, jobjectArray mentions);
    void JNICALL WatchField(JNIEnv *env, jclass, jstring name, jstring desc);
    void JNICALL DeoptimizeReaders(JNIEnv *env, jclass, jobjectArray ownersAndNames);
}
