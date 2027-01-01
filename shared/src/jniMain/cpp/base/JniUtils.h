#pragma once

#include <exception>
#include <functional>
#include <string>
#include <string_view>
#include <type_traits>
#include <utility>
#include <vector>

#include <glib.h>
#include <jni.h>

namespace jni {
// GetStringUTFChars gives modified UTF-8 (surrogate pairs for non-BMP characters), so convert from UTF-16.
inline std::string toStdString(JNIEnv *env, jstring value) {
	if (!value) return {};
	const jchar *chars = env->GetStringChars(value, nullptr);
	if (!chars) return {};
	const jsize length = env->GetStringLength(value);
	const auto convert = [length](const jchar *s) {
		return g_utf16_to_utf8(reinterpret_cast<const gunichar2 *>(s), length, nullptr, nullptr, nullptr);
	};
	gchar *utf8 = convert(chars);
	if (!utf8) {
		// Unpaired surrogates fail the conversion: replace them with U+FFFD.
		std::u16string fixed(chars, chars + length);
		for (jsize i = 0; i < length; ++i) {
			if ((fixed[i] & 0xFC00) == 0xD800 && i + 1 < length && (fixed[i + 1] & 0xFC00) == 0xDC00) ++i;
			else if ((fixed[i] & 0xF800) == 0xD800) fixed[i] = 0xFFFD;
		}
		utf8 = convert(reinterpret_cast<const jchar *>(fixed.data()));
	}
	env->ReleaseStringChars(value, chars);
	std::string result(utf8 ? utf8 : "");
	g_free(utf8);
	return result;
}

inline std::vector<std::string> strings(JNIEnv *env, jobjectArray a) {
	std::vector<std::string> v(env->GetArrayLength(a));
	for (jsize i = 0; i < static_cast<jsize>(v.size()); ++i) {
		// NOLINTNEXTLINE(cppcoreguidelines-pro-type-static-cast-downcast)
		auto s = static_cast<jstring>(env->GetObjectArrayElement(a, i));
		v[i] = toStdString(env, s);
		env->DeleteLocalRef(s);
	}
	return v;
}

inline bool check(JNIEnv *env) { return env && env->ExceptionCheck(); }

// NewStringUTF takes modified UTF-8: it rejects non-BMP characters and invalid sequences.
inline jstring toJString(JNIEnv *env, std::string_view text) {
	gchar *valid = g_utf8_make_valid(text.data(), static_cast<gssize>(text.size()));
	glong length = 0;
	gunichar2 *chars = g_utf8_to_utf16(valid, -1, nullptr, &length, nullptr);
	g_free(valid);
	jstring result = chars ? env->NewString(reinterpret_cast<const jchar *>(chars), static_cast<jsize>(length)) : nullptr;
	g_free(chars);
	return result;
}

template <typename Fn, typename OnError>
auto boundary(Fn &&fn, OnError &&onError) noexcept -> std::invoke_result_t<Fn> {
	using Result = std::invoke_result_t<Fn>;
	auto report = [&](const char *message) noexcept {
		try {
			onError(message);
		} catch (...) {}
	};
	try {
		if constexpr (std::is_void_v<Result>) {
			std::forward<Fn>(fn)();
		} else {
			return std::forward<Fn>(fn)();
		}
	} catch (const std::exception &e) {
		report(e.what());
	} catch (...) {
		report("unknown native exception");
	}
	if constexpr (!std::is_void_v<Result>) return Result{};
}

// boundary() reporting failures as a RuntimeException.
template <typename Fn> auto guard(JNIEnv *env, Fn &&fn) {
	return boundary(std::forward<Fn>(fn), [env](const char *message) {
		if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/RuntimeException"), message);
	});
}
} // namespace jni
