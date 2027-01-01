// JNI bridge of the native file systems (Fs.h) for NativeVfs.kt.

#include <algorithm>
#include <cerrno>
#include <memory>
#include <string>
#include <type_traits>
#include <vector>

#include "Fs.h"
#include "base/JniUtils.h"

namespace fs = fermata::fs;

namespace {
// Upper bound of the native buffer: a JNI call never copies more at once.
constexpr jint kChunk = 1 << 20;

struct Handle {
	std::unique_ptr<fs::File> file;
	std::vector<jbyte> buf;

	jbyte *buffer(jint len) {
		auto n = static_cast<size_t>(std::min(len, kChunk));
		if (buf.size() < n) buf.resize(n);
		return buf.data();
	}
};

Handle &handle(jlong h) { return *reinterpret_cast<Handle *>(h); }

void raise(JNIEnv *env, const char *cls, const char *msg) {
	if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass(cls), msg);
}

// Runs fn, mapping fs::Error to FileNotFoundException, CancellationException or IOException.
template <typename Fn> auto call(JNIEnv *env, Fn &&fn) noexcept -> std::invoke_result_t<Fn> {
	try {
		return fn();
	} catch (const fs::Error &e) {
		raise(env,
					e.code == ENOENT			? "java/io/FileNotFoundException"
					: e.code == ECANCELED ? "java/util/concurrent/CancellationException"
																: "java/io/IOException",
					e.what());
	} catch (const std::exception &e) {
		raise(env, "java/io/IOException", e.what());
	} catch (...) {
		raise(env, "java/io/IOException", "unknown native exception");
	}
	if constexpr (!std::is_void_v<std::invoke_result_t<Fn>>) return {};
}

struct Target {
	fs::FileSystem &fs;
	fs::Uri uri;
};

Target target(JNIEnv *env, jstring uri) {
	auto s = jni::toStdString(env, uri);
	auto *f = fs::find(s);
	if (!f) throw fs::Error(EINVAL, "Unsupported URI: " + s);
	return {*f, fs::Uri::parse(s)};
}

// [size, mtime, dir]
void pack(jlong *a, const fs::Stat &s) {
	a[0] = static_cast<jlong>(s.size);
	a[1] = s.mtime;
	a[2] = s.dir;
}
} // namespace

extern "C" JNIEXPORT jobjectArray JNICALL Java_me_aap_fermata_core_fs_NativeFs_schemes(JNIEnv *env, jobject) {
	return call(env, [&]() -> jobjectArray {
		fs::init();
		auto &all = fs::all();
		auto a = env->NewObjectArray(static_cast<jsize>(all.size()), env->FindClass("java/lang/String"), nullptr);
		for (jsize i = 0; a && i < static_cast<jsize>(all.size()); ++i) {
			auto s = jni::toJString(env, all[i]->scheme());
			if (!s) return nullptr;
			env->SetObjectArrayElement(a, i, s);
			env->DeleteLocalRef(s);
		}
		return a;
	});
}

extern "C" JNIEXPORT jint JNICALL Java_me_aap_fermata_core_fs_NativeFs_auth(JNIEnv *env, jobject, jstring scheme) {
	return call(env, [&]() -> jint {
		fs::init();
		auto s = jni::toStdString(env, scheme);
		for (auto &f : fs::all()) {
			if (f->scheme() == s) return static_cast<jint>(f->auth());
		}
		return 0;
	});
}

extern "C" JNIEXPORT jobjectArray JNICALL Java_me_aap_fermata_core_fs_NativeFs_list(JNIEnv *env, jobject, jstring uri) {
	return call(env, [&]() -> jobjectArray {
		auto t = target(env, uri);
		auto entries = t.fs.list(t.uri);
		auto n = static_cast<jsize>(entries.size());
		std::string names;
		std::vector<jlong> attrs(entries.size() * 3);
		for (jsize i = 0; i < n; ++i) {
			// '/' never occurs in a name; '\0' would be cut by toJString.
			names.append(entries[i].name).push_back('/');
			pack(attrs.data() + i * 3, entries[i].stat);
		}
		auto r = env->NewObjectArray(2, env->FindClass("java/lang/Object"), nullptr);
		auto s = r ? jni::toJString(env, names) : nullptr;
		auto a = s ? env->NewLongArray(n * 3) : nullptr;
		if (!a) return nullptr;
		env->SetLongArrayRegion(a, 0, n * 3, attrs.data());
		env->SetObjectArrayElement(r, 0, s);
		env->SetObjectArrayElement(r, 1, a);
		return r;
	});
}

extern "C" JNIEXPORT jlongArray JNICALL Java_me_aap_fermata_core_fs_NativeFs_stat(JNIEnv *env, jobject, jstring uri) {
	return call(env, [&]() -> jlongArray {
		auto t = target(env, uri);
		auto st = t.fs.stat(t.uri);
		if (!st) return nullptr;
		jlong v[3];
		pack(v, *st);
		auto a = env->NewLongArray(3);
		if (a) env->SetLongArrayRegion(a, 0, 3, v);
		return a;
	});
}

extern "C" JNIEXPORT jboolean JNICALL Java_me_aap_fermata_core_fs_NativeFs_mkdir(JNIEnv *env, jobject, jstring uri) {
	return call(env, [&]() -> jboolean {
		auto t = target(env, uri);
		try {
			t.fs.mkdir(t.uri);
			return JNI_TRUE;
		} catch (const fs::Error &e) {
			if (e.code != EEXIST) throw;
			return JNI_FALSE;
		}
	});
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_core_fs_NativeFs_remove(JNIEnv *env, jobject, jstring uri) {
	call(env, [&] {
		auto t = target(env, uri);
		t.fs.remove(t.uri);
	});
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_core_fs_NativeFs_rename(JNIEnv *env, jobject, jstring from,
																																							jstring to) {
	call(env, [&] {
		auto t = target(env, from);
		t.fs.rename(t.uri, fs::Uri::parse(jni::toStdString(env, to)));
	});
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_core_fs_NativeFs_setCredentials(JNIEnv *env, jobject,
																																											jstring server, jstring user,
																																											jstring password, jstring key,
																																											jstring passphrase) {
	call(env, [&] {
		fs::setCredentials(
				jni::toStdString(env, server),
				user ? std::optional(fs::Credentials{jni::toStdString(env, user), jni::toStdString(env, password),
																						 jni::toStdString(env, key), jni::toStdString(env, passphrase)})
						 : std::nullopt);
	});
}

extern "C" JNIEXPORT jlong JNICALL Java_me_aap_fermata_core_fs_NativeFs_open(JNIEnv *env, jobject, jstring uri,
																																						 jboolean write) {
	return call(env, [&] {
		auto t = target(env, uri);
		return reinterpret_cast<jlong>(new Handle{t.fs.open(t.uri, write ? fs::Mode::Write : fs::Mode::Read), {}});
	});
}

extern "C" JNIEXPORT jint JNICALL Java_me_aap_fermata_core_fs_NativeFs_read(JNIEnv *env, jobject, jlong h, jlong pos,
																																						jbyteArray arr, jint off, jint len) {
	return call(env, [&]() -> jint {
		auto &f = handle(h);
		auto buf = f.buffer(len);
		auto n =
				static_cast<jint>(f.file->read(static_cast<uint64_t>(pos), buf, static_cast<size_t>(std::min(len, kChunk))));
		env->SetByteArrayRegion(arr, off, n, buf);
		return n;
	});
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_core_fs_NativeFs_write(JNIEnv *env, jobject, jlong h, jlong pos,
																																						 jbyteArray arr, jint off, jint len) {
	call(env, [&] {
		auto &f = handle(h);
		auto buf = f.buffer(len);
		for (jint done = 0; done < len;) {
			auto n = std::min(len - done, kChunk);
			env->GetByteArrayRegion(arr, off + done, n, buf);
			if (env->ExceptionCheck()) return;
			f.file->write(static_cast<uint64_t>(pos + done), buf, static_cast<size_t>(n));
			done += n;
		}
	});
}

extern "C" JNIEXPORT jlong JNICALL Java_me_aap_fermata_core_fs_NativeFs_size(JNIEnv *env, jobject, jlong h) {
	return call(env, [&] { return static_cast<jlong>(handle(h).file->size()); });
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_core_fs_NativeFs_cancel(JNIEnv *, jobject, jlong h, jboolean on) {
	handle(h).file->cancel(on);
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_core_fs_NativeFs_close(JNIEnv *env, jobject, jlong h) {
	call(env, [&] { delete &handle(h); });
}
