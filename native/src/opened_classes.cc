module;

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <functional>
#include <mutex>
#include <string>
#include <string_view>
#include <tuple>
#include <utility>
#include <vector>
#include <jni.h>
#include <jvmti.h>

module modinjector.opened_classes;

import modinjector.class_file;
import modinjector.environment;
import modinjector.hotspot;
import modinjector.platform;

std::recursive_mutex classesLock;
std::vector<OpenedClass> openedClasses;

void SetOpened(JNIEnv *env, OpenedClass &opened, bool open) {
    static const int64_t flags = VmField("Method", "_access_flags");
    if (opened.flags) {
        if (open) *opened.flags &= ~0x10;
        else *opened.flags |= 0x10;
        opened.isStale = true; // JIT could see the flag, see DeoptimizeReaders
    }
    if (opened.permitted) {
        if (open) opened.permittedValue = Read<char *>(opened.permitted);
        Write(opened.permitted, open ? nullptr : opened.permittedValue);
    }
    for (auto &[constructor, original] : opened.constructors) {
        char *method = MethodAddress(env, opened.clazz, constructor);
        if (method) Write<uint16_t>(method + flags, open ? (original & ~0x2) | 0x1 : original);
    }
}

static OpenedClass &OpenedOf(JNIEnv *env, jclass clazz) {
    for (auto &opened : openedClasses) if (env->IsSameObject(opened.clazz, clazz)) return opened;
    openedClasses.push_back({(jclass) env->NewGlobalRef(clazz)});
    return openedClasses.back();
}

// HotSpot does not export the field, so it is found by its content
static char *PermittedSubclasses(char *klass, jclass clazz, const std::vector<std::string> &permitted) {
    jint constants, size;
    unsigned char *pool = nullptr;
    if (jvmti->GetConstantPool(clazz, &constants, &size, &pool) != JVMTI_ERROR_NONE) return nullptr;
    auto names = ClassNames(constants, {reinterpret_cast<char *>(pool), (size_t) size});
    char *result = nullptr;
    for (int64_t offset = 0; offset < VmSize("InstanceKlass"); offset += 8) {
        char *array = Read<char *>(klass + offset);
        jint length = 0;
        std::vector<uint16_t> indexes(permitted.size());
        if (!array || (uintptr_t) array % 8 || !ReadSafely(array, &length, 4) || length != (jint) permitted.size() || !ReadSafely(array + 4, indexes.data(), length * 2)) continue;
        bool same = true;
        for (jint i = 0; i < length; i++) same = same && indexes[i] < constants && names[indexes[i]] == permitted[i];
        if (same) result = klass + offset; // the list of nest members may look the same, but it is stored earlier
    }
    jvmti->Deallocate(pool);
    return result;
}

// Natives.openClass
jboolean JNICALL OpenClass(JNIEnv *env, jclass, jclass clazz, jint access, jobjectArray permitted) {
    const int64_t offset = VmField("Klass", "_access_flags");
    char *klass = KlassOf(env, clazz);
    jint status = 0;
    jvmti->GetClassStatus(clazz, &status);
    if (!(status & JVMTI_CLASS_STATUS_PREPARED)) return JNI_FALSE; // vtable has no place for methods of a final class, it must be filled already
    const jint known = 0x7611; // public, final, interface, abstract, synthetic, annotation, enum
    if (offset < 0 || !klass || (Read<uint16_t>(klass + offset) & known) != (access & known)) return JNI_FALSE;
    auto names = ToStrings(env, permitted);
    char *sealed = names.empty() ? nullptr : PermittedSubclasses(klass, clazz, names);
    if (!names.empty() && !sealed) return JNI_FALSE;

    std::lock_guard lock(classesLock);
    OpenedClass &opened = OpenedOf(env, clazz);
    if (access & 0x10) opened.flags = klass + offset;
    opened.permitted = sealed;
    SetOpened(env, opened, true);
    return JNI_TRUE;
}

// UNSIGNED5: up to 5 digits, the last one is below 191
static bool ReadCompressed(const uint8_t *data, int length, int &position, uint32_t &value) {
    value = 0;
    for (int i = 0; i < 5 && position < length; i++) {
        int digit = data[position++] - 1;
        if (digit < 0) return false;
        value += (uint32_t) digit << 6 * i;
        if (digit < 191) return true;
    }
    return false;
}

// Natives.openField: JIT treats some final fields as constants, this makes a field not final like the access widener does.
// New versions of the class get the same change from GameRewriter.rewrite.
jboolean JNICALL OpenField(JNIEnv *env, jclass, jclass clazz, jstring name, jstring desc) {
    static const int64_t stream = VmField("InstanceKlass", "_fieldinfo_stream"), data = VmField("Array<u1>", "_data");
    char *klass = KlassOf(env, clazz), *signature = nullptr;
    if (!klass || stream < 0 || data < 0 || jvmti->GetClassSignature(clazz, &signature, nullptr) != JVMTI_ERROR_NONE) return JNI_FALSE;
    bool isInternal = IsJvmInternal(signature + 1);
    jvmti->Deallocate(reinterpret_cast<unsigned char *>(signature));
    if (isInternal) return JNI_FALSE;

    std::lock_guard lock(classesLock);
    std::vector<std::tuple<std::string, std::string, uint32_t>> expected, found;
    jint count = 0, constants, size;
    jfieldID *ids = nullptr;
    unsigned char *pool = nullptr;
    if (jvmti->GetClassFields(clazz, &count, &ids) != JVMTI_ERROR_NONE || jvmti->GetConstantPool(clazz, &constants, &size, &pool) != JVMTI_ERROR_NONE) return JNI_FALSE;
    for (jint i = 0; i < count; i++) {
        char *fieldName = nullptr, *fieldDesc = nullptr;
        jint modifiers = 0;
        jvmti->GetFieldName(clazz, ids[i], &fieldName, &fieldDesc, nullptr);
        jvmti->GetFieldModifiers(clazz, ids[i], &modifiers);
        expected.emplace_back(fieldName, fieldDesc, modifiers);
        jvmti->Deallocate(reinterpret_cast<unsigned char *>(fieldName));
        jvmti->Deallocate(reinterpret_cast<unsigned char *>(fieldDesc));
    }
    jvmti->Deallocate(reinterpret_cast<unsigned char *>(ids));

    auto strings = ClassNames(constants, {reinterpret_cast<char *>(pool), (size_t) size}, true);
    const std::string targetName = ToString(env, name), targetDesc = ToString(env, desc);
    char *array = Read<char *>(klass + stream);
    auto bytes = reinterpret_cast<uint8_t *>(array + data), target = (uint8_t *) nullptr;
    int length = Read<jint>(array), position = 0;
    uint32_t fields = 0, value = 0;
    bool valid = ReadCompressed(bytes, length, position, fields) && ReadCompressed(bytes, length, position, value) && fields == (uint32_t) count;
    for (uint32_t i = 0; i < fields && valid; i++) {
        uint32_t nameIndex, descIndex, access, flags;
        valid = ReadCompressed(bytes, length, position, nameIndex) && ReadCompressed(bytes, length, position, descIndex)
                && ReadCompressed(bytes, length, position, value) && nameIndex < (uint32_t) constants && descIndex < (uint32_t) constants;
        int start = position;
        valid = valid && ReadCompressed(bytes, length, position, access);
        bool fits = position == start + 1 || bytes[start] - 1 - 191 >= 0x10; // the bit can be taken from the first digit alone
        valid = valid && ReadCompressed(bytes, length, position, flags);
        for (uint32_t optional : {0x1, 0x4, 0x10}) if (valid && flags & optional) valid = ReadCompressed(bytes, length, position, value); // constant, generic signature, @Contended group
        if (!valid) break;
        found.emplace_back(strings[nameIndex], strings[descIndex], access);
        if (fits && access & 0x10 && targetName == strings[nameIndex] && targetDesc == strings[descIndex]) target = bytes + start;
    }
    jvmti->Deallocate(pool);
    std::ranges::sort(expected);
    std::ranges::sort(found);

    if (!valid || !target || expected != found || !IsWritable(target)) return JNI_FALSE;
    *target -= 0x10;
    return JNI_TRUE;
}

// Natives.openConstructor
jboolean JNICALL OpenConstructor(JNIEnv *env, jclass, jclass clazz, jobject constructor) {
    jmethodID id = env->FromReflectedMethod(constructor);
    jint modifiers = 0;
    jvmti->GetMethodModifiers(id, &modifiers);
    char *method = MethodAddress(env, clazz, id);
    const int64_t flags = VmField("Method", "_access_flags");
    if (!method || (Read<uint16_t>(method + flags) & 0xFFF) != (modifiers & 0xFFF)) return JNI_FALSE;

    std::lock_guard lock(classesLock);
    OpenedClass &opened = OpenedOf(env, clazz);
    for (auto &known : opened.constructors) if (known.first == id) return JNI_TRUE;
    opened.constructors.push_back({id, Read<uint16_t>(method + flags)});
    SetOpened(env, opened, true);
    return JNI_TRUE;
}
