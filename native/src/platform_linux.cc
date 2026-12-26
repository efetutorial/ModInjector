module;

#include <cinttypes>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <sys/uio.h>
#include <unistd.h>

module modinjector.platform;

import modinjector.injector;

void ShowMessage(const char *message) {
    fprintf(stderr, "[ModInjector] %s\n", message);
}

void ExitLibraryThread() {
    pthread_exit(nullptr);
}

void *JvmSymbol(const char *name) {
    static void *jvm = dlopen("libjvm.so", RTLD_LAZY | RTLD_NOLOAD);
    return dlsym(jvm ? jvm : RTLD_DEFAULT, name);
}

bool ReadSafely(const char *address, void *result, size_t size) {
    iovec local = {result, size}, remote = {const_cast<char *>(address), size};
    return process_vm_readv(getpid(), &local, 1, &remote, 1, 0) == static_cast<ssize_t>(size);
}

bool IsWritable(const void *address) {
    FILE *maps = fopen("/proc/self/maps", "r");
    if (!maps) return false;
    const auto target = reinterpret_cast<uintptr_t>(address);
    char *line = nullptr;
    size_t capacity = 0;
    bool writable = false;
    while (getline(&line, &capacity, maps) > 0) {
        uintptr_t start, end;
        char access[sizeof("rwxp")]; // %4s below reads these 4 characters
        if (sscanf(line, "%" SCNxPTR "-%" SCNxPTR " %4s", &start, &end, access) != 3 || target < start || target >= end) continue;
        writable = access[1] == 'w';
        break;
    }
    free(line);
    fclose(maps);
    return writable;
}

void NotifyLoaded() {
}

static void *RunInjectorThread(void *) {
    RunInjector();
    return nullptr;
}

__attribute__((constructor)) static void OnLoad() {
    pthread_t thread;
    if (pthread_create(&thread, nullptr, &RunInjectorThread, nullptr) == 0) pthread_detach(thread);
}

extern "C" __attribute__((visibility("default"))) jint JNICALL Agent_OnAttach(JavaVM *, char *, void *) {
    return JNI_OK;
}
