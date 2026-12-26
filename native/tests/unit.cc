#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <optional>
#include <vector>
#include <classfile_constants.h>

import modinjector.field_stream;

static int failures = 0;

#define CHECK(condition) \
    if (!(condition)) { \
        failures++; \
        fprintf(stderr, "%s:%d: %s\n", __FILE__, __LINE__, #condition); \
    }

using Bytes = std::vector<uint8_t>;

// The same as UNSIGNED5::write_uint in HotSpot
static void Append(Bytes &bytes, uint32_t value) {
    constexpr uint32_t limit = 191, radix = 64;
    for (int i = 0; i < 4 && value >= limit; i++) {
        value -= limit;
        bytes.push_back(1 + limit + value % radix);
        value /= radix;
    }
    bytes.push_back(1 + value);
}

static Bytes Stream(std::initializer_list<uint32_t> numbers) {
    Bytes bytes;
    for (uint32_t number : numbers) Append(bytes, number);
    return bytes;
}

static void TestNumbers() {
    for (uint32_t value : {0u, 1u, 190u, 191u, 254u, 255u, 12415u, 0x4019u, 1000000u, 0x7FFFFFFFu, 0xFFFFFFFFu}) {
        const Bytes bytes = Stream({value});
        size_t position = 0;
        CHECK(ReadUnsigned5(bytes, position) == value);
        CHECK(position == bytes.size());
    }

    size_t position = 0;
    CHECK(!ReadUnsigned5(Bytes{}, position));
    CHECK(!ReadUnsigned5(Bytes{0}, position)); // a zero byte is the end of the stream
    position = 0;
    CHECK(!ReadUnsigned5(Bytes{255}, position)); // the number goes on, the data does not
}

static void TestFields() {
    // two fields: a plain one, and one with all optional parts (flags 0x1 | 0x4 | 0x10)
    const Bytes bytes = Stream({2, 0, /**/ 5, 6, 12, JVM_ACC_PRIVATE, 0, /**/ 300, 7, 16, JVM_ACC_FINAL, 0x15, 40, 41, 42});
    const auto fields = ReadFieldStream(bytes);
    CHECK(fields && fields->size() == 2);
    if (!fields || fields->size() != 2) return;
    CHECK((*fields)[0].nameIndex == 5 && (*fields)[0].descIndex == 6 && (*fields)[0].access == JVM_ACC_PRIVATE);
    CHECK((*fields)[1].nameIndex == 300 && (*fields)[1].descIndex == 7 && (*fields)[1].access == JVM_ACC_FINAL);

    for (size_t size = 0; size < bytes.size(); size++) CHECK(!ReadFieldStream(Bytes(bytes.begin(), bytes.begin() + size)));
    CHECK(ReadFieldStream(Stream({0, 0}))->empty());
    CHECK(!ReadFieldStream(Stream({0xFFFFFFFF, 0}))); // a wrong count must not allocate memory for that many fields
}

// Clearing the bit in one byte must give the same number without the bit and leave the other fields alone
static void TestClearFinal() {
    int cleared = 0;
    for (uint32_t access = 0; access <= 0xFFFF; access++) {
        Bytes bytes = Stream({2, 0, 1, 2, 3, access, 0, 4, 5, 6, 7, 0});
        const StreamField field = (*ReadFieldStream(bytes))[0];
        const bool possible = CanClearFinal(bytes, field);
        if (!(access & JVM_ACC_FINAL)) CHECK(!possible);
        if (access & JVM_ACC_FINAL && access < 191) CHECK(possible);
        if (!possible) continue;
        cleared++;
        bytes[field.accessPosition] -= JVM_ACC_FINAL;
        const auto changed = ReadFieldStream(bytes);
        CHECK(changed && (*changed)[0].access == (access & ~JVM_ACC_FINAL) && (*changed)[1].access == 7);
    }
    CHECK(cleared > 0);
}

int main() {
    TestNumbers();
    TestFields();
    TestClearFinal();
    if (failures == 0) puts("All unit tests passed");
    return failures == 0 ? 0 : 1;
}
