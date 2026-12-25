module;

#include <cstddef>
#include <jni.h>
#include <jvmti.h>

module modinjector.fields;

import modinjector.environment;

// Natives.setField
void JNICALL SetField(JNIEnv *env, jclass, jobject reflected, jobject self, jobject value) {
    jfieldID field = env->FromReflectedField(reflected);
    jclass fieldClass = env->GetObjectClass(reflected);
    jclass owner = (jclass) env->CallObjectMethod(reflected, env->GetMethodID(fieldClass, "getDeclaringClass", "()Ljava/lang/Class;"));

    char *signature = nullptr;
    if (jvmti->GetFieldName(owner, field, nullptr, &signature, nullptr) != JVMTI_ERROR_NONE) return;
    char type = signature[0];
    jvmti->Deallocate(reinterpret_cast<unsigned char *>(signature));

#define SET(Type, unboxed) \
    if (self) env->Set##Type##Field(self, field, unboxed); else env->SetStatic##Type##Field(owner, field, unboxed); break
#define UNBOX(Type, name, sig) env->Call##Type##Method(value, env->GetMethodID(env->GetObjectClass(value), name, sig))
    switch (type) {
        case 'Z': SET(Boolean, UNBOX(Boolean, "booleanValue", "()Z"));
        case 'B': SET(Byte, UNBOX(Byte, "byteValue", "()B"));
        case 'C': SET(Char, UNBOX(Char, "charValue", "()C"));
        case 'S': SET(Short, UNBOX(Short, "shortValue", "()S"));
        case 'I': SET(Int, UNBOX(Int, "intValue", "()I"));
        case 'J': SET(Long, UNBOX(Long, "longValue", "()J"));
        case 'F': SET(Float, UNBOX(Float, "floatValue", "()F"));
        case 'D': SET(Double, UNBOX(Double, "doubleValue", "()D"));
        default: SET(Object, value);
    }
#undef SET
#undef UNBOX
}

// Natives.trustedLookup
jobject JNICALL TrustedLookup(JNIEnv *env, jclass) {
    jclass lookup = env->FindClass("java/lang/invoke/MethodHandles$Lookup");
    return env->GetStaticObjectField(lookup, env->GetStaticFieldID(lookup, "IMPL_LOOKUP", "Ljava/lang/invoke/MethodHandles$Lookup;"));
}
