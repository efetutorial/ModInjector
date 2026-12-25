module;

#include <cstddef>
#include <cstdint>
#include <functional>
#include <mutex>
#include <string_view>
#include <utility>
#include <vector>
#include <jni.h>
#include <jvmti.h>

module modinjector.injector;

import modinjector.class_hooks;
import modinjector.embedded;
import modinjector.environment;
import modinjector.fields;
import modinjector.opened_classes;
import modinjector.platform;
import modinjector.redefinition;
import modinjector.virtual_methods;

static jbyteArray ToByteArray(const Embedded &file) {
    jbyteArray array = env->NewByteArray((jsize) file.size);
    env->SetByteArrayRegion(array, 0, (jsize) file.size, reinterpret_cast<const jbyte *>(file.data));
    return array;
}

static void CheckException(const char *message) {
    if (!env->ExceptionCheck()) return;
    env->ExceptionDescribe();
    env->ExceptionClear();
    Fail(message);
}

static void DefineClasses() {
    jmethodID defineClass = env->GetMethodID(env->GetObjectClass(knotClassLoader), "defineClass", "(Ljava/lang/String;[BII)Ljava/lang/Class;");
    for (const Embedded &file : embeddedClasses) {
        jbyteArray bytes = ToByteArray(file);
        env->DeleteLocalRef(env->CallObjectMethod(knotClassLoader, defineClass, nullptr, bytes, 0, (jint) file.size));
        env->DeleteLocalRef(bytes);
        CheckException("Failed to define classes of the injector");
    }
}

static void RegisterNatives() {
    JNINativeMethod natives[] = {
        {(char *) "redefineClasses", (char *) "([Ljava/lang/Class;[[B)[Ljava/lang/String;", (void *) RedefineClasses},
        {(char *) "loadedBytes", (char *) "(Ljava/lang/Class;)[B", (void *) ClassBytes},
        {(char *) "setField", (char *) "(Ljava/lang/reflect/Field;Ljava/lang/Object;Ljava/lang/Object;)V", (void *) SetField},
        {(char *) "deoptimizeReaders", (char *) "([Ljava/lang/String;)V", (void *) DeoptimizeReaders},
        {(char *) "trustedLookup", (char *) "()Ljava/lang/invoke/MethodHandles$Lookup;", (void *) TrustedLookup},
        {(char *) "openClass", (char *) "(Ljava/lang/Class;I[Ljava/lang/String;)Z", (void *) OpenClass},
        {(char *) "openField", (char *) "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;)Z", (void *) OpenField},
        {(char *) "openConstructor", (char *) "(Ljava/lang/Class;Ljava/lang/reflect/Constructor;)Z", (void *) OpenConstructor},
        {(char *) "patchVirtual", (char *) "(Ljava/lang/Class;Ljava/lang/Class;Ljava/lang/reflect/Method;Ljava/lang/Class;Ljava/lang/reflect/Method;)Z", (void *) PatchVirtual},
        {(char *) "watchClasses", (char *) "([Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)V", (void *) WatchClasses},
        {(char *) "watchField", (char *) "(Ljava/lang/String;Ljava/lang/String;)V", (void *) WatchField},
    };
    if (env->RegisterNatives(LoadClass("modinjector.Natives"), natives, sizeof(natives) / sizeof(natives[0])) != JNI_OK) Fail("Failed to register natives");
}

void RunInjector() {
    ConnectToJvm();
    jclass injector = LoadClass("modinjector.Injector");
    const bool isFirst = injector == nullptr;
    if (isFirst) {
        EnableJvmti();
        DefineClasses();
        RegisterNatives();
        EnableHooks(LoadClass("modinjector.GameRewriter"));
        injector = LoadClass("modinjector.Injector");
    }

    jmethodID load = env->GetStaticMethodID(injector, "load", "([B)V");
    CheckException("Another version of the injector is already loaded, restart the game");
    env->CallStaticVoidMethod(injector, load, ToByteArray(embeddedMod));
    CheckException("Failed to load the mod");

    NotifyLoaded();
    jvm->DetachCurrentThread();
    if (!isFirst) ExitLibraryThread(); // the first library stays loaded: the mods keep calling its natives
}
