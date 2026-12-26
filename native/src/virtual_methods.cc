module;

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <stdexcept>
#include <utility>
#include <vector>
#include <jni.h>
#include <jvmti.h>

module modinjector.virtual_methods;

import modinjector.class_file;
import modinjector.environment;
import modinjector.errors;
import modinjector.handles;
import modinjector.hotspot;
import modinjector.opened_classes;

struct VirtualPatch { jclass target, parent; jmethodID original; char *method; };
static std::recursive_mutex patchLock; // guards everything below
static std::vector<VirtualPatch> virtualPatches; // superclasses first
static std::vector<jclass> patchHolders, patchedClasses;

bool Contains(JNIEnv *env, const std::vector<jclass> &classes, jclass clazz) {
    return std::ranges::any_of(classes, [&](jclass other) { return env->IsSameObject(other, clazz); });
}

// JVM looks for a method in three places: vtable, itable and the list of inherited default methods
static void ApplyPatches(JNIEnv *env, jclass clazz) {
    static const int64_t vtable = VmSize("InstanceKlass"), vtableLength = VmField("Klass", "_vtable_len"), itableLength = VmField("InstanceKlass", "_itable_len");
    static const int64_t defaults = VmField("InstanceKlass", "_default_methods"), data = VmField("Array<Method*>", "_data");
    char *klass = KlassOf(env, clazz);
    if (!klass) throw std::runtime_error("Can't find a class in the memory of the JVM");
    char *list = Read<char *>(klass + defaults);

    std::lock_guard lock(patchLock);
    for (size_t i = 0; i < virtualPatches.size(); i++) {
        auto &patch = virtualPatches[i];
        if (!env->IsAssignableFrom(clazz, patch.target)) continue;
        std::vector<char *> replaced = {MethodAddress(env, patch.parent, patch.original)};
        for (size_t j = 0; j < i; j++) if (virtualPatches[j].original == patch.original) replaced.push_back(virtualPatches[j].method);

        auto replace = [&](char *address, jint count) {
            for (jint k = 0; k < count; k++) {
                char *method = Read<char *>(address + k * sizeof(char *));
                if (method && std::ranges::contains(replaced, method)) Write(address + k * sizeof(char *), patch.method);
            }
        };
        replace(klass + vtable, Read<jint>(klass + vtableLength) + Read<jint>(klass + itableLength));
        if (list) replace(list + data, Read<jint>(list));
    }
}

bool IsPatched(JNIEnv *env, jclass clazz) {
    std::lock_guard lock(patchLock);
    return std::ranges::any_of(virtualPatches, [&](auto &patch) { return env->IsAssignableFrom(clazz, patch.target); });
}

bool IsPatchHolder(JNIEnv *env, jclass clazz) {
    std::lock_guard lock(patchLock);
    return Contains(env, patchHolders, clazz);
}

void RestorePatches(JNIEnv *env, const std::vector<jclass> &classes) {
    std::lock_guard lock(patchLock);
    for (jclass clazz : patchedClasses) if (Contains(env, classes, clazz)) ApplyPatches(env, clazz);
}

// Applies all patches to a class that is ready to use, if there are any for it
static void PatchClass(JNIEnv *env, jclass clazz) {
    jboolean isInterface = JNI_FALSE;
    Check(jvmti->IsInterface(clazz, &isInterface), "get the kind of a class");
    std::lock_guard lock(patchLock);
    if (isInterface || !IsPatched(env, clazz)) return;
    if (!Contains(env, patchedClasses, clazz)) patchedClasses.push_back((jclass) env->NewGlobalRef(clazz));
    ApplyPatches(env, clazz);
}

void JNICALL ClassPrepareHook(jvmtiEnv *, JNIEnv *env, jthread, jclass clazz) {
    PatchClass(env, clazz);
}

// Natives.patchVirtual
jboolean JNICALL PatchVirtual(JNIEnv *env, jclass, jclass target, jclass parent, jobject original, jclass holder, jobject replacement) {
    for (auto field : {VmField("Klass", "_vtable_len"), VmField("InstanceKlass", "_itable_len"), VmField("InstanceKlass", "_default_methods"), VmSize("InstanceKlass")}) {
        if (field < 0) return JNI_FALSE;
    }
    jmethodID originalId = env->FromReflectedMethod(original), replacementId = env->FromReflectedMethod(replacement);
    CheckJava(env);

    std::lock_guard lock(classesLock);
    char *method = MethodAddress(env, holder, replacementId);
    if (!method || !MethodAddress(env, parent, originalId) || !KlassOf(env, target)) return JNI_FALSE;
    // The event goes first and the list of classes last: a class loaded in between is in both, and no class is missed
    Check(jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_CLASS_PREPARE, nullptr), "watch prepared classes");
    {
        std::lock_guard patches(patchLock);
        patchHolders.push_back((jclass) env->NewGlobalRef(holder));
        virtualPatches.push_back({(jclass) env->NewGlobalRef(target), (jclass) env->NewGlobalRef(parent), originalId, method});
    }
    for (jclass clazz : LoadedClasses(env)) {
        jint status = 0;
        Check(jvmti->GetClassStatus(clazz, &status), "get the status of a class");
        if (!(status & JVMTI_CLASS_STATUS_PREPARED) || (status & JVMTI_CLASS_STATUS_ARRAY)) continue;
        if (env->IsAssignableFrom(clazz, target)) PatchClass(env, clazz);
    }
    return JNI_TRUE;
}
