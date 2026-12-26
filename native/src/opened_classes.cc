module;

#include <algorithm>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <memory>
#include <mutex>
#include <optional>
#include <span>
#include <string>
#include <string_view>
#include <tuple>
#include <utility>
#include <vector>
#include <classfile_constants.h>
#include <jni.h>
#include <jvmti.h>

module modinjector.opened_classes;

import modinjector.class_file;
import modinjector.environment;
import modinjector.errors;
import modinjector.field_stream;
import modinjector.handles;
import modinjector.hotspot;
import modinjector.platform;

std::recursive_mutex classesLock;
std::deque<OpenedClass> openedClasses;

void SetOpened(JNIEnv *env, OpenedClass &opened, bool open) {
    static const int64_t flags = VmField("Method", "_access_flags");
    if (opened.flags) {
        std::atomic_ref lowByte(*opened.flags); // the JVM may change other flags at the same time
        if (open) lowByte.fetch_and(static_cast<char>(~JVM_ACC_FINAL));
        else lowByte.fetch_or(JVM_ACC_FINAL);
        opened.isStale = true; // JIT could see the flag, see DeoptimizeReaders
    }
    if (opened.permitted) {
        char *current = Read<char *>(opened.permitted);
        if (open && current) opened.permittedValue = current; // it is empty when the class is open already
        Write<char *>(opened.permitted, open ? nullptr : opened.permittedValue);
    }
    for (auto &[constructor, original] : opened.constructors) {
        char *method = MethodAddress(env, opened.clazz, constructor);
        if (method) Write<uint16_t>(method + flags, open ? (original & ~JVM_ACC_PRIVATE) | JVM_ACC_PUBLIC : original);
    }
}

static OpenedClass &OpenedOf(JNIEnv *env, jclass clazz) {
    for (auto &opened : openedClasses) if (env->IsSameObject(opened.clazz, clazz)) return opened;
    openedClasses.push_back({(jclass) env->NewGlobalRef(clazz)});
    return openedClasses.back();
}

// Is there an Array<u2> of constant pool indexes that mean these names. The address may be anything.
static bool IsArrayOf(const char *array, const std::vector<std::string> &expected, const std::vector<std::string_view> &names) {
    if (!array || reinterpret_cast<uintptr_t>(array) % alignof(char *) != 0) return false;
    jint length = 0;
    if (!ReadSafely(array, &length, sizeof(length)) || length != static_cast<jint>(expected.size())) return false;
    std::vector<uint16_t> indexes(expected.size());
    if (!ReadSafely(array + sizeof(length), indexes.data(), indexes.size() * sizeof(uint16_t))) return false;
    return std::ranges::equal(indexes, expected, [&](uint16_t index, const std::string &name) {
        return index < names.size() && names[index] == name;
    });
}

// HotSpot does not export the field, so it is found by its content
static char *PermittedSubclasses(char *klass, jclass clazz, const std::vector<std::string> &permitted) {
    const auto pool = ReadConstantPool(clazz);
    if (!pool) return nullptr;
    const auto names = ClassNames(pool->count, pool->View());
    char *result = nullptr;
    for (int64_t offset = 0; offset < VmSize("InstanceKlass"); offset += sizeof(char *)) {
        // the list of nest members may look the same, but it is stored earlier, so the last match is the right one
        if (IsArrayOf(Read<char *>(klass + offset), permitted, names)) result = klass + offset;
    }
    return result;
}

static bool IsPrepared(jclass clazz) {
    jint status = 0;
    Check(jvmti->GetClassStatus(clazz, &status), "get the status of a class");
    return status & JVMTI_CLASS_STATUS_PREPARED;
}

// Natives.openClass
jboolean JNICALL OpenClass(JNIEnv *env, jclass, jclass clazz, jint access, jobjectArray permitted) {
    static const int64_t offset = VmField("Klass", "_access_flags");
    if (!IsPrepared(clazz)) return JNI_FALSE; // vtable has no place for methods of a final class, it must be filled already

    const auto names = ToStrings(env, permitted);
    std::lock_guard lock(classesLock);
    char *klass = KlassOf(env, clazz);
    if (offset < 0 || !klass) return JNI_FALSE;
    const jint known = JVM_ACC_PUBLIC | JVM_ACC_FINAL | JVM_ACC_INTERFACE | JVM_ACC_ABSTRACT | JVM_ACC_SYNTHETIC | JVM_ACC_ANNOTATION | JVM_ACC_ENUM;
    if ((Read<uint16_t>(klass + offset) & known) != (access & known)) return JNI_FALSE;
    char *sealed = names.empty() ? nullptr : PermittedSubclasses(klass, clazz, names);
    if (!names.empty() && !sealed) return JNI_FALSE;

    OpenedClass &opened = OpenedOf(env, clazz);
    if (access & JVM_ACC_FINAL) opened.flags = klass + offset;
    if (sealed) opened.permitted = sealed;
    SetOpened(env, opened, true);
    return JNI_TRUE;
}

using FieldInfo = std::tuple<std::string, std::string, uint32_t>; // name, descriptor, access

static std::vector<FieldInfo> DeclaredFields(jclass clazz) {
    jint count = 0;
    JvmtiMemory<jfieldID> ids;
    Check(jvmti->GetClassFields(clazz, &count, std::out_ptr(ids)), "get fields of a class");
    std::vector<FieldInfo> fields;
    for (jint i = 0; i < count; i++) {
        JvmtiMemory<char> name, desc;
        jint modifiers = 0;
        Check(jvmti->GetFieldName(clazz, ids[i], std::out_ptr(name), std::out_ptr(desc), nullptr), "get the name of a field");
        Check(jvmti->GetFieldModifiers(clazz, ids[i], &modifiers), "get modifiers of a field");
        fields.emplace_back(name.get(), desc.get(), modifiers);
    }
    return fields;
}

// The same fields by names. Nothing when an index is wrong, which means that the stream has another format.
static std::optional<std::vector<FieldInfo>> Resolve(const std::vector<StreamField> &fields, const std::vector<std::string_view> &strings) {
    std::vector<FieldInfo> result;
    for (const StreamField &field : fields) {
        if (field.nameIndex >= strings.size() || field.descIndex >= strings.size()) return std::nullopt;
        result.emplace_back(strings[field.nameIndex], strings[field.descIndex], field.access);
    }
    return result;
}

static std::span<uint8_t> FieldStream(JNIEnv *env, jclass clazz) {
    static const int64_t stream = VmField("InstanceKlass", "_fieldinfo_stream"), data = VmField("Array<u1>", "_data");
    char *klass = KlassOf(env, clazz);
    if (!klass || stream < 0 || data < 0) return {};
    char *array = Read<char *>(klass + stream);
    if (!array) return {};
    return {reinterpret_cast<uint8_t *>(array + data), static_cast<size_t>(Read<jint>(array))};
}

// Natives.openField: JIT treats some final fields as constants, this makes a field not final like the access widener does.
// New versions of the class get the same change from GameRewriter.rewrite.
jboolean JNICALL OpenField(JNIEnv *env, jclass, jclass clazz, jstring name, jstring desc) {
    if (!IsPrepared(clazz) || IsJvmInternal(ClassName(clazz))) return JNI_FALSE;
    const std::string targetName = ToString(env, name), targetDesc = ToString(env, desc);

    std::lock_guard lock(classesLock);
    const std::span<uint8_t> stream = FieldStream(env, clazz);
    const auto fields = ReadFieldStream(stream);
    const auto pool = ReadConstantPool(clazz);
    if (!fields || !pool) return JNI_FALSE;

    // The memory is changed only if everything read from it is the same as what JVMTI says
    const auto found = Resolve(*fields, ClassNames(pool->count, pool->View(), true));
    if (!found || !std::ranges::is_permutation(*found, DeclaredFields(clazz))) return JNI_FALSE;

    const auto target = std::ranges::find_if(*found, [&](const FieldInfo &field) {
        return std::get<0>(field) == targetName && std::get<1>(field) == targetDesc;
    });
    if (target == found->end()) return JNI_FALSE;
    const StreamField &field = (*fields)[target - found->begin()];
    uint8_t &access = stream[field.accessPosition];
    if (!CanClearFinal(stream, field) || !IsWritable(&access)) return JNI_FALSE;
    std::atomic_ref(access).fetch_sub(JVM_ACC_FINAL);
    return JNI_TRUE;
}

// Natives.openConstructor
jboolean JNICALL OpenConstructor(JNIEnv *env, jclass, jclass clazz, jobject constructor) {
    static const int64_t flags = VmField("Method", "_access_flags");
    jmethodID id = env->FromReflectedMethod(constructor);
    CheckJava(env);

    std::lock_guard lock(classesLock);
    jint modifiers = 0;
    Check(jvmti->GetMethodModifiers(id, &modifiers), "get modifiers of a constructor");
    char *method = MethodAddress(env, clazz, id);
    if (!method || (Read<uint16_t>(method + flags) & JAVA_MODIFIERS) != (modifiers & JAVA_MODIFIERS)) return JNI_FALSE;

    OpenedClass &opened = OpenedOf(env, clazz);
    for (auto &known : opened.constructors) if (known.first == id) return JNI_TRUE;
    opened.constructors.push_back({id, Read<uint16_t>(method + flags)});
    SetOpened(env, opened, true);
    return JNI_TRUE;
}
