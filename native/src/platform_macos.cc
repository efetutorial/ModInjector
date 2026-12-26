module;

#include <cstddef>
#include <cstdint>
#include <string_view>
#include <dlfcn.h>
#include <jni.h>
#include <mach-o/dyld.h>
#include <mach/mach.h>
#include <mach/mach_vm.h>

module modinjector.platform;

// macOS finds a loaded library only by its full path, which depends on the launcher
static void *FindJvm() {
    for (uint32_t i = 0; i < _dyld_image_count(); i++) {
        const char *path = _dyld_get_image_name(i);
        if (path && std::string_view(path).ends_with("/libjvm.dylib")) return dlopen(path, RTLD_LAZY | RTLD_NOLOAD);
    }
    return nullptr;
}

void *JvmSymbol(const char *name) {
    static void *jvm = FindJvm();
    return dlsym(jvm ? jvm : RTLD_DEFAULT, name);
}

bool ReadSafely(const char *address, void *result, size_t size) {
    mach_vm_size_t read = 0;
    const auto source = reinterpret_cast<mach_vm_address_t>(address), target = reinterpret_cast<mach_vm_address_t>(result);
    return mach_vm_read_overwrite(mach_task_self(), source, size, target, &read) == KERN_SUCCESS && read == size;
}

bool IsWritable(const void *address) {
    const auto target = reinterpret_cast<mach_vm_address_t>(address);
    mach_vm_address_t start = target; // becomes the start of the region with the address, or of the next one
    mach_vm_size_t size = 0;
    vm_region_basic_info_data_64_t info = {};
    mach_msg_type_number_t count = VM_REGION_BASIC_INFO_COUNT_64;
    mach_port_t object = MACH_PORT_NULL; // not used by the kernel anymore
    const auto result = mach_vm_region(mach_task_self(), &start, &size, VM_REGION_BASIC_INFO_64,
                                       reinterpret_cast<vm_region_info_t>(&info), &count, &object);
    return result == KERN_SUCCESS && start <= target && (info.protection & VM_PROT_WRITE);
}
