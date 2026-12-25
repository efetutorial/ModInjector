#include "class_hooks.h"
#include "class_file.h"
#include "environment.h"
#include "opened_classes.h"
#include "redefinition.h"
#include "virtual_methods.h"

#include <algorithm>
#include <cstring>
#include <functional>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_set>
#include <jvmticmlr.h>

thread_local std::vector<jbyte> *capturedClass = nullptr;
static thread_local bool rewriting = false;
static std::vector<std::string> watchedNames, watchedMentions; // mentions are whole constants or types in descriptors
static std::vector<std::pair<std::string, std::string>> watchedFields;
static std::mutex watchLock; // class loading must not wait for a redefinition
static jclass rewriterClass = nullptr;
static jmethodID rewriteMethod = nullptr;

static bool IsWatched(std::string_view bytes) {
    std::lock_guard lock(watchLock);
    return ContainsAny(bytes, watchedNames) || ContainsAny(bytes, watchedMentions) || std::any_of(watchedFields.begin(), watchedFields.end(), [&](auto &field) {
        return bytes.find(field.first) != bytes.npos && bytes.find(field.second) != bytes.npos;
    });
}

void JNICALL ClassLoadHook(jvmtiEnv *, JNIEnv *env, jclass redefined, jobject, const char *name, jobject, jint len,
                           const unsigned char *data, jint *newLen, unsigned char **newData) {
    if (capturedClass && redefined) { // an unreadable class makes the JVM give up before it stops the game
        capturedClass->assign(data, data + len);
        if (jvmti->Allocate(1, newData) == JVMTI_ERROR_NONE) {
            **newData = 0;
            *newLen = 1;
        }
        return;
    }
    if (rewriting || !rewriteMethod || !name || IsJvmInternal(name)) return;
    if (!IsWatched({reinterpret_cast<const char *>(data), (size_t) len})) return;

    rewriting = true;
    jbyteArray bytes = env->NewByteArray(len);
    env->SetByteArrayRegion(bytes, 0, len, reinterpret_cast<const jbyte *>(data));
    jbyteArray result = (jbyteArray) env->CallStaticObjectMethod(rewriterClass, rewriteMethod, bytes);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
    } else if (result && jvmti->Allocate(env->GetArrayLength(result), newData) == JVMTI_ERROR_NONE) {
        *newLen = env->GetArrayLength(result);
        env->GetByteArrayRegion(result, 0, *newLen, reinterpret_cast<jbyte *>(*newData));
    }
    env->DeleteLocalRef(bytes);
    if (result) env->DeleteLocalRef(result);
    rewriting = false;
}

// Methods that are part of any code compiled at the moment
static std::unordered_set<jmethodID> compiledMethods;
static std::mutex compiledLock; // the JVM reports fresh compilations from its own thread

void JNICALL CompiledMethodHook(jvmtiEnv *, jmethodID method, jint, const void *, jint, const jvmtiAddrLocationMap *, const void *info) {
    std::lock_guard lock(compiledLock);
    compiledMethods.insert(method);
    for (auto record = static_cast<const jvmtiCompiledMethodLoadRecordHeader *>(info); record; record = record->next) {
        if (record->kind != JVMTI_CMLR_INLINE_INFO) continue;
        auto inlined = reinterpret_cast<const jvmtiCompiledMethodLoadInlineRecord *>(record);
        for (jint i = 0; i < inlined->numpcs; i++) {
            compiledMethods.insert(inlined->pcinfo[i].methods, inlined->pcinfo[i].methods + inlined->pcinfo[i].numstackframes);
        }
    }
}

void EnableHooks(jclass rewriter) {
    rewriterClass = (jclass) env->NewGlobalRef(rewriter);
    rewriteMethod = env->GetStaticMethodID(rewriter, "rewrite", "([B)[B");
    jvmtiEventCallbacks callbacks = {};
    callbacks.ClassFileLoadHook = ClassLoadHook;
    callbacks.CompiledMethodLoad = CompiledMethodHook;
    callbacks.ClassPrepare = ClassPrepareHook;
    jvmti->SetEventCallbacks(&callbacks, sizeof(callbacks));
    jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, nullptr);
}

// Natives.watchClasses
void JNICALL WatchClasses(JNIEnv *env, jclass, jobjectArray types, jobjectArray methods, jobjectArray mentions) {
    std::vector<std::string> added = ToStrings(env, types), methodNames = ToStrings(env, methods), addedMentions;
    for (const std::string &mention : ToStrings(env, mentions)) {
        addedMentions.push_back(Utf8Constant(mention));
        addedMentions.push_back("L" + mention + ";");
    }
    {
        std::lock_guard lock(watchLock);
        auto known = [](const std::string &name) { return std::find(watchedNames.begin(), watchedNames.end(), name) != watchedNames.end(); };
        added.erase(std::remove_if(added.begin(), added.end(), known), added.end());
        methodNames.erase(std::remove_if(methodNames.begin(), methodNames.end(), known), methodNames.end());
        watchedNames.insert(watchedNames.end(), added.begin(), added.end());
        watchedNames.insert(watchedNames.end(), methodNames.begin(), methodNames.end());
        auto knownMention = [](const std::string &mention) { return std::find(watchedMentions.begin(), watchedMentions.end(), mention) != watchedMentions.end(); };
        addedMentions.erase(std::remove_if(addedMentions.begin(), addedMentions.end(), knownMention), addedMentions.end());
        watchedMentions.insert(watchedMentions.end(), addedMentions.begin(), addedMentions.end());
    }
    RetransformMatching(env, [&](jclass clazz, jint constants, std::string_view pool) {
        char *signature = nullptr; // Lname; or Lname$Nested;
        jvmti->GetClassSignature(clazz, &signature, nullptr);
        std::string name(signature + 1);
        jvmti->Deallocate(reinterpret_cast<unsigned char *>(signature));
        if (IsJvmInternal(name)) return false;
        if (!methodNames.empty() && ContainsAny(pool, methodNames) && IsPatched(env, clazz)) return true; // super calls
        if (ContainsAny(pool, addedMentions)) return true;
        if (!ContainsAny(pool, added)) return false;
        name = name.substr(0, name.find_first_of("$;"));
        return std::find(added.begin(), added.end(), name) != added.end() || ChecksType(clazz, constants, pool, added);
    });
}

// Natives.watchField
void JNICALL WatchField(JNIEnv *env, jclass, jstring name, jstring desc) {
    std::pair<std::string, std::string> field = {Utf8Constant(ToString(env, name)), Utf8Constant(ToString(env, desc))};
    std::lock_guard lock(watchLock);
    watchedFields.push_back(field);
}

// Drops compiled code of the classes whose constant pool matches
static void DropCompiled(JNIEnv *env, const std::function<bool(jclass, std::string_view)> &filter) {
    Retransform(env, {rewriterClass}); // any redefinition cancels compilations that are still running
    {
        std::lock_guard lock(compiledLock);
        compiledMethods.clear();
    }
    jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_COMPILED_METHOD_LOAD, nullptr);
    jvmti->GenerateEvents(JVMTI_EVENT_COMPILED_METHOD_LOAD);
    jvmti->SetEventNotificationMode(JVMTI_DISABLE, JVMTI_EVENT_COMPILED_METHOD_LOAD, nullptr);
    std::unordered_set<jmethodID> compiled;
    {
        std::lock_guard lock(compiledLock);
        compiled = compiledMethods;
    }
    RetransformMatching(env, [&](jclass clazz, jint, std::string_view pool) {
        return filter(clazz, pool) && AnyMethod(clazz, false, [&](jmethodID method) { return compiled.count(method) > 0; });
    });
}

// Natives.deoptimizeReaders
void JNICALL DeoptimizeReaders(JNIEnv *env, jclass, jobjectArray ownersAndNames) {
    std::lock_guard lock(classesLock);
    std::vector<std::string> fields = ToStrings(env, ownersAndNames);
    for (auto &constant : fields) constant = Utf8Constant(constant);
    if (!fields.empty()) {
        DropCompiled(env, [&](jclass, std::string_view pool) {
            for (size_t i = 0; i < fields.size(); i += 2) if (pool.find(fields[i]) != pool.npos && pool.find(fields[i + 1]) != pool.npos) return true;
            return false;
        });
    }

    std::vector<std::string> stale; // code that still treats opened classes as final
    std::vector<jclass> opened;
    for (auto &entry : openedClasses) {
        if (entry.flags) opened.push_back(entry.clazz);
        if (!entry.isStale) continue;
        entry.isStale = false;
        char *signature = nullptr;
        jvmti->GetClassSignature(entry.clazz, &signature, nullptr);
        stale.push_back(std::string(signature + 1, strlen(signature) - 2)); // descriptors count as well
        jvmti->Deallocate(reinterpret_cast<unsigned char *>(signature));
    }
    if (stale.empty()) return;
    DropCompiled(env, [&](jclass clazz, std::string_view pool) { return ContainsAny(pool, stale) && !Contains(env, opened, clazz); });
}
