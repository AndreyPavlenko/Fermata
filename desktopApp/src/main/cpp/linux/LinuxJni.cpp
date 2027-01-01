#include <dbus/dbus.h>
#include <dlfcn.h>
#include <glib-object.h>
#include <jni.h>

#include <cstring>
#include <iterator>
#include <mutex>
#include <sys/resource.h>

extern "C" void fermata_lower_worker_priority() { setpriority(PRIO_PROCESS, 0, 5); }

namespace {
// ABI copy of libsecret's secret-schema.h: libsecret is optional, so it is loaded at runtime.
struct SecretSchemaAttribute {
	const gchar *name;
	gint type; // SecretSchemaAttributeType, SECRET_SCHEMA_ATTRIBUTE_STRING = 0
};

struct SecretSchema {
	const gchar *name;
	gint flags; // SecretSchemaFlags
	SecretSchemaAttribute attributes[32];
	gint reserved;
	gpointer reserved1, reserved2, reserved3, reserved4, reserved5, reserved6, reserved7;
};

constexpr gint SECRET_SEARCH_ALL = 1 << 1;
constexpr const char *ATTR = "name";
const SecretSchema schema{"me.aap.fermata.Secret", 0, {{ATTR, 0}}};

// gpointer: the GCancellable, always null.
struct Secret {
	gboolean (*store)(const SecretSchema *, const gchar *, const gchar *, const gchar *, gpointer, GError **, ...);
	gchar *(*lookup)(const SecretSchema *, gpointer, GError **, ...);
	void (*free)(gchar *);
	GList *(*search)(const SecretSchema *, gint, gpointer, GError **, ...); // libsecret >= 0.19
};

const Secret *secret() {
	static const Secret *s = []() -> const Secret * {
		void *lib = dlopen("libsecret-1.so.0", RTLD_NOW | RTLD_LOCAL);
		if (!lib) return nullptr;
		static Secret f;
		f.store = reinterpret_cast<decltype(f.store)>(dlsym(lib, "secret_password_store_sync"));
		f.lookup = reinterpret_cast<decltype(f.lookup)>(dlsym(lib, "secret_password_lookup_sync"));
		f.free = reinterpret_cast<decltype(f.free)>(dlsym(lib, "secret_password_free"));
		f.search = reinterpret_cast<decltype(f.search)>(dlsym(lib, "secret_password_search_sync"));
		return f.store && f.lookup && f.free ? &f : nullptr;
	}();
	return s;
}

void throwError(JNIEnv *env, GError *err) {
	env->ThrowNew(env->FindClass("java/io/IOException"), err->message);
	g_error_free(err);
}
} // namespace

extern "C" JNIEXPORT jbyteArray JNICALL Java_me_aap_fermata_NativeKeyring_read(JNIEnv *env, jobject, jstring name) {
	const Secret *s = secret();
	if (!s) {
		env->ThrowNew(env->FindClass("java/io/IOException"), "libsecret is unavailable");
		return nullptr;
	}
	const char *n = env->GetStringUTFChars(name, nullptr);
	if (!n) return nullptr;
	GError *err = nullptr;
	gchar *value = s->lookup(&schema, nullptr, &err, ATTR, n, nullptr);
	if (!value && !err) {
		// Lookup yields nothing without an error when an unlock prompt is dismissed: don't report a locked item as absent.
		if (!s->search) {
			err = g_error_new_literal(G_FILE_ERROR, G_FILE_ERROR_NOSYS,
																"libsecret < 0.19 cannot tell a locked keyring item from an absent one");
		} else if (GList *items = s->search(&schema, SECRET_SEARCH_ALL, nullptr, &err, ATTR, n, nullptr)) {
			g_list_free_full(items, g_object_unref);
			err = g_error_new_literal(G_FILE_ERROR, G_FILE_ERROR_ACCES, "The keyring item is locked");
		}
	}
	env->ReleaseStringUTFChars(name, n);
	if (err) {
		throwError(env, err);
		return nullptr;
	}
	if (!value) return nullptr;
	gsize len;
	guchar *bytes = g_base64_decode(value, &len);
	s->free(value);
	jbyteArray result = env->NewByteArray(static_cast<jsize>(len));
	if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(len), reinterpret_cast<const jbyte *>(bytes));
	explicit_bzero(bytes, len);
	g_free(bytes);
	return result;
}

extern "C" JNIEXPORT jboolean JNICALL Java_me_aap_fermata_NativeKeyring_write(JNIEnv *env, jobject, jstring name,
																																							jbyteArray value) {
	const Secret *s = secret();
	if (!s) return JNI_FALSE;
	const char *n = env->GetStringUTFChars(name, nullptr);
	if (!n) return JNI_FALSE;
	// Not GetByteArrayElements: its copy would be freed unwiped.
	const jsize len = env->GetArrayLength(value);
	auto *bytes = static_cast<guchar *>(g_malloc(len));
	env->GetByteArrayRegion(value, 0, len, reinterpret_cast<jbyte *>(bytes));
	gchar *text = g_base64_encode(bytes, len);
	explicit_bzero(bytes, len);
	g_free(bytes);
	GError *err = nullptr;
	s->store(&schema, nullptr, "Fermata secrets key", text, nullptr, &err, ATTR, n, nullptr);
	env->ReleaseStringUTFChars(name, n);
	explicit_bzero(text, strlen(text));
	g_free(text);
	if (!err) return JNI_TRUE;
	throwError(env, err);
	return JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_me_aap_fermata_player_GstPlayer_00024Companion_nativeKeepScreenOn(JNIEnv *, jobject, jboolean active) {
	static std::mutex mutex;
	static DBusConnection *connection = nullptr;
	static dbus_uint32_t cookie = 0;
	std::lock_guard<std::mutex> lock(mutex);
	if ((active && cookie) || (!active && !cookie)) return;
	if (!connection) {
		DBusError error;
		dbus_error_init(&error);
		connection = dbus_bus_get(DBUS_BUS_SESSION, &error);
		dbus_error_free(&error);
		if (!connection) return;
	}

	constexpr const char *reason = "Playing video";
	constexpr const char *services[] = {
			"org.freedesktop.ScreenSaver",
			"org.freedesktop.PowerManagement.Inhibit",
	};
	constexpr const char *paths[] = {
			"/org/freedesktop/ScreenSaver",
			"/org/freedesktop/PowerManagement/Inhibit",
	};
	static size_t service = 0; // The one that granted the cookie.
	if (active) {
		for (size_t i = 0; i < std::size(services); ++i) {
			DBusMessage *message = dbus_message_new_method_call(services[i], paths[i], services[i], "Inhibit");
			if (!message) continue;
			const char *application = "Fermata";
			if (!dbus_message_append_args(message, DBUS_TYPE_STRING, &application, DBUS_TYPE_STRING, &reason,
																		DBUS_TYPE_INVALID)) {
				dbus_message_unref(message);
				continue;
			}
			DBusError error;
			dbus_error_init(&error);
			DBusMessage *reply = dbus_connection_send_with_reply_and_block(connection, message, 1000, &error);
			dbus_message_unref(message);
			if (reply && dbus_message_get_args(reply, &error, DBUS_TYPE_UINT32, &cookie, DBUS_TYPE_INVALID)) {
				dbus_message_unref(reply);
				dbus_error_free(&error);
				service = i;
				return;
			}
			if (reply) dbus_message_unref(reply);
			dbus_error_free(&error);
		}
		return;
	}

	DBusMessage *message =
			dbus_message_new_method_call(services[service], paths[service], services[service], "UnInhibit");
	if (!message) return;
	dbus_uint32_t currentCookie = cookie;
	if (dbus_message_append_args(message, DBUS_TYPE_UINT32, &currentCookie, DBUS_TYPE_INVALID)) {
		dbus_connection_send(connection, message, nullptr);
		dbus_connection_flush(connection);
		cookie = 0;
	}
	dbus_message_unref(message);
}
