module;

#include <cstddef>
#include <cstdint>
#include <cstring>
#include <jni.h>
#include <jvmti.h>

module modinjector.hotspot;

import modinjector.environment;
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

char *KlassOf(JNIEnv *env, jclass clazz) {
    static const int64_t offset = VmField("java_lang_Class", "_klass_offset");
    jclass unsafeClass = env->FindClass("jdk/internal/misc/Unsafe");
    if (!unsafeClass || offset < 0) {
        env->ExceptionClear();
        return nullptr;
    }
    jobject unsafe = env->CallStaticObjectMethod(unsafeClass, env->GetStaticMethodID(unsafeClass, "getUnsafe", "()Ljdk/internal/misc/Unsafe;"));
    jlong klass = env->CallLongMethod(unsafe, env->GetMethodID(unsafeClass, "getLong", "(Ljava/lang/Object;J)J"), clazz, (jlong) offset);
    env->DeleteLocalRef(unsafe);
    env->DeleteLocalRef(unsafeClass);
    return reinterpret_cast<char *>(klass);
}

// JVMTI lists methods in the order HotSpot stores them; nullptr when that does not hold
char *MethodAddress(JNIEnv *env, jclass clazz, jmethodID method) {
    static const int64_t methods = VmField("InstanceKlass", "_methods"), data = VmField("Array<Method*>", "_data"), flags = VmField("Method", "_access_flags");
    char *klass = KlassOf(env, clazz);
    if (!klass || methods < 0 || data < 0 || flags < 0) return nullptr;
    char *array = Read<char *>(klass + methods), *result = nullptr;
    jint count = 0;
    jmethodID *ids = nullptr;
    if (jvmti->GetClassMethods(clazz, &count, &ids) != JVMTI_ERROR_NONE) return nullptr;
    bool sameOrder = count == Read<jint>(array);
    for (jint i = 0; i < count && sameOrder; i++) {
        char *address = Read<char *>(array + data + i * sizeof(char *));
        jint modifiers = 0;
        jvmti->GetMethodModifiers(ids[i], &modifiers);
        if (ids[i] == method) result = address;
        else sameOrder = (Read<uint16_t>(address + flags) & JAVA_MODIFIERS) == (modifiers & JAVA_MODIFIERS);
    }
    jvmti->Deallocate(reinterpret_cast<unsigned char *>(ids));
    return sameOrder ? result : nullptr;
}
