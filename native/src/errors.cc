module;

#include <cstdio>
#include <memory>
#include <stdexcept>
#include <string>
#include <jni.h>
#include <jvmti.h>

module modinjector.errors;

import modinjector.environment;
import modinjector.handles;

std::string ErrorName(jvmtiError error) {
    JvmtiMemory<char> name;
    if (jvmti->GetErrorName(error, std::out_ptr(name)) != JVMTI_ERROR_NONE) return std::to_string(error);
    return name.get();
}

void Check(jvmtiError error, const char *action) {
    if (error != JVMTI_ERROR_NONE) throw std::runtime_error(std::string("Can't ") + action + ": " + ErrorName(error));
}

void CheckJava(JNIEnv *env) {
    if (env->ExceptionCheck()) throw JavaException();
}

void ThrowInJava(JNIEnv *env, const char *message) {
    if (env->ExceptionCheck()) return;
    LocalRef<jclass> type(env, env->FindClass("java/lang/IllegalStateException"));
    if (type) env->ThrowNew(type, message);
}

void LogError(const char *message) {
    fprintf(stderr, "[Injector] %s\n", message);
}
