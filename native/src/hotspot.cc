module;

#include <cstddef>
#include <cstdint>
#include <cstring>
#include <jni.h>
#include <jvmti.h>

module modinjector.hotspot;

import modinjector.environment;
import modinjector.platform;

static const char *VmTable(const char *name) {
    void *symbol = JvmSymbol(name);
    return symbol ? Read<const char *>(static_cast<const char *>(symbol)) : nullptr;
}

static bool SameName(const char *entry, const char *name) {
    const char *value = Read<const char *>(entry);
    return value && strcmp(value, name) == 0;
}

// Offset of a field (value of a static int), -1 when this JVM has no such field
int64_t VmField(const char *type, const char *field) {
    const char *entry = VmTable("gHotSpotVMStructs");
    for (; entry && Read<const char *>(entry); entry += 48) {
        if (!SameName(entry, type) || !SameName(entry + 8, field)) continue;
        return Read<jint>(entry + 24) ? Read<jint>(Read<const char *>(entry + 40)) : Read<int64_t>(entry + 32);
    }
    return -1;
}

int64_t VmSize(const char *type) {
    const char *entry = VmTable("gHotSpotVMTypes");
    for (; entry && Read<const char *>(entry); entry += 40) {
        if (SameName(entry, type)) return Read<int64_t>(entry + 32);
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
        char *address = Read<char *>(array + data + i * 8);
        jint modifiers = 0;
        jvmti->GetMethodModifiers(ids[i], &modifiers);
        if (ids[i] == method) result = address;
        else sameOrder = (Read<uint16_t>(address + flags) & 0xFFF) == (modifiers & 0xFFF);
    }
    jvmti->Deallocate(reinterpret_cast<unsigned char *>(ids));
    return sameOrder ? result : nullptr;
}
