module;

#include <cstddef>
#include <cstdint>
#include <optional>
#include <span>
#include <vector>

export module modinjector.field_stream;

// InstanceKlass::_fieldinfo_stream: how HotSpot stores the fields of a class since JDK 21
export {
    struct StreamField {
        uint32_t nameIndex, descIndex; // in the constant pool
        uint32_t access;
        size_t accessPosition; // of the first byte of access in the stream
    };

    // Reads an UNSIGNED5 number and moves the position after it, nothing when the data is not valid
    std::optional<uint32_t> ReadUnsigned5(std::span<const uint8_t> data, size_t &position);

    // Fields declared in the class file, nothing when the stream has an unknown format
    std::optional<std::vector<StreamField>> ReadFieldStream(std::span<const uint8_t> stream);

    // Can a final field become not final by changing one byte, so that other threads never see a half of the change
    bool CanClearFinal(std::span<const uint8_t> stream, const StreamField &field);
}
