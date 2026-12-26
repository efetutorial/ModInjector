module;

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <functional>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_set>
#include <utility>
#include <vector>
#include <jni.h>
#include <jvmti.h>
#include <jvmticmlr.h>

module modinjector.class_hooks;

import modinjector.class_file;
import modinjector.environment;
import modinjector.errors;
import modinjector.handles;
import modinjector.opened_classes;
import modinjector.redefinition;
import modinjector.virtual_methods;

thread_local std::vector<jbyte> *capturedClass = nullptr;
static thread_local bool rewriting = false;
static std::vector<std::string> watchedNames, watchedMentions; // guarded by watchLock; mentions are whole constants or types in descriptors
static std::vector<std::pair<std::string, std::string>> watchedFields;
static std::mutex watchLock; // class loading must not wait for a redefinition
static jclass rewriterClass = nullptr;
static jmethodID rewriteMethod = nullptr;

static bool IsWatched(std::string_view bytes) {
    std::lock_guard lock(watchLock);
    return ContainsAny(bytes, watchedNames) || ContainsAny(bytes, watchedMentions) || std::ranges::any_of(watchedFields, [&](auto &field) {
        return bytes.contains(field.first) && bytes.contains(field.second);
    });
}

// The new version of a class from GameRewriter.rewrite, nullptr when it has nothing to change
static jbyteArray Rewrite(JNIEnv *env, const unsigned char *data, jint len) {
    LocalRef<jbyteArray> bytes(env, env->NewByteArray(len));
    CheckJava(env);
    env->SetByteArrayRegion(bytes, 0, len, reinterpret_cast<const jbyte *>(data));
    jobject result = env->CallStaticObjectMethod(rewriterClass, rewriteMethod, (jbyteArray) bytes);
    CheckJava(env);
    return (jbyteArray) result;
}

static void JNICALL ClassLoadHook(jvmtiEnv *, JNIEnv *env, jclass redefined, jobject, const char *name, jobject, jint len,
                                  const unsigned char *data, jint *newLen, unsigned char **newData) {
    if (capturedClass && redefined) { // an unreadable class makes the JVM give up before it stops the game
        capturedClass->assign(data, data + len);
        Check(jvmti->Allocate(1, newData), "allocate a class");
        **newData = 0;
        *newLen = 1;
        return;
    }
    if (rewriting || !name || IsJvmInternal(name)) return;
    if (!IsWatched({reinterpret_cast<const char *>(data), (size_t) len})) return;

    ScopedValue guard(rewriting, true);
    try {
        LocalRef<jbyteArray> result(env, Rewrite(env, data, len));
        if (!result) return;
        const jsize size = env->GetArrayLength(result);
        Check(jvmti->Allocate(size, newData), "allocate a class");
        env->GetByteArrayRegion(result, 0, size, reinterpret_cast<jbyte *>(*newData));
        *newLen = size;
    } catch (const JavaException &) { // the class stays as it was
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
}

// Methods that are part of any code compiled at the moment
static std::unordered_set<jmethodID> compiledMethods;
static std::mutex compiledLock; // the JVM reports fresh compilations from its own thread

static void JNICALL CompiledMethodHook(jvmtiEnv *, jmethodID method, jint, const void *, jint, const jvmtiAddrLocationMap *, const void *info) {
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
    rewriteMethod = env->GetStaticMethodID(rewriter, "rewrite", "([B)[B");
    CheckJava(env);
    rewriterClass = (jclass) env->NewGlobalRef(rewriter);
    jvmtiEventCallbacks callbacks = {};
    callbacks.ClassFileLoadHook = Guard<ClassLoadHook>::Call;
    callbacks.CompiledMethodLoad = Guard<CompiledMethodHook>::Call;
    callbacks.ClassPrepare = Guard<ClassPrepareHook>::Call;
    Check(jvmti->SetEventCallbacks(&callbacks, sizeof(callbacks)), "set event callbacks");
    Check(jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, nullptr), "watch class loading");
}

// Adds what is not there yet and removes the rest from added
static void AddNew(std::vector<std::string> &known, std::vector<std::string> &added) {
    std::erase_if(added, [&](const std::string &name) { return std::ranges::contains(known, name); });
    known.insert(known.end(), added.begin(), added.end());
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
        AddNew(watchedNames, added);
        AddNew(watchedNames, methodNames);
        AddNew(watchedMentions, addedMentions);
    }
    RetransformMatching(env, [&](jclass clazz, jint constants, std::string_view pool) {
        const std::string name = ClassName(clazz);
        if (IsJvmInternal(name)) return false;
        if (!methodNames.empty() && ContainsAny(pool, methodNames) && IsPatched(env, clazz)) return true; // super calls
        if (ContainsAny(pool, addedMentions)) return true;
        if (!ContainsAny(pool, added)) return false;
        return std::ranges::contains(added, name.substr(0, name.find('$'))) || ChecksType(clazz, constants, pool, added);
    });
}

// Natives.watchField
void JNICALL WatchField(JNIEnv *env, jclass, jstring name, jstring desc) {
    std::pair<std::string, std::string> field = {Utf8Constant(ToString(env, name)), Utf8Constant(ToString(env, desc))};
    std::lock_guard lock(watchLock);
    watchedFields.push_back(field);
}

// Drops compiled code of the classes whose constant pool matches. The caller holds classesLock, so only one thread collects methods.
static void DropCompiled(JNIEnv *env, const std::function<bool(jclass, std::string_view)> &filter) {
    Retransform(env, {rewriterClass}); // any redefinition cancels compilations that are still running
    {
        std::lock_guard lock(compiledLock);
        compiledMethods.clear();
    }
    Check(jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_COMPILED_METHOD_LOAD, nullptr), "watch compiled methods");
    const jvmtiError error = jvmti->GenerateEvents(JVMTI_EVENT_COMPILED_METHOD_LOAD);
    Check(jvmti->SetEventNotificationMode(JVMTI_DISABLE, JVMTI_EVENT_COMPILED_METHOD_LOAD, nullptr), "stop watching compiled methods");
    Check(error, "get compiled methods");
    std::unordered_set<jmethodID> compiled;
    {
        std::lock_guard lock(compiledLock);
        compiled.swap(compiledMethods);
    }
    RetransformMatching(env, [&](jclass clazz, jint, std::string_view pool) {
        return filter(clazz, pool) && AnyMethod(clazz, false, [&](jmethodID method) { return compiled.contains(method); });
    });
}

// Natives.deoptimizeReaders
void JNICALL DeoptimizeReaders(JNIEnv *env, jclass, jobjectArray ownersAndNames) {
    std::lock_guard lock(classesLock);
    std::vector<std::string> fields = ToStrings(env, ownersAndNames);
    for (auto &constant : fields) constant = Utf8Constant(constant);
    if (!fields.empty()) {
        DropCompiled(env, [&](jclass, std::string_view pool) {
            for (size_t i = 0; i + 1 < fields.size(); i += 2) if (pool.contains(fields[i]) && pool.contains(fields[i + 1])) return true;
            return false;
        });
    }

    std::vector<std::string> stale; // code that still treats opened classes as final
    std::vector<jclass> opened;
    for (auto &entry : openedClasses) {
        if (entry.flags) opened.push_back(entry.clazz);
        if (!entry.isStale) continue;
        entry.isStale = false;
        stale.push_back(ClassName(entry.clazz)); // descriptors count as well
    }
    if (stale.empty()) return;
    DropCompiled(env, [&](jclass clazz, std::string_view pool) { return ContainsAny(pool, stale) && !Contains(env, opened, clazz); });
}
