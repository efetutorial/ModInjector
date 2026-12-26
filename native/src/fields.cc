module;

#include <memory>
#include <stdexcept>
#include <jni.h>
#include <jvmti.h>

module modinjector.fields;

import modinjector.environment;
import modinjector.errors;
import modinjector.handles;

namespace {
    struct Target {
        JNIEnv *env;
        jclass owner;
        jfieldID field;
        jobject self; // nullptr for a static field
        jobject value;

        template<typename T>
        void Set(T unboxed, void (JNIEnv::*set)(jobject, jfieldID, T), void (JNIEnv::*setStatic)(jclass, jfieldID, T)) const {
            if (self) (env->*set)(self, field, unboxed);
            else (env->*setStatic)(owner, field, unboxed);
        }

        template<typename T>
        T Unbox(const char *method, const char *desc, T (JNIEnv::*call)(jobject, jmethodID, const jvalue *)) const {
            if (!value) throw std::invalid_argument("A primitive field can't be null");
            LocalRef<jclass> type(env, env->GetObjectClass(value));
            jmethodID id = env->GetMethodID(type, method, desc);
            CheckJava(env);
            T result = (env->*call)(value, id, nullptr);
            CheckJava(env);
            return result;
        }
    };
}

static char FieldType(jclass owner, jfieldID field) {
    JvmtiMemory<char> desc;
    Check(jvmti->GetFieldName(owner, field, nullptr, std::out_ptr(desc), nullptr), "get the type of a field");
    return desc[0];
}

// Natives.setField
void JNICALL SetField(JNIEnv *env, jclass, jobject reflected, jobject self, jobject value) {
    jmethodID getOwner = env->GetMethodID(env->GetObjectClass(reflected), "getDeclaringClass", "()Ljava/lang/Class;");
    CheckJava(env);
    jclass owner = (jclass) env->CallObjectMethod(reflected, getOwner);
    CheckJava(env);
    const auto target = Target{env, owner, env->FromReflectedField(reflected), self, value};
    CheckJava(env);

    switch (FieldType(owner, target.field)) {
        case 'Z': return target.Set(target.Unbox("booleanValue", "()Z", &JNIEnv::CallBooleanMethodA), &JNIEnv::SetBooleanField, &JNIEnv::SetStaticBooleanField);
        case 'B': return target.Set(target.Unbox("byteValue", "()B", &JNIEnv::CallByteMethodA), &JNIEnv::SetByteField, &JNIEnv::SetStaticByteField);
        case 'C': return target.Set(target.Unbox("charValue", "()C", &JNIEnv::CallCharMethodA), &JNIEnv::SetCharField, &JNIEnv::SetStaticCharField);
        case 'S': return target.Set(target.Unbox("shortValue", "()S", &JNIEnv::CallShortMethodA), &JNIEnv::SetShortField, &JNIEnv::SetStaticShortField);
        case 'I': return target.Set(target.Unbox("intValue", "()I", &JNIEnv::CallIntMethodA), &JNIEnv::SetIntField, &JNIEnv::SetStaticIntField);
        case 'J': return target.Set(target.Unbox("longValue", "()J", &JNIEnv::CallLongMethodA), &JNIEnv::SetLongField, &JNIEnv::SetStaticLongField);
        case 'F': return target.Set(target.Unbox("floatValue", "()F", &JNIEnv::CallFloatMethodA), &JNIEnv::SetFloatField, &JNIEnv::SetStaticFloatField);
        case 'D': return target.Set(target.Unbox("doubleValue", "()D", &JNIEnv::CallDoubleMethodA), &JNIEnv::SetDoubleField, &JNIEnv::SetStaticDoubleField);
        default: return target.Set(value, &JNIEnv::SetObjectField, &JNIEnv::SetStaticObjectField);
    }
}

// Natives.trustedLookup
jobject JNICALL TrustedLookup(JNIEnv *env, jclass) {
    jclass lookup = env->FindClass("java/lang/invoke/MethodHandles$Lookup");
    CheckJava(env);
    jfieldID field = env->GetStaticFieldID(lookup, "IMPL_LOOKUP", "Ljava/lang/invoke/MethodHandles$Lookup;");
    CheckJava(env);
    return env->GetStaticObjectField(lookup, field);
}
