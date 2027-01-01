#include "BurnIn.h"

#include <algorithm>
#include <cmath>
#include <mutex>
#include <string>

// The player's category: the downloader may run before the player registers it.
GST_DEBUG_CATEGORY_STATIC(fermata_player_debug);
#define GST_CAT_DEFAULT fermata_player_debug

namespace {

subcues::Format cueFormat(const GstStructure *s) {
	const char *name = gst_structure_get_name(s);
	if (g_str_equal(name, "application/x-ass") || g_str_equal(name, "application/x-ssa")) return subcues::Format::Ass;
	return g_strcmp0(gst_structure_get_string(s, "format"), "pango-markup") == 0 ? subcues::Format::Markup
																																							 : subcues::Format::Plain;
}

void setIfExists(GstElement *e, const char *name, const std::string &value) {
	if (g_object_class_find_property(G_OBJECT_GET_CLASS(e), name))
		gst_util_set_object_arg(G_OBJECT(e), name, value.c_str());
}

// Hardware H.264 encoders first, then by rank; the first reaching READY wins.
// The winning factory is cached: probing hardware encoders is slow and runs
// on the streaming thread.
GstElement *makeH264Encoder() {
	static std::mutex mutex;
	static GstElementFactory *cached = nullptr;
	std::lock_guard lock(mutex);
	if (cached)
		if (GstElement *e = gst_element_factory_create(cached, nullptr)) return e;
	GList *all = gst_element_factory_list_get_elements(GST_ELEMENT_FACTORY_TYPE_VIDEO_ENCODER, GST_RANK_NONE);
	GstCaps *h264 = gst_caps_new_empty_simple("video/x-h264");
	GList *encoders = gst_element_factory_list_filter(all, h264, GST_PAD_SRC, FALSE);
	gst_caps_unref(h264);
	gst_plugin_feature_list_free(all);
	encoders = g_list_sort(encoders, [](gconstpointer a, gconstpointer b) -> gint {
		const auto hw = [](gconstpointer f) {
			const char *klass =
					gst_element_factory_get_metadata(GST_ELEMENT_FACTORY(const_cast<gpointer>(f)), GST_ELEMENT_METADATA_KLASS);
			return klass && g_strrstr(klass, "Hardware") ? 1 : 0;
		};
		if (const int d = hw(b) - hw(a)) return d;
		return gst_plugin_feature_rank_compare_func(a, b);
	});
	GstElement *encoder = nullptr;
	for (GList *l = encoders; l && !encoder; l = l->next) {
		GstElement *e = gst_element_factory_create(GST_ELEMENT_FACTORY(l->data), nullptr);
		if (!e) continue;
		const bool ok = gst_element_set_state(e, GST_STATE_READY) != GST_STATE_CHANGE_FAILURE;
		gst_element_set_state(e, GST_STATE_NULL);
		if (!ok) {
			gst_object_unref(e);
			continue;
		}
		encoder = e;
		if (cached) gst_object_unref(cached);
		cached = GST_ELEMENT_FACTORY(gst_object_ref(l->data));
	}
	gst_plugin_feature_list_free(encoders);
	if (encoder) GST_INFO("cast H.264 encoder: %s", GST_ELEMENT_NAME(encoder));
	return encoder;
}

// Converter chain producing the encoder's memory domain (GPU upload + convert +
// scale), so 4K 10-bit frames are not converted on one CPU thread. Falls back
// to the multithreaded CPU converter; memory is set to the caps feature or null.
// GPU usability is probed once and cached, like the encoder.
std::vector<GstElement *> makeCastConverter(GstElement *encoder, const char *&memory) {
	struct Gpu {
		const char *memory;
		std::vector<const char *> factories;
		int usable = -1;
	};
	static Gpu gpus[] = {{"memory:CUDAMemory", {"cudaupload", "cudaconvertscale"}}, {"memory:VAMemory", {"vapostproc"}}};
	static std::mutex mutex;
	std::lock_guard lock(mutex);
	GstPadTemplate *t = encoder ? gst_element_class_get_pad_template(GST_ELEMENT_GET_CLASS(encoder), "sink") : nullptr;
	GstCaps *caps = t ? gst_pad_template_get_caps(t) : nullptr;
	memory = nullptr;
	for (Gpu &gpu : gpus) {
		if (!caps || gpu.usable == 0) continue;
		bool match = false;
		for (guint i = 0; i < gst_caps_get_size(caps) && !match; ++i)
			match = gst_caps_features_contains(gst_caps_get_features(caps, i), gpu.memory);
		if (!match) continue;
		std::vector<GstElement *> chain;
		chain.reserve(gpu.factories.size());
		for (const char *f : gpu.factories) chain.push_back(gst_element_factory_make(f, nullptr));
		bool ok = std::all_of(chain.begin(), chain.end(), [](GstElement *e) { return e; });
		if (ok && gpu.usable < 0)
			for (GstElement *e : chain) {
				ok = ok && gst_element_set_state(e, GST_STATE_READY) != GST_STATE_CHANGE_FAILURE;
				gst_element_set_state(e, GST_STATE_NULL);
			}
		gpu.usable = ok;
		if (ok) {
			memory = gpu.memory;
			gst_caps_unref(caps);
			GST_INFO("cast converter: %s", gpu.factories.back());
			return chain;
		}
		for (GstElement *e : chain)
			if (e) gst_object_unref(e);
	}
	if (caps) gst_caps_unref(caps);
	GstElement *cpu = gst_element_factory_make("videoconvertscale", nullptr);
	if (cpu) g_object_set(cpu, "n-threads", 0u, nullptr);
	GST_INFO("cast converter: videoconvertscale");
	return {cpu};
}

} // namespace

std::optional<subcues::Cue> padCue(GstPad *pad, GstBuffer *buffer) {
	GstClockTime start = GST_BUFFER_PTS(buffer);
	if (GstEvent *event = gst_pad_get_sticky_event(pad, GST_EVENT_SEGMENT, 0)) {
		const GstSegment *segment = nullptr;
		gst_event_parse_segment(event, &segment);
		start = gst_segment_to_stream_time(segment, GST_FORMAT_TIME, start);
		gst_event_unref(event);
	}
	GstCaps *caps = gst_pad_get_current_caps(pad);
	GstMapInfo map;
	if (!GST_CLOCK_TIME_IS_VALID(start) || !caps || gst_caps_is_empty(caps) ||
			!gst_buffer_map(buffer, &map, GST_MAP_READ)) {
		if (caps) gst_caps_unref(caps);
		return std::nullopt;
	}
	// shortcut: cues without duration last 5s; real end would need the next
	// cue of the same track.
	const GstClockTime duration = GST_BUFFER_DURATION_IS_VALID(buffer) ? GST_BUFFER_DURATION(buffer) : 5 * GST_SECOND;
	subcues::Cue cue{start, start + duration,
									 subcues::normalize({reinterpret_cast<const char *>(map.data), map.size},
																			cueFormat(gst_caps_get_structure(caps, 0)))};
	gst_buffer_unmap(buffer, &map);
	gst_caps_unref(caps);
	return cue;
}

H264Chain makeH264Chain(const GstStructure *s, int maxHeight) {
	[[maybe_unused]] static const bool category = [] {
		GST_DEBUG_CATEGORY_INIT(fermata_player_debug, "fermata-player", 0, "Fermata GStreamer player wrapper");
		return true;
	}();
	int width = 0, height = 0, parN = 1, parD = 1;
	gst_structure_get_int(s, "width", &width);
	gst_structure_get_int(s, "height", &height);
	gst_structure_get_fraction(s, "pixel-aspect-ratio", &parN, &parD);
	const double displayW = static_cast<double>(width) * parN / parD;
	const double scale = std::min({1.0, maxHeight * 16.0 / 9 / displayW, static_cast<double>(maxHeight) / height});
	width = static_cast<int>(std::lround(displayW * scale / 2)) * 2;
	height = static_cast<int>(std::lround(height * scale / 2)) * 2;
	GstElement *encoder = makeH264Encoder();
	const char *memory;
	std::vector<GstElement *> chain = makeCastConverter(encoder, memory);
	GstElement *size = gst_element_factory_make("capsfilter", nullptr);
	// Pinned 4:2:0 formats: otherwise renegotiation may pick RGB mid-stream.
	GstCaps *out = gst_caps_from_string(
			memory ? (std::string("video/x-raw(") + memory + "), format=NV12, pixel-aspect-ratio=1/1").c_str()
						 : "video/x-raw, format={ NV12, I420 }, pixel-aspect-ratio=1/1");
	gst_caps_set_simple(out, "width", G_TYPE_INT, width, "height", G_TYPE_INT, height, nullptr);
	if (size) g_object_set(size, "caps", out, nullptr);
	gst_caps_unref(out);
	int fpsN = 0, fpsD = 0;
	gst_structure_get_fraction(s, "framerate", &fpsN, &fpsD);
	// Rounded up: a GOP just under 2 s makes cmafmux cut 4 s segments, beyond the target duration.
	const std::string gop =
			std::to_string(fpsN > 0 && fpsD > 0 ? std::max(1L, std::lround(std::ceil(2.0 * fpsN / fpsD))) : 60L);
	const guint bitrate = height <= 720 ? 3'000'000 : height <= 1080 ? 6'000'000 : 16'000'000;
	if (encoder) {
		const char *plugin = gst_plugin_feature_get_plugin_name(GST_PLUGIN_FEATURE(gst_element_get_factory(encoder)));
		const bool openh264 = plugin && g_str_equal(plugin, "openh264");
		const bool bps = openh264 || (plugin && g_str_equal(plugin, "androidmedia"));
		const std::string rate = std::to_string(bps ? bitrate : bitrate / 1000);
		setIfExists(encoder, "bitrate", rate);
		setIfExists(encoder, "max-bitrate", rate);
		// ~2 s GOP so cmafmux can cut 2 s segments; scene cut keyframes would shift the cuts.
		setIfExists(encoder, "gop-size", gop);
		setIfExists(encoder, "key-int-max", gop);
		setIfExists(encoder, "i-frame-interval", "2");
		if (plugin && g_str_equal(plugin, "nvcodec")) {
			// Default NVENC VBR has no bitrate ceiling and spikes well above target over WiFi.
			setIfExists(encoder, "rc-mode", "cbr");
			setIfExists(encoder, "vbv-buffer-size", std::to_string(bitrate / 2000));
		} else if (plugin && g_str_equal(plugin, "x264")) {
			// Software encoders must keep up with realtime casting.
			setIfExists(encoder, "speed-preset", "veryfast");
			setIfExists(encoder, "option-string", "scenecut=0");
		} else if (openh264) {
			setIfExists(encoder, "rate-control", "bitrate");
			setIfExists(encoder, "complexity", "low");
			setIfExists(encoder, "scene-change-detection", "false");
		}
		// amcvideoenc emits no DTS, fmp4mux rejects that. No B-frames, so DTS = PTS.
		GstPad *src = gst_element_get_static_pad(encoder, "src");
		gst_pad_add_probe(
				src, GST_PAD_PROBE_TYPE_BUFFER,
				[](GstPad *, GstPadProbeInfo *info, gpointer) {
					GstBuffer *buf = GST_PAD_PROBE_INFO_BUFFER(info);
					if (!GST_BUFFER_DTS_IS_VALID(buf) && GST_BUFFER_PTS_IS_VALID(buf)) {
						buf = gst_buffer_make_writable(buf);
						GST_BUFFER_DTS(buf) = GST_BUFFER_PTS(buf);
						GST_PAD_PROBE_INFO_DATA(info) = buf;
					}
					return GST_PAD_PROBE_OK;
				},
				nullptr, nullptr);
		gst_object_unref(src);
	}
	// Prefer CABAC profiles (NVENC picks baseline alphabetically if unconstrained).
	GstElement *profile = gst_element_factory_make("capsfilter", nullptr);
	if (profile && encoder) {
		GstPadTemplate *t = gst_element_class_get_pad_template(GST_ELEMENT_GET_CLASS(encoder), "src");
		GstCaps *supported = t ? gst_pad_template_get_caps(t) : nullptr;
		for (const char *p : {"video/x-h264, profile=(string)high", "video/x-h264, profile=(string)constrained-high",
													"video/x-h264, profile=(string)main"}) {
			GstCaps *want = gst_caps_from_string(p);
			const bool ok = supported && gst_caps_can_intersect(supported, want);
			if (ok) g_object_set(profile, "caps", want, nullptr);
			gst_caps_unref(want);
			if (ok) break;
		}
		if (supported) gst_caps_unref(supported);
	}
	chain.insert(chain.end(), {size, encoder, profile, gst_element_factory_make("h264parse", nullptr)});
	return {std::move(chain), width, height, bitrate};
}
