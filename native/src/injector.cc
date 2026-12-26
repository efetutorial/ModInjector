module;

#include <cstddef>
#include <cstdint>
#include <functional>
#include <iterator>
#include <mutex>
#include <stdexcept>
#include <string>
#include <string_view>
#include <utility>
#include <vector>
#include <jni.h>
#include <jvmti.h>

module modinjector.injector;

import modinjector.class_hooks;
import modinjector.embedded;
import modinjector.environment;
import modinjector.errors;
import modinjector.fields;
import modinjector.handles;
import modinjector.opened_classes;
import modinjector.platform;
import modinjector.redefinition;
import modinjector.virtual_methods;

static LocalRef<jbyteArray> ToByteArray(const Embedded &file) {
    LocalRef<jbyteArray> array(env, env->NewByteArray((jsize) file.size));
    CheckJava(env);
    env->SetByteArrayRegion(array, 0, (jsize) file.size, reinterpret_cast<const jbyte *>(file.data));
    return array;
}

static void CheckException(const char *message) {
    if (!env->ExceptionCheck()) return;
    env->ExceptionDescribe();
    env->ExceptionClear();
    throw std::runtime_error(message);
}

static void DefineClasses() {
    LocalRef<jclass> loaderClass(env, env->GetObjectClass(knotClassLoader));
    jmethodID defineClass = env->GetMethodID(loaderClass, "defineClass", "(Ljava/lang/String;[BII)Ljava/lang/Class;");
    CheckException("The class loader of Fabric can't define classes");
    for (const Embedded &file : embeddedClasses) {
        LocalRef<jbyteArray> bytes = ToByteArray(file);
        LocalRef<jclass> defined(env, env->CallObjectMethod(knotClassLoader, defineClass, nullptr, (jbyteArray) bytes, 0, (jint) file.size));
        CheckException("Failed to define classes of the injector");
    }
}

static jclass LoadOwnClass(const char *name) {
    jclass result = LoadClass(name);
    if (!result) throw std::runtime_error(std::string("There is no class ") + name);
    return result;
}

static void RegisterNatives() {
    JNINativeMethod natives[] = {
        {(char *) "redefineClasses", (char *) "([Ljava/lang/Class;[[B)[Ljava/lang/String;", (void *) Guard<RedefineClasses>::Call},
        {(char *) "loadedBytes", (char *) "(Ljava/lang/Class;)[B", (void *) Guard<ClassBytes>::Call},
        {(char *) "setField", (char *) "(Ljava/lang/reflect/Field;Ljava/lang/Object;Ljava/lang/Object;)V", (void *) Guard<SetField>::Call},
        {(char *) "deoptimizeReaders", (char *) "([Ljava/lang/String;)V", (void *) Guard<DeoptimizeReaders>::Call},
        {(char *) "trustedLookup", (char *) "()Ljava/lang/invoke/MethodHandles$Lookup;", (void *) Guard<TrustedLookup>::Call},
        {(char *) "openClass", (char *) "(Ljava/lang/Class;I[Ljava/lang/String;)Z", (void *) Guard<OpenClass>::Call},
        {(char *) "openField", (char *) "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;)Z", (void *) Guard<OpenField>::Call},
        {(char *) "openConstructor", (char *) "(Ljava/lang/Class;Ljava/lang/reflect/Constructor;)Z", (void *) Guard<OpenConstructor>::Call},
        {(char *) "patchVirtual", (char *) "(Ljava/lang/Class;Ljava/lang/Class;Ljava/lang/reflect/Method;Ljava/lang/Class;Ljava/lang/reflect/Method;)Z", (void *) Guard<PatchVirtual>::Call},
        {(char *) "watchClasses", (char *) "([Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)V", (void *) Guard<WatchClasses>::Call},
        {(char *) "watchField", (char *) "(Ljava/lang/String;Ljava/lang/String;)V", (void *) Guard<WatchField>::Call},
    };
    if (env->RegisterNatives(LoadOwnClass("modinjector.Natives"), natives, std::size(natives)) != JNI_OK) {
        CheckException("Failed to register natives");
        throw std::runtime_error("Failed to register natives");
    }
}

static bool isInUse = false; // the first library stays loaded: the mods keep calling its natives

static void LoadMod() {
    ConnectToJvm();
    jclass injector = LoadClass("modinjector.Injector");
    if (!injector) {
        EnableJvmti();
        DefineClasses();
        isInUse = true;
        RegisterNatives();
        EnableHooks(LoadOwnClass("modinjector.GameRewriter"));
        injector = LoadOwnClass("modinjector.Injector");
    }

    jmethodID load = env->GetStaticMethodID(injector, "load", "([B)V");
    CheckException("Another version of the injector is already loaded, restart the game");
    env->CallStaticVoidMethod(injector, load, (jbyteArray) ToByteArray(embeddedMod));
    CheckException("Failed to load the mod");
}

static std::string TryLoadMod() {
    try {
        LoadMod();
        return "";
    } catch (const std::exception &error) {
        if (env && env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
        return error.what();
    }
}

void RunInjector() {
    {
        const std::string error = TryLoadMod();
        if (env) jvm->DetachCurrentThread();
        if (error.empty()) NotifyLoaded();
        else ShowMessage(error.c_str());
    }
    if (!isInUse) ExitLibraryThread();
}
