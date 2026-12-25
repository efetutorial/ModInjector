module;

#include <cstdint>
#include <mutex>
#include <utility>
#include <vector>
#include <jni.h>

export module modinjector.opened_classes;

export {
    // Things the class file forbids: cleared for the running class, restored while HotSpot compares it with a new version
    struct OpenedClass {
        jclass clazz;
        char *flags = nullptr; // final class
        bool isStale = false;
        char *permitted = nullptr; // sealed class: address of the pointer to its permitted subclasses
        char *permittedValue = nullptr;
        std::vector<std::pair<jmethodID, uint16_t>> constructors = {}; // private ones and their flags
    };

    extern std::recursive_mutex classesLock;
    extern std::vector<OpenedClass> openedClasses;

    void SetOpened(JNIEnv *env, OpenedClass &opened, bool open);

    jboolean JNICALL OpenClass(JNIEnv *env, jclass, jclass clazz, jint access, jobjectArray permitted);
    jboolean JNICALL OpenField(JNIEnv *env, jclass, jclass clazz, jstring name, jstring desc);
    jboolean JNICALL OpenConstructor(JNIEnv *env, jclass, jclass clazz, jobject constructor);
}
