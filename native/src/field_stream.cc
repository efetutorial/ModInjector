module;

#include <cstddef>
#include <cstdint>
#include <optional>
#include <span>
#include <vector>
#include <classfile_constants.h>

module modinjector.field_stream;

// Optional parts of a field, bits of HotSpot's FieldInfo::FieldFlags
constexpr uint32_t FIELD_INITIALIZED = 0x1; // has a constant value
constexpr uint32_t FIELD_GENERIC = 0x4; // has a generic signature
constexpr uint32_t FIELD_CONTENDED = 0x10; // has a @Contended group

// UNSIGNED5, the compression of the stream: a byte is a digit + 1 (0 is never used), the lowest digit goes first.
// A digit below the limit ends the number, a bigger one means that more digits follow.
constexpr int UNSIGNED5_MAX_DIGITS = 5;
constexpr int UNSIGNED5_DIGIT_BITS = 6;
constexpr int UNSIGNED5_LAST_DIGIT_LIMIT = 191; // 255 possible digits without the 2^6 that continue the number

std::optional<uint32_t> ReadUnsigned5(std::span<const uint8_t> data, size_t &position) {
    uint32_t value = 0;
    for (int i = 0; i < UNSIGNED5_MAX_DIGITS; i++) {
        if (position >= data.size() || data[position] == 0) return std::nullopt;
        const auto digit = static_cast<uint32_t>(data[position++] - 1);
        value += digit << UNSIGNED5_DIGIT_BITS * i;
        if (digit < UNSIGNED5_LAST_DIGIT_LIMIT) return value;
    }
    return value; // the last digit has no limit
}

// name, descriptor, offset, access, flags, then the optional parts
static std::optional<StreamField> ReadField(std::span<const uint8_t> stream, size_t &position) {
    const auto nameIndex = ReadUnsigned5(stream, position);
    const auto descIndex = ReadUnsigned5(stream, position);
    const auto offset = ReadUnsigned5(stream, position);
    const auto accessPosition = position;
    const auto access = ReadUnsigned5(stream, position);
    const auto flags = ReadUnsigned5(stream, position);
    if (!nameIndex || !descIndex || !offset || !access || !flags) return std::nullopt;

    for (uint32_t part : {FIELD_INITIALIZED, FIELD_GENERIC, FIELD_CONTENDED}) {
        if ((*flags & part) && !ReadUnsigned5(stream, position)) return std::nullopt;
    }
    return StreamField{*nameIndex, *descIndex, *access, accessPosition};
}

std::optional<std::vector<StreamField>> ReadFieldStream(std::span<const uint8_t> stream) {
    size_t position = 0;
    const auto declared = ReadUnsigned5(stream, position);
    const auto injected = ReadUnsigned5(stream, position); // fields added by the JVM itself, they go last
    if (!declared || !injected) return std::nullopt;

    std::vector<StreamField> fields;
    for (uint32_t i = 0; i < *declared; i++) {
        const auto field = ReadField(stream, position);
        if (!field) return std::nullopt;
        fields.push_back(*field);
    }
    return fields;
}

bool CanClearFinal(std::span<const uint8_t> stream, const StreamField &field) {
    if (!(field.access & JVM_ACC_FINAL)) return false;
    const auto digit = stream[field.accessPosition] - 1;
    if (digit < UNSIGNED5_LAST_DIGIT_LIMIT) return true; // the whole number is in this byte
    return digit - JVM_ACC_FINAL >= UNSIGNED5_LAST_DIGIT_LIMIT; // otherwise the byte would become the last digit
}
