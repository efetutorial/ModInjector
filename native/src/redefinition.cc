module;

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <functional>
#include <mutex>
#include <string>
#include <string_view>
#include <utility>
#include <vector>
#include <jni.h>
#include <jvmti.h>

module modinjector.redefinition;

import modinjector.class_hooks;
import modinjector.environment;
import modinjector.opened_classes;
import modinjector.virtual_methods;

// Every redefinition goes through here
static jvmtiError ChangeClasses(JNIEnv *env, const std::vector<jclass> &classes, const std::function<jvmtiError()> &action) {
    std::lock_guard lock(classesLock);
    std::vector<OpenedClass *> closed;
    for (auto &opened : openedClasses) if (Contains(env, classes, opened.clazz)) closed.push_back(&opened);
    for (auto opened : closed) SetOpened(env, *opened, false);
    jvmtiError error = action();
    for (auto opened : closed) SetOpened(env, *opened, true);
    RestorePatches(env, classes);
    return error;
}

static std::string ErrorName(jvmtiError error) {
    char *name = nullptr;
    if (jvmti->GetErrorName(error, &name) != JVMTI_ERROR_NONE) return std::to_string(error);
    std::string result(name);
    jvmti->Deallocate(reinterpret_cast<unsigned char *>(name));
    return result;
}

static void LogRejected(jclass clazz, jvmtiError error) {
    char *signature = nullptr;
    jvmti->GetClassSignature(clazz, &signature, nullptr);
    fprintf(stderr, "[Injector] JVM rejected %s: %s\n", signature ? signature : "?", ErrorName(error).c_str());
    jvmti->Deallocate(reinterpret_cast<unsigned char *>(signature));
}

jvmtiError Retransform(JNIEnv *env, std::vector<jclass> classes) {
    std::lock_guard lock(classesLock);
    std::erase_if(classes, [&](jclass clazz) {
        jboolean modifiable = JNI_FALSE;
        jvmti->IsModifiableClass(clazz, &modifiable);
        return !modifiable || IsPatchHolder(env, clazz);
    });
    return ChangeClasses(env, classes, [&] {
        if (classes.empty()) return JVMTI_ERROR_NONE;
        jvmtiError error = jvmti->RetransformClasses((jint) classes.size(), classes.data());
        if (error != JVMTI_ERROR_NONE && classes.size() > 1) { // one bad class rejects the whole batch
            for (jclass clazz : classes) {
                error = jvmti->RetransformClasses(1, &clazz);
                if (error != JVMTI_ERROR_NONE) LogRejected(clazz, error);
            }
        }
        return error;
    });
}

// Retransforms loaded classes accepted by the filter
void RetransformMatching(JNIEnv *env, const std::function<bool(jclass, jint, std::string_view)> &filter) {
    jint count = 0;
    jclass *classes = nullptr;
    if (jvmti->GetLoadedClasses(&count, &classes) != JVMTI_ERROR_NONE) return;

    std::vector<jclass> matching;
    for (jint i = 0; i < count; i++) {
        jint constants, size;
        unsigned char *pool = nullptr;
        if (jvmti->GetConstantPool(classes[i], &constants, &size, &pool) != JVMTI_ERROR_NONE) continue;
        if (filter(classes[i], constants, std::string_view(reinterpret_cast<char *>(pool), size))) matching.push_back(classes[i]);
        jvmti->Deallocate(pool);
    }
    Retransform(env, matching);
    for (jint i = 0; i < count; i++) env->DeleteLocalRef(classes[i]);
    jvmti->Deallocate(reinterpret_cast<unsigned char *>(classes));
}

// Natives.redefineClasses
jobjectArray JNICALL RedefineClasses(JNIEnv *env, jclass, jobjectArray targets, jobjectArray contents) {
    const jsize count = env->GetArrayLength(targets);
    std::vector<jclass> classes(count);
    std::vector<std::vector<unsigned char>> bytes(count);
    std::vector<jvmtiClassDefinition> definitions(count);
    for (jsize i = 0; i < count; i++) {
        classes[i] = (jclass) env->GetObjectArrayElement(targets, i);
        jbyteArray content = (jbyteArray) env->GetObjectArrayElement(contents, i);
        bytes[i].resize(env->GetArrayLength(content));
        env->GetByteArrayRegion(content, 0, (jsize) bytes[i].size(), reinterpret_cast<jbyte *>(bytes[i].data()));
        env->DeleteLocalRef(content);
        definitions[i] = {classes[i], (jint) bytes[i].size(), bytes[i].data()};
    }

    jobjectArray errors = env->NewObjectArray(count, env->FindClass("java/lang/String"), nullptr);
    ChangeClasses(env, classes, [&] {
        // one bad class rejects the whole batch before the game stops, so halving costs few pauses
        std::function<jvmtiError(jsize, jsize)> redefine = [&](jsize from, jsize size) {
            jvmtiError error = jvmti->RedefineClasses(size, &definitions[from]);
            if (error == JVMTI_ERROR_NONE) return error;
            if (size == 1) {
                env->SetObjectArrayElement(errors, from, env->NewStringUTF(ErrorName(error).c_str()));
                return error;
            }
            redefine(from, size / 2);
            redefine(from + size / 2, size - size / 2);
            return error;
        };
        return redefine(0, count);
    });
    return errors;
}

jbyteArray JNICALL ClassBytes(JNIEnv *env, jclass, jclass target) {
    std::vector<jbyte> bytes;
    capturedClass = &bytes;
    ChangeClasses(env, {target}, [&] { return jvmti->RetransformClasses(1, &target); });
    capturedClass = nullptr;

    if (bytes.empty()) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "Can't read loaded class");
        return nullptr;
    }
    jbyteArray result = env->NewByteArray((jsize) bytes.size());
    env->SetByteArrayRegion(result, 0, (jsize) bytes.size(), bytes.data());
    return result;
}
