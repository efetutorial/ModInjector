module;

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <functional>
#include <memory>
#include <mutex>
#include <optional>
#include <stdexcept>
#include <string>
#include <string_view>
#include <utility>
#include <vector>
#include <jni.h>
#include <jvmti.h>

module modinjector.redefinition;

import modinjector.class_file;
import modinjector.class_hooks;
import modinjector.environment;
import modinjector.errors;
import modinjector.handles;
import modinjector.opened_classes;
import modinjector.virtual_methods;

namespace {
    // HotSpot compares a class with its new version, so opened classes have to look like in their class files for a moment
    class ClosedClasses {
        JNIEnv *env;
        std::vector<OpenedClass *> closed;

    public:
        ClosedClasses(JNIEnv *env, const std::vector<jclass> &classes) : env(env) {
            for (auto &opened : openedClasses) if (Contains(env, classes, opened.clazz)) closed.push_back(&opened);
            for (auto opened : closed) SetOpened(env, *opened, false);
        }
        ClosedClasses(const ClosedClasses &) = delete;
        ClosedClasses &operator=(const ClosedClasses &) = delete;
        ~ClosedClasses() { for (auto opened : closed) SetOpened(env, *opened, true); }
    };
}

// Every redefinition goes through here
static jvmtiError ChangeClasses(JNIEnv *env, const std::vector<jclass> &classes, const std::function<jvmtiError()> &action) {
    std::lock_guard lock(classesLock);
    jvmtiError error;
    {
        ClosedClasses closed(env, classes);
        error = action();
    }
    RestorePatches(env, classes);
    return error;
}

static void LogRejected(jclass clazz, jvmtiError error) {
    LogError(("JVM rejected " + ClassName(clazz) + ": " + ErrorName(error)).c_str());
}

jvmtiError Retransform(JNIEnv *env, std::vector<jclass> classes) {
    std::lock_guard lock(classesLock);
    std::erase_if(classes, [&](jclass clazz) {
        jboolean modifiable = JNI_FALSE;
        return jvmti->IsModifiableClass(clazz, &modifiable) != JVMTI_ERROR_NONE || !modifiable || IsPatchHolder(env, clazz);
    });
    if (classes.empty()) return JVMTI_ERROR_NONE;
    return ChangeClasses(env, classes, [&] {
        jvmtiError result = jvmti->RetransformClasses((jint) classes.size(), classes.data());
        if (result == JVMTI_ERROR_NONE) return result;
        if (classes.size() == 1) {
            LogRejected(classes[0], result);
            return result;
        }
        result = JVMTI_ERROR_NONE;
        for (jclass clazz : classes) { // one bad class rejects the whole batch
            const jvmtiError error = jvmti->RetransformClasses(1, &clazz);
            if (error == JVMTI_ERROR_NONE) continue;
            LogRejected(clazz, error);
            result = error;
        }
        return result;
    });
}

// Retransforms loaded classes accepted by the filter
void RetransformMatching(JNIEnv *env, const std::function<bool(jclass, jint, std::string_view)> &filter) {
    const auto classes = LoadedClasses(env);
    std::vector<jclass> matching;
    for (jclass clazz : classes) {
        const auto pool = ReadConstantPool(clazz);
        if (pool && filter(clazz, pool->count, pool->View())) matching.push_back(clazz);
    }
    Retransform(env, matching);
}

// Natives.redefineClasses
jobjectArray JNICALL RedefineClasses(JNIEnv *env, jclass, jobjectArray targets, jobjectArray contents) {
    const jsize count = env->GetArrayLength(targets);
    if (env->GetArrayLength(contents) != count) throw std::invalid_argument("Classes and their bytes must have the same length");
    std::vector<jclass> classes(count);
    std::vector<std::vector<unsigned char>> bytes(count);
    std::vector<jvmtiClassDefinition> definitions(count);
    for (jsize i = 0; i < count; i++) {
        classes[i] = (jclass) env->GetObjectArrayElement(targets, i);
        LocalRef<jbyteArray> content(env, env->GetObjectArrayElement(contents, i));
        if (!classes[i] || !content) throw std::invalid_argument("A class or its bytes are null");
        bytes[i].resize(env->GetArrayLength(content));
        env->GetByteArrayRegion(content, 0, (jsize) bytes[i].size(), reinterpret_cast<jbyte *>(bytes[i].data()));
        definitions[i] = {classes[i], (jint) bytes[i].size(), bytes[i].data()};
    }

    jclass stringClass = env->FindClass("java/lang/String");
    CheckJava(env);
    jobjectArray errors = env->NewObjectArray(count, stringClass, nullptr);
    CheckJava(env);
    if (count == 0) return errors;

    // one bad class rejects the whole batch before the game stops, so halving costs few pauses
    const std::function<void(jsize, jsize)> redefine = [&](jsize from, jsize size) {
        const jvmtiError error = jvmti->RedefineClasses(size, &definitions[from]);
        if (error == JVMTI_ERROR_NONE) return;
        if (size == 1) {
            LocalRef<jstring> name(env, env->NewStringUTF(ErrorName(error).c_str()));
            CheckJava(env);
            env->SetObjectArrayElement(errors, from, name);
            return;
        }
        redefine(from, size / 2);
        redefine(from + size / 2, size - size / 2);
    };
    ChangeClasses(env, classes, [&] {
        redefine(0, count);
        return JVMTI_ERROR_NONE; // every class has its own error
    });
    return errors;
}

// Natives.loadedBytes
jbyteArray JNICALL ClassBytes(JNIEnv *env, jclass, jclass target) {
    std::vector<jbyte> bytes;
    {
        ScopedValue capture(capturedClass, &bytes);
        ChangeClasses(env, {target}, [&] { return jvmti->RetransformClasses(1, &target); }); // always fails, see ClassLoadHook
    }
    if (bytes.empty()) throw std::runtime_error("Can't read loaded class " + ClassName(target));

    jbyteArray result = env->NewByteArray((jsize) bytes.size());
    CheckJava(env);
    env->SetByteArrayRegion(result, 0, (jsize) bytes.size(), bytes.data());
    return result;
}
