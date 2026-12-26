module;

#include <cstddef>
#include <cstdint>
#include <fstream>
#include <sstream>
#include <string>
#include <dlfcn.h>
#include <jni.h>
#include <sys/uio.h>
#include <unistd.h>

module modinjector.platform;

void *JvmSymbol(const char *name) {
    static void *jvm = dlopen("libjvm.so", RTLD_LAZY | RTLD_NOLOAD);
    return dlsym(jvm ? jvm : RTLD_DEFAULT, name);
}

bool ReadSafely(const char *address, void *result, size_t size) {
    iovec local = {result, size}, remote = {const_cast<char *>(address), size};
    return process_vm_readv(getpid(), &local, 1, &remote, 1, 0) == static_cast<ssize_t>(size);
}

bool IsWritable(const void *address) {
    const auto target = reinterpret_cast<uintptr_t>(address);
    std::ifstream maps("/proc/self/maps");
    for (std::string line; std::getline(maps, line);) { // 7f0000000000-7f0000001000 rw-p ...
        uintptr_t start = 0, end = 0;
        char dash = 0;
        std::string access;
        if (!(std::istringstream(line) >> std::hex >> start >> dash >> end >> access)) continue;
        if (target >= start && target < end) return access.contains('w');
    }
    return false;
}
