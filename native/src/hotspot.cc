module;

#include <cstddef>
#include <cstdint>
#include <cstring>
#include <memory>
#include <jni.h>
#include <jvmti.h>

module modinjector.hotspot;

import modinjector.environment;
import modinjector.handles;
import modinjector.platform;

// Rows of the tables HotSpot exports, the same as VMStructEntry and VMTypeEntry in its vmStructs.hpp. The last row has no type.
struct VmStructEntry {
    const char *type, *field, *fieldType;
    int32_t isStatic;
    uint64_t offset; // of a field that is not static
    const void *address; // of a static field
};

struct VmTypeEntry {
    const char *type, *superclass;
    int32_t isOop, isInteger, isUnsigned;
    uint64_t size;
};

template<typename Entry>
static const Entry *VmTable(const char *name) {
    void *symbol = JvmSymbol(name);
    return symbol ? *static_cast<const Entry *const *>(symbol) : nullptr;
}

static bool SameName(const char *value, const char *name) {
    return value && strcmp(value, name) == 0;
}

// Offset of a field (value of a static int), -1 when this JVM has no such field
int64_t VmField(const char *type, const char *field) {
    for (auto entry = VmTable<VmStructEntry>("gHotSpotVMStructs"); entry && entry->type; entry++) {
        if (!SameName(entry->type, type) || !SameName(entry->field, field)) continue;
        return entry->isStatic ? Read<jint>(static_cast<const char *>(entry->address)) : (int64_t) entry->offset;
    }
    return -1;
}

int64_t VmSize(const char *type) {
    for (auto entry = VmTable<VmTypeEntry>("gHotSpotVMTypes"); entry && entry->type; entry++) {
        if (SameName(entry->type, type)) return (int64_t) entry->size;
    }
    return -1;
}

static jlong ReadLong(JNIEnv *env, jobject object, jlong offset) {
    LocalRef<jclass> unsafeClass(env, env->FindClass("jdk/internal/misc/Unsafe"));
    if (!unsafeClass) return 0;
    jmethodID getUnsafe = env->GetStaticMethodID(unsafeClass, "getUnsafe", "()Ljdk/internal/misc/Unsafe;");
    jmethodID getLong = getUnsafe ? env->GetMethodID(unsafeClass, "getLong", "(Ljava/lang/Object;J)J") : nullptr;
    if (!getLong) return 0;
    LocalRef<jobject> unsafe(env, env->CallStaticObjectMethod(unsafeClass, getUnsafe));
    return unsafe && !env->ExceptionCheck() ? env->CallLongMethod(unsafe, getLong, object, offset) : 0;
}

char *KlassOf(JNIEnv *env, jclass clazz) {
    static const int64_t offset = VmField("java_lang_Class", "_klass_offset");
    if (offset < 0) return nullptr;
    const jlong klass = ReadLong(env, clazz, offset);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    return reinterpret_cast<char *>(klass);
}

// JVMTI lists methods in the order HotSpot stores them; nullptr when that does not hold
char *MethodAddress(JNIEnv *env, jclass clazz, jmethodID method) {
    static const int64_t methods = VmField("InstanceKlass", "_methods"), data = VmField("Array<Method*>", "_data"), flags = VmField("Method", "_access_flags");
    char *klass = KlassOf(env, clazz);
    if (!klass || methods < 0 || data < 0 || flags < 0) return nullptr;

    jint count = 0;
    JvmtiMemory<jmethodID> ids;
    if (jvmti->GetClassMethods(clazz, &count, std::out_ptr(ids)) != JVMTI_ERROR_NONE) return nullptr;
    const char *array = Read<char *>(klass + methods);
    if (count != Read<jint>(array)) return nullptr;

    char *result = nullptr;
    for (jint i = 0; i < count; i++) {
        char *address = Read<char *>(array + data + i * sizeof(char *));
        if (ids[i] == method) {
            result = address;
            continue;
        }
        jint modifiers = 0;
        if (jvmti->GetMethodModifiers(ids[i], &modifiers) != JVMTI_ERROR_NONE) return nullptr;
        if ((Read<uint16_t>(address + flags) & JAVA_MODIFIERS) != (modifiers & JAVA_MODIFIERS)) return nullptr;
    }
    return result;
}
