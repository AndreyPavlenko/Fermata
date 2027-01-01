#pragma once

#include <string>
#include <string_view>
#include <vector>

/** "auto" followed by the sorted codes supported by whisper. */
const std::vector<std::string> &whisperLanguages();

/** ISO 639-1 equivalent of a lowercase three-letter alias, or empty if unknown. */
std::string_view iso639Alias(std::string_view code);

/** Whisper code, "auto", or empty if unsupported. */
std::string toWhisperLang(std::string_view tag);
