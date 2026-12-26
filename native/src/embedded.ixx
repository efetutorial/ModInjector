module;

#include <cstddef>
#include <span>

export module modinjector.embedded;

// Files packed by Pack.java, which generates the implementation of this module
export {
    struct Embedded {
        const unsigned long long *data;
        size_t size;
    };

    extern const std::span<const Embedded> embeddedClasses;
    extern const Embedded embeddedMod;
}
