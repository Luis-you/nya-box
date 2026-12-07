#include "ArtElfImage.h"
#include <algorithm>
#include <cstring>
#include <elf.h>
#include <limits>
#include <memory>
#include <span>
extern "C" {
#include "xz.h"
}

namespace {
using Bytes = std::span<const char>;
constexpr size_t kDebugLimit = 64 * 1024 * 1024;

bool range(Bytes bytes, uint64_t offset, uint64_t size) {
    return offset <= bytes.size() && size <= bytes.size() - offset;
}
template<typename T> bool read(Bytes bytes, uint64_t offset, T& value) {
    if (!range(bytes, offset, sizeof(T))) return false;
    std::memcpy(&value, bytes.data() + offset, sizeof(T));
    return true;
}
std::optional<std::string_view> nameAt(Bytes table, uint32_t offset) {
    if (offset >= table.size()) return std::nullopt;
    const char* first = table.data() + offset;
    const char* end = static_cast<const char*>(std::memchr(first, 0, table.size() - offset));
    return end ? std::optional(std::string_view(first, end - first)) : std::nullopt;
}

class ElfView {
    Bytes bytes_;
    Elf64_Ehdr header_{};
    bool valid_ = false;
public:
    explicit ElfView(Bytes bytes) : bytes_(bytes) {
        valid_ = read(bytes_, 0, header_) && !std::memcmp(header_.e_ident, ELFMAG, SELFMAG) &&
            header_.e_ident[EI_CLASS] == ELFCLASS64 && header_.e_ident[EI_DATA] == ELFDATA2LSB &&
            header_.e_ident[EI_VERSION] == EV_CURRENT && header_.e_shentsize == sizeof(Elf64_Shdr) &&
            header_.e_shnum > 0 && range(bytes_, header_.e_shoff, uint64_t(header_.e_shnum) * sizeof(Elf64_Shdr));
    }
    uint16_t machine() const { return valid_ ? header_.e_machine : EM_NONE; }
    std::optional<Elf64_Shdr> section(uint16_t index) const {
        Elf64_Shdr result{};
        if (!valid_ || index >= header_.e_shnum || !read(bytes_, header_.e_shoff + uint64_t(index) * sizeof(result), result) ||
            !range(bytes_, result.sh_offset, result.sh_size)) return std::nullopt;
        return result;
    }
    Bytes contents(const Elf64_Shdr& section) const { return bytes_.subspan(section.sh_offset, section.sh_size); }
    Bytes debugData() const {
        auto names = section(header_.e_shstrndx);
        if (!names || names->sh_type != SHT_STRTAB) return {};
        for (uint16_t i = 0; i < header_.e_shnum; ++i) {
            auto entry = section(i);
            if (!entry) continue;
            auto name = nameAt(contents(*names), entry->sh_name);
            if (name && *name == ".gnu_debugdata" && entry->sh_size <= kDebugLimit) return contents(*entry);
        }
        return {};
    }
    std::optional<uint64_t> find(std::string_view wanted, bool prefix) const {
        if (!valid_) return std::nullopt;
        for (uint16_t i = 0; i < header_.e_shnum; ++i) {
            auto table = section(i);
            if (!table || (table->sh_type != SHT_SYMTAB && table->sh_type != SHT_DYNSYM) ||
                table->sh_entsize != sizeof(Elf64_Sym) || table->sh_size % sizeof(Elf64_Sym) ||
                table->sh_link >= header_.e_shnum) continue;
            auto strings = section(static_cast<uint16_t>(table->sh_link));
            if (!strings || strings->sh_type != SHT_STRTAB) continue;
            const auto symbols = contents(*table);
            for (size_t offset = 0; offset < symbols.size(); offset += sizeof(Elf64_Sym)) {
                Elf64_Sym symbol{};
                if (!read(symbols, offset, symbol) || !symbol.st_value || symbol.st_shndx == SHN_UNDEF) continue;
                auto name = nameAt(contents(*strings), symbol.st_name);
                if (name && (prefix ? name->starts_with(wanted) : *name == wanted)) return symbol.st_value;
            }
        }
        return std::nullopt;
    }
};

std::vector<char> decompress(Bytes compressed) {
    if (compressed.empty()) return {};
    static std::once_flag crc_once;
    std::call_once(crc_once, [] { xz_crc32_init(); xz_crc64_init(); });
    std::unique_ptr<xz_dec, decltype(&xz_dec_end)> decoder(xz_dec_init(XZ_DYNALLOC, kDebugLimit), xz_dec_end);
    if (!decoder) return {};
    std::vector<char> output(64 * 1024);
    xz_buf buffer{};
    buffer.in = reinterpret_cast<const uint8_t*>(compressed.data());
    buffer.in_size = compressed.size();
    for (;;) {
        buffer.out = reinterpret_cast<uint8_t*>(output.data());
        buffer.out_size = output.size();
        const auto previous_in = buffer.in_pos, previous_out = buffer.out_pos;
        const auto status = xz_dec_run(decoder.get(), &buffer);
        if (status == XZ_STREAM_END) {
            // XZ stream padding is zero-filled and a multiple of four bytes.
            const auto trailing = compressed.subspan(buffer.in_pos);
            if (trailing.size() % 4 || !std::all_of(trailing.begin(), trailing.end(), [](char b) { return b == 0; })) return {};
            output.resize(buffer.out_pos);
            return output;
        }
        if (status != XZ_OK || (previous_in == buffer.in_pos && previous_out == buffer.out_pos)) return {};
        if (buffer.out_pos == output.size()) {
            if (output.size() == kDebugLimit) return {};
            output.resize(std::min(kDebugLimit, output.size() * 2));
        }
    }
}
}

std::optional<uint64_t> ArtElfImage::find(std::string_view name, bool prefix) const {
    const ElfView outer(image_);
    if (auto value = outer.find(name, prefix)) return value;
    std::call_once(debug_once_, [&] {
        // Decode the image's own symbol data once. Corrupt/oversized data leaves resolution failed.
        try {
            auto decoded = decompress(outer.debugData());
            if (outer.machine() != EM_NONE && ElfView(decoded).machine() == outer.machine()) debug_ = std::move(decoded);
        } catch (const std::bad_alloc&) {}
    });
    return ElfView(debug_).find(name, prefix);
}
