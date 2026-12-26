module;

#include <cstdint>
#include <deque>
#include <mutex>
#include <utility>
#include <vector>
#include <jni.h>

export module modinjector.opened_classes;

export {
    // Things the class file forbids: cleared for the running class, restored while HotSpot compares it with a new version
    struct OpenedClass {
        jclass clazz;
        char *flags = nullptr; // final class: address of its access flags
        bool isStale = false;
        char *permitted = nullptr; // sealed class: address of the pointer to its permitted subclasses
        char *permittedValue = nullptr;
        std::vector<std::pair<jmethodID, uint16_t>> constructors = {}; // private ones and their flags
    };

    // Held while loaded classes are changed. Take it before the lock of virtual_methods, never after.
    extern std::recursive_mutex classesLock;
    extern std::deque<OpenedClass> openedClasses; // guarded by classesLock; a redefinition may open more classes, a deque does not move the old ones

    void SetOpened(JNIEnv *env, OpenedClass &opened, bool open);

    jboolean JNICALL OpenClass(JNIEnv *env, jclass, jclass clazz, jint access, jobjectArray permitted);
    jboolean JNICALL OpenField(JNIEnv *env, jclass, jclass clazz, jstring name, jstring desc);
    jboolean JNICALL OpenConstructor(JNIEnv *env, jclass, jclass clazz, jobject constructor);
}
