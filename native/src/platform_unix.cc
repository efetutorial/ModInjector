module;

#include <cstddef>
#include <cstdio>
#include <jni.h>
#include <pthread.h>

module modinjector.platform;

import modinjector.injector;

// What Linux and macOS have in common, the rest is in platform_linux.cc and platform_macos.cc

// Mixin needs a deep stack. This is the default on Linux, but macOS gives only 512 KB to threads other than the main one.
constexpr size_t STACK_SIZE = 8 * 1024 * 1024;

void ShowMessage(const char *message) {
    fprintf(stderr, "[ModInjector] %s\n", message);
}

void ExitLibraryThread() {
    pthread_exit(nullptr);
}

void NotifyLoaded() {
}

static void *RunInjectorThread(void *) {
    RunInjector();
    return nullptr;
}

__attribute__((constructor)) static void OnLoad() {
    pthread_attr_t attributes;
    pthread_attr_init(&attributes);
    pthread_attr_setstacksize(&attributes, STACK_SIZE);
    pthread_attr_setdetachstate(&attributes, PTHREAD_CREATE_DETACHED);
    pthread_t thread;
    if (pthread_create(&thread, &attributes, &RunInjectorThread, nullptr) != 0) ShowMessage("Failed to start a thread");
    pthread_attr_destroy(&attributes);
}

extern "C" __attribute__((visibility("default"))) jint JNICALL Agent_OnAttach(JavaVM *, char *, void *) {
    return JNI_OK;
}
