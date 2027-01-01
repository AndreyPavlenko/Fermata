#include <jni.h>
#include <windows.h>

#include <wincred.h>

#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

namespace {
struct SavedWindowState {
	HWND hwnd = nullptr;
	LONG_PTR style = 0;
	LONG_PTR exStyle = 0;
	WINDOWPLACEMENT placement{};
};

constexpr LONG_PTR kFullscreenStripStyle = WS_OVERLAPPEDWINDOW | WS_MAXIMIZE;
constexpr LONG_PTR kFullscreenStripExStyle =
		WS_EX_DLGMODALFRAME | WS_EX_WINDOWEDGE | WS_EX_CLIENTEDGE | WS_EX_STATICEDGE;

// d3d11videosink binds its D3D11 window once per READY->PAUSED and errors with
// "Output window was closed" if that HWND is destroyed. Each player keeps one persistent
// child HWND, owned by AWT-Windows, reparented between its Canvas peers and the unshown
// parking peer (never re-subclassed by AWT). The parking subclass creates and destroys them
// on the owner thread and stays installed.
constexpr UINT kCreateHostMsg = WM_APP + 0x42;
constexpr UINT kDestroyHostMsg = WM_APP + 0x43;
constexpr wchar_t kHostClass[] = L"FermataVideoHost";
WNDPROC gOrigParkingProc = nullptr; // set once, before the subclass is installed
std::mutex gHostsMutex;							// never held across SendMessageW
std::unordered_map<jlong, HWND> gVideoHosts;

LRESULT CALLBACK videoHostProc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
	if (msg == WM_NCHITTEST) return HTTRANSPARENT;
	return DefWindowProcW(hwnd, msg, wp, lp);
}

LRESULT CALLBACK parkingCreateProc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
	if (msg == kCreateHostMsg)
		return reinterpret_cast<LRESULT>(CreateWindowExW(0, kHostClass, L"", WS_CHILD | WS_CLIPSIBLINGS | WS_CLIPCHILDREN,
																										 0, 0, 1, 1, hwnd, nullptr, GetModuleHandleW(nullptr), nullptr));
	if (msg == kDestroyHostMsg) {
		if (HWND host = reinterpret_cast<HWND>(lp); IsWindow(host)) DestroyWindow(host);
		return 0;
	}
	return CallWindowProcW(gOrigParkingProc, hwnd, msg, wp, lp);
}

// Registers the host class and subclasses parking once; parking lives as long as the process.
bool installParking(HWND parking) {
	static std::once_flag once;
	static bool ok = false;
	std::call_once(once, [parking] {
		WNDCLASSEXW wc{};
		wc.cbSize = sizeof(wc);
		wc.lpfnWndProc = videoHostProc;
		wc.hInstance = GetModuleHandleW(nullptr);
		wc.hbrBackground = static_cast<HBRUSH>(GetStockObject(BLACK_BRUSH));
		wc.lpszClassName = kHostClass;
		if (!RegisterClassExW(&wc) && GetLastError() != ERROR_CLASS_ALREADY_EXISTS) return;
		gOrigParkingProc = reinterpret_cast<WNDPROC>(GetWindowLongPtrW(parking, GWLP_WNDPROC));
		if (!gOrigParkingProc) return;
		SetWindowLongPtrW(parking, GWLP_WNDPROC, reinterpret_cast<LONG_PTR>(parkingCreateProc));
		ok = true;
	});
	return ok;
}

HWND videoHost(jlong playerId) {
	std::lock_guard lock(gHostsMutex);
	const auto it = gVideoHosts.find(playerId);
	return it == gVideoHosts.end() ? nullptr : it->second;
}

HWND ensureVideoHost(jlong playerId, HWND parking) {
	if (HWND host = videoHost(playerId); host && IsWindow(host)) return host;
	if (!parking || !IsWindow(parking) || !installParking(parking)) return nullptr;
	HWND host = reinterpret_cast<HWND>(SendMessageW(parking, kCreateHostMsg, 0, 0));
	if (!host) return nullptr;
	std::lock_guard lock(gHostsMutex);
	gVideoHosts[playerId] = host;
	return host;
}

void fitHostToParent(HWND host, HWND parent, UINT flags) {
	RECT rc{};
	GetClientRect(parent, &rc);
	const int w = rc.right > 0 ? rc.right : 1;
	const int h = rc.bottom > 0 ? rc.bottom : 1;
	SetWindowPos(host, nullptr, 0, 0, w, h, flags);
}

std::wstring target(JNIEnv *env, jstring name) {
	const jchar *n = env->GetStringChars(name, nullptr);
	std::wstring t(reinterpret_cast<const wchar_t *>(n), env->GetStringLength(name));
	env->ReleaseStringChars(name, n);
	return t;
}

void throwError(JNIEnv *env, const char *call, DWORD code) {
	char msg[64];
	snprintf(msg, sizeof(msg), "%s failed: %lu", call, code);
	env->ThrowNew(env->FindClass("java/io/IOException"), msg);
}
} // namespace

extern "C" JNIEXPORT jbyteArray JNICALL Java_me_aap_fermata_NativeKeyring_read(JNIEnv *env, jobject, jstring name) {
	const std::wstring t = target(env, name);
	PCREDENTIALW cred;
	if (!CredReadW(t.c_str(), CRED_TYPE_GENERIC, 0, &cred)) {
		if (const DWORD code = GetLastError(); code != ERROR_NOT_FOUND) throwError(env, "CredReadW", code);
		return nullptr;
	}
	const auto len = static_cast<jsize>(cred->CredentialBlobSize);
	jbyteArray result = env->NewByteArray(len);
	if (result) env->SetByteArrayRegion(result, 0, len, reinterpret_cast<const jbyte *>(cred->CredentialBlob));
	SecureZeroMemory(cred->CredentialBlob, len);
	CredFree(cred);
	return result;
}

extern "C" JNIEXPORT jboolean JNICALL Java_me_aap_fermata_NativeKeyring_write(JNIEnv *env, jobject, jstring name,
																																							jbyteArray value) {
	std::wstring t = target(env, name);
	// Not GetByteArrayElements: its copy would be freed unwiped.
	const jsize len = env->GetArrayLength(value);
	std::vector<BYTE> blob(len);
	env->GetByteArrayRegion(value, 0, len, reinterpret_cast<jbyte *>(blob.data()));
	CREDENTIALW cred{};
	cred.Type = CRED_TYPE_GENERIC;
	cred.TargetName = t.data();
	cred.CredentialBlobSize = static_cast<DWORD>(len);
	cred.CredentialBlob = blob.data();
	cred.Persist = CRED_PERSIST_LOCAL_MACHINE;
	const BOOL ok = CredWriteW(&cred, 0);
	const DWORD code = GetLastError();
	SecureZeroMemory(blob.data(), len);
	if (ok) return JNI_TRUE;
	throwError(env, "CredWriteW", code);
	return JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_me_aap_fermata_player_GstPlayer_00024Companion_nativeKeepScreenOn(JNIEnv *, jobject, jboolean active) {
	static std::mutex mutex;
	static std::condition_variable changed;
	static bool requested = false;
	static bool started = false;
	// shortcut: one persistent worker is required because execution state is per-thread.
	std::lock_guard<std::mutex> lock(mutex);
	requested = active == JNI_TRUE;
	if (!started) {
		started = true;
		std::thread([] {
			std::unique_lock<std::mutex> lock(mutex);
			for (;;) {
				const bool active = requested;
				lock.unlock();
				SetThreadExecutionState(active ? ES_CONTINUOUS | ES_DISPLAY_REQUIRED | ES_SYSTEM_REQUIRED : ES_CONTINUOUS);
				lock.lock();
				changed.wait(lock, [&] { return requested != active; });
			}
		}).detach();
	}
	changed.notify_one();
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_MainKt_setWindowsFullscreen(JNIEnv *, jclass, jlong handle,
																																									jboolean fullscreen) {
	HWND hwnd = reinterpret_cast<HWND>(static_cast<uintptr_t>(handle));
	if (!hwnd) return;
	if (HWND root = GetAncestor(hwnd, GA_ROOT)) hwnd = root;
	if (!IsWindow(hwnd)) return;

	static SavedWindowState saved;
	if (fullscreen == JNI_TRUE) {
		if (saved.hwnd == hwnd) return;
		WINDOWPLACEMENT wp{};
		wp.length = sizeof(wp);
		MONITORINFO mi{};
		mi.cbSize = sizeof(mi);
		if (!GetWindowPlacement(hwnd, &wp) || !GetMonitorInfoW(MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST), &mi))
			return;
		const LONG_PTR style = GetWindowLongPtrW(hwnd, GWL_STYLE);
		const LONG_PTR exStyle = GetWindowLongPtrW(hwnd, GWL_EXSTYLE);
		saved = {hwnd, style, exStyle, wp};
		SetWindowLongPtrW(hwnd, GWL_STYLE, style & ~kFullscreenStripStyle);
		SetWindowLongPtrW(hwnd, GWL_EXSTYLE, exStyle & ~kFullscreenStripExStyle);
		SetWindowPos(hwnd, HWND_TOP, mi.rcMonitor.left, mi.rcMonitor.top, mi.rcMonitor.right - mi.rcMonitor.left,
								 mi.rcMonitor.bottom - mi.rcMonitor.top, SWP_NOOWNERZORDER | SWP_FRAMECHANGED);
	} else {
		if (saved.hwnd != hwnd) return;
		WINDOWPLACEMENT wp = saved.placement;
		const LONG_PTR style = saved.style & ~(WS_MAXIMIZE | WS_MINIMIZE);
		const LONG_PTR exStyle = saved.exStyle;
		saved = {};
		SetWindowLongPtrW(hwnd, GWL_STYLE, style);
		SetWindowLongPtrW(hwnd, GWL_EXSTYLE, exStyle);
		if (wp.showCmd == SW_SHOWMINIMIZED || wp.showCmd == SW_MINIMIZE) wp.showCmd = SW_SHOWNORMAL;
		SetWindowPlacement(hwnd, &wp);
		SetWindowPos(hwnd, nullptr, 0, 0, 0, 0,
								 SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOOWNERZORDER | SWP_FRAMECHANGED);
	}
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_MainKt_setRegistryValue(JNIEnv *env, jclass, jstring key,
																																							jstring name, jstring value) {
	const std::wstring v = target(env, value);
	const LSTATUS code = RegSetKeyValueW(HKEY_CURRENT_USER, target(env, key).c_str(), target(env, name).c_str(), REG_SZ,
																			 v.c_str(), static_cast<DWORD>((v.size() + 1) * sizeof(wchar_t)));
	if (code != ERROR_SUCCESS) throwError(env, "RegSetKeyValueW", code);
}

extern "C" JNIEXPORT jlong JNICALL Java_me_aap_fermata_player_NativeWindowHandle_attachHostNative(JNIEnv *, jobject,
																																																	jlong playerId,
																																																	jlong parentHandle,
																																																	jlong parkingHandle) {
	HWND parent = reinterpret_cast<HWND>(static_cast<uintptr_t>(parentHandle));
	HWND parking = reinterpret_cast<HWND>(static_cast<uintptr_t>(parkingHandle));
	if (!parent || !IsWindow(parent)) return 0;
	HWND host = ensureVideoHost(playerId, parking);
	if (!host) return 0;
	SetParent(host, parent);
	fitHostToParent(host, parent, SWP_NOZORDER | SWP_NOACTIVATE | SWP_SHOWWINDOW);
	return static_cast<jlong>(reinterpret_cast<uintptr_t>(host));
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_NativeWindowHandle_resizeHostNative(JNIEnv *, jobject,
																																																 jlong playerId,
																																																 jlong parentHandle) {
	HWND parent = reinterpret_cast<HWND>(static_cast<uintptr_t>(parentHandle));
	HWND host = videoHost(playerId);
	if (!host || !parent || !IsWindow(host) || !IsWindow(parent) || GetParent(host) != parent) return;
	fitHostToParent(host, parent, SWP_NOZORDER | SWP_NOACTIVATE);
}

extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_NativeWindowHandle_detachHostNative(JNIEnv *, jobject,
																																																 jlong playerId,
																																																 jlong parentHandle,
																																																 jlong parkingHandle) {
	HWND parent = reinterpret_cast<HWND>(static_cast<uintptr_t>(parentHandle));
	HWND parking = reinterpret_cast<HWND>(static_cast<uintptr_t>(parkingHandle));
	HWND host = videoHost(playerId);
	if (!host || !IsWindow(host) || GetParent(host) != parent) return;
	ShowWindow(host, SW_HIDE);
	if (parking && IsWindow(parking)) SetParent(host, parking);
}

// The player's pipeline is in NULL: nothing renders into its host any more.
extern "C" JNIEXPORT void JNICALL Java_me_aap_fermata_player_NativeWindowHandle_destroyHostNative(JNIEnv *, jobject,
																																																	jlong playerId,
																																																	jlong parkingHandle) {
	HWND host;
	{
		std::lock_guard lock(gHostsMutex);
		const auto it = gVideoHosts.find(playerId);
		if (it == gVideoHosts.end()) return;
		host = it->second;
		gVideoHosts.erase(it);
	}
	HWND parking = reinterpret_cast<HWND>(static_cast<uintptr_t>(parkingHandle));
	// DestroyWindow works only on the owner thread; posted, so the player lane never waits on AWT-Windows.
	if (IsWindow(host) && parking && IsWindow(parking))
		PostMessageW(parking, kDestroyHostMsg, 0, reinterpret_cast<LPARAM>(host));
}
