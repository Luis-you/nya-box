#pragma once

#include <cstdint>
#include <mutex>
#include <optional>
#include <string_view>
#include <vector>
#include <utility>

// Symbol values remain relative to the same loaded ART image, including its MiniDebugInfo.
class ArtElfImage {
    std::vector<char> image_;
    mutable std::once_flag debug_once_;
    mutable std::vector<char> debug_;
public:
    explicit ArtElfImage(std::vector<char> image) : image_(std::move(image)) {}
    std::optional<uint64_t> find(std::string_view name, bool prefix) const;
};
