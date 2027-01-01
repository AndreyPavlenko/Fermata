#include "Runtime.h"
#include "fs/GstFs.h"

#include <cstdlib>
#include <mutex>
#include <string>
#include <string_view>
#include <thread>
#ifdef __ANDROID__
#include <sched.h>
#endif

// Sets the platform environment (plugin paths, registry, logging, ...) and calls gst_init().
// Implemented in AndroidJni.cpp and DesktopJni.cpp.
extern "C" void fermata_platform_init_gstreamer();

// Logged via GStreamer's own debug system (GST_INFO/GST_WARNING/GST_ERROR),
// forwarded to the Fermata log by Log.cpp. The platform hook sets the default GST_DEBUG levels.
GST_DEBUG_CATEGORY(fermata_player_debug);
#define GST_CAT_DEFAULT fermata_player_debug

namespace fermata::runtime {
namespace {
// Never freed: detached release threads may still unregister while static destructors run.
PlayerRegistry &players = *new PlayerRegistry;
} // namespace

bool isVideoDecoder(GstElementFactory *factory) {
	const char *klass = factory ? gst_element_factory_get_metadata(factory, GST_ELEMENT_METADATA_KLASS) : nullptr;
	return klass && g_strrstr(klass, "Codec/Decoder/Video");
}

void init() {
	static std::once_flag once;
	std::call_once(once, [] {
		fermata_platform_init_gstreamer();
		fs::registerElements();
		GST_DEBUG_CATEGORY_INIT(fermata_player_debug, "fermata-player", 0, "Fermata GStreamer player wrapper");
		// Immutable hardware decoder rank policy, applied before any consumer creates a pipeline.
		const char *disable = std::getenv("FERMATA_DISABLE_HW_DECODE");
		const bool noHw = disable && std::string_view(disable) == "1";
		const char *hw = std::getenv("FERMATA_HW_DECODER");
		std::string node;
		guint64 vendor = 0; // PCI vendor of node
		guint64 nodeVram = 0;
		if (!hw && !noHw) {
			if (GDir *dir = g_dir_open("/sys/class/drm", 0, nullptr)) {
				while (const char *entry = g_dir_read_name(dir)) {
					if (!g_str_has_prefix(entry, "renderD")) continue;
					const std::string path = std::string("/sys/class/drm/") + entry + "/device/";
					gchar *id = nullptr;
					gchar *boot = nullptr;
					gchar *vram = nullptr;
					g_file_get_contents((path + "vendor").c_str(), &id, nullptr, nullptr);
					g_file_get_contents((path + "boot_vga").c_str(), &boot, nullptr, nullptr);
					g_file_get_contents((path + "mem_info_vram_total").c_str(), &vram, nullptr, nullptr);
					// strtoull stops at the trailing '\n' of sysfs values.
					const guint64 pciVendor = id ? g_ascii_strtoull(id, nullptr, 0) : 0;
					const guint64 vramSize = vram ? g_ascii_strtoull(vram, nullptr, 0) : 0;
					const bool discrete =
							pciVendor && (pciVendor == 0x10de || vramSize > 0 || (pciVendor == 0x8086 && boot && boot[0] == '0'));
					// amdgpu APUs report their carve-out as VRAM too; the larger one is the dGPU.
					if (discrete && (node.empty() || (pciVendor == 0x10de && vendor != 0x10de) ||
													 (vendor == 0x8086 && pciVendor != 0x8086) || (pciVendor == vendor && vramSize > nodeVram))) {
						node = entry;
						vendor = pciVendor;
						nodeVram = vramSize;
					}
					g_free(id);
					g_free(boot);
					g_free(vram);
				}
				g_dir_close(dir);
			}
		}
		const bool nvidia = vendor == 0x10de;
		const std::string vaNodePrefix = "va" + node;
		GList *features = gst_registry_get_feature_list(gst_registry_get(), GST_TYPE_ELEMENT_FACTORY);
		bool nvAvailable = false;
		bool vaNodeAvailable = false;
		for (GList *l = features; l; l = l->next) {
			auto *factory = GST_ELEMENT_FACTORY(l->data);
			auto *feature = GST_PLUGIN_FEATURE(factory);
			const char *plugin = gst_plugin_feature_get_plugin_name(feature);
			if (!plugin || !isVideoDecoder(factory)) continue;
			if (g_str_equal(plugin, "nvcodec")) nvAvailable = true;
			if (!node.empty() && g_str_equal(plugin, "va") &&
					g_str_has_prefix(gst_plugin_feature_get_name(feature), vaNodePrefix.c_str()))
				vaNodeAvailable = true;
		}
		if (!hw && nvidia && !nvAvailable)
			GST_WARNING("nvcodec video decoders not registered (plugin or CUDA "
									"unavailable); falling back to VA");
		if (!hw && !nvidia && !node.empty() && !vaNodeAvailable)
			GST_WARNING("VA decoders for %s not registered; using default VA node", node.c_str());
		if (hw && std::string_view(hw) != "nv" && std::string_view(hw) != "va")
			GST_WARNING("FERMATA_HW_DECODER=%s unknown (expected nv or va); "
									"using va",
									hw);
		const std::string_view preference = hw											? (std::string_view(hw) == "nv" ? "nv" : "va")
																				: nvidia && nvAvailable ? "nv"
																																: "va";
		const bool selectedNode = !hw && !node.empty() && !nvidia && vaNodeAvailable;
		GST_INFO("decoder preference=%.*s render-node=%s vendor=0x%04" G_GINT64_MODIFIER "x hw-disabled=%s",
						 static_cast<int>(preference.size()), preference.data(), node.empty() ? "default" : node.c_str(), vendor,
						 noHw ? "yes" : "no");
		for (GList *l = features; l; l = l->next) {
			auto *factory = GST_ELEMENT_FACTORY(l->data);
			const char *plugin = gst_plugin_feature_get_plugin_name(GST_PLUGIN_FEATURE(factory));
			if (!plugin || !isVideoDecoder(factory)) continue;
			auto *feature = GST_PLUGIN_FEATURE(factory);
			const char *name = gst_plugin_feature_get_name(feature);
			const bool va = g_str_equal(plugin, "va");
			const bool nv = g_str_equal(plugin, "nvcodec");
			const bool vaapi = g_str_equal(plugin, "vaapi");
			const bool d3d11 = g_str_equal(plugin, "d3d11");
			if (noHw && (nv || vaapi || va || d3d11)) {
				gst_plugin_feature_set_rank(feature, GST_RANK_NONE);
			} else if (!noHw && (va || nv || vaapi || d3d11)) {
				// Legacy vaapi stays below va: equal ranks fall back to name order,
				// where vaapi sorts first. Windows has no va, so d3d11 takes its place
				// in the default preference.
				const bool selected =
						(preference == "nv" && nv) ||
						(preference != "nv" && (d3d11 || (va && (!selectedNode || g_str_has_prefix(name, vaNodePrefix.c_str())))));
				gst_plugin_feature_set_rank(feature, selected ? GST_RANK_PRIMARY + 10
																						 : vaapi	? GST_RANK_PRIMARY + 1
																											: GST_RANK_PRIMARY + 5);
			}
			if (nv || va || vaapi || d3d11)
				GST_INFO("decoder rank: %s (%s)=%d", name, plugin, gst_plugin_feature_get_rank(feature));
		}
		gst_plugin_feature_list_free(features);
	});
}

void resetThreadScheduling() {
#ifdef __ANDROID__
	if (sched_getscheduler(0) != SCHED_OTHER) {
		sched_param param{};
		sched_setscheduler(0, SCHED_OTHER, &param);
	}
#endif
}

// __linux__ includes Android. Windows uses d3d11videosink, which needs no GL display.
#ifdef __linux__
// A non-foreign GstGLDisplayEGL calls eglTerminate() on the process-wide default EGLDisplay when
// finalized, destroying GL objects of every other pipeline (e.g. a thumbnail pipeline teardown
// aborted playback in gst_gl_shader_attach). So all pipelines share one display that is never freed.
GstGLDisplay *sharedGlDisplay() {
	static GstGLDisplay *const display = [] {
#ifdef __ANDROID__
		// gst_gl_display_new spawns a GThread; on Android the UI thread may run under SCHED_RR/SCHED_FIFO
		// where GLib's pthread_create fails with EPERM and aborts. Create it from a SCHED_OTHER thread.
		if (sched_getscheduler(0) != SCHED_OTHER) {
			GstGLDisplay *d = nullptr;
			std::thread([&] {
				resetThreadScheduling();
				d = gst_gl_display_new();
			}).join();
			return d;
		}
#endif
		return gst_gl_display_new();
	}();
	return display;
}

void shareGlDisplay(GstElement *pipeline) {
	static GstContext *const ctx = [] {
		GstContext *c = gst_context_new(GST_GL_DISPLAY_CONTEXT_TYPE, TRUE);
		gst_context_set_gl_display(c, sharedGlDisplay());
		return c;
	}();
	gst_element_set_context(pipeline, ctx);
}
#else
GstGLDisplay *sharedGlDisplay() { return nullptr; }

void shareGlDisplay(GstElement *) {}
#endif

uint64_t registerPlayer(PlayerHandle handle) {
	static std::once_flag monitor;
	std::call_once(monitor, [] {
		// Process lifetime, like the registry it scans.
		std::thread([] {
			resetThreadScheduling();
			using namespace std::chrono_literals;
			for (;;) {
				std::this_thread::sleep_for(1s);
				players.checkStalls(steadyNs(), std::chrono::nanoseconds(5s).count());
			}
		}).detach();
	});
	return players.add(std::move(handle));
}

void unregisterPlayer(uint64_t id) { players.remove(id); }

bool shutdownAllPlayers(int64_t timeoutMs) { return players.shutdownAll(std::chrono::milliseconds(timeoutMs)); }

} // namespace fermata::runtime
