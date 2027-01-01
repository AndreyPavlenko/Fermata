#pragma once

#include <filesystem>
#include <string>
#include <string_view>
#include <system_error>

inline std::filesystem::path utf8Path(std::string_view s) { return std::u8string(s.begin(), s.end()); }

inline bool isParakeetModelPath(const std::filesystem::path &path) {
	std::error_code ec;
	return std::filesystem::is_directory(path, ec) && !ec &&
				 std::filesystem::exists(path / "encoder-model.int8.onnx", ec) && !ec;
}
