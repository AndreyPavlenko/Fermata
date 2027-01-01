#include "SubtitleOverlay.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <iterator>
#include <utility>

#include <pango/pangocairo.h>

namespace fermata::subs {

SubtitleOverlay::~SubtitleOverlay() {
	if (composition) gst_video_overlay_composition_unref(composition);
}

void SubtitleOverlay::setTracks(std::shared_ptr<CueStore> s, std::string primary, std::string secondary) {
	std::lock_guard lock(m);
	const bool same = s == store;
	store = std::move(s);
	for (auto [t, key] : {std::pair{&tracks[0], &primary}, std::pair{&tracks[1], &secondary}})
		if (!same || t->key != *key) *t = {std::move(*key)};
	version = UINT64_MAX;
}

void SubtitleOverlay::setScale(int percent) {
	std::lock_guard lock(m);
	if (std::exchange(scale, percent) != percent) redraw = true;
}

void SubtitleOverlay::update(uint64_t tMs) {
	if (const uint64_t v = store ? store->version() : 0; v != version) {
		// Read first: a later append bumps it again.
		version = v;
		const auto byStart = [](const Cue &a, const Cue &b) { return a.startMs < b.startMs; };
		for (Track &t : tracks) {
			if (t.key.empty() || !store) continue;
			CueSlice s = store->readFrom(t.key, t.next, t.generation);
			if (s.generation != t.generation) {
				t.cues.clear();
				t.generation = s.generation;
			}
			// An append log is mostly ordered: sort the new tail and merge it in.
			const auto mid = static_cast<std::ptrdiff_t>(t.cues.size());
			std::move(s.cues.begin(), s.cues.end(), std::back_inserter(t.cues));
			std::sort(t.cues.begin() + mid, t.cues.end(), byStart);
			std::inplace_merge(t.cues.begin(), t.cues.begin() + mid, t.cues.end(), byStart);
			t.next = s.nextIndex;
		}
		until = 0;
	}
	if (tMs >= from && tMs < until) return;
	from = 0;
	until = UINT64_MAX;
	for (size_t i = 0; i < tracks.size(); i++) {
		const auto &cues = tracks[i].cues;
		auto it = std::upper_bound(cues.begin(), cues.end(), tMs, [](uint64_t v, const Cue &c) { return v < c.startMs; });
		if (it != cues.end()) until = std::min(until, it->startMs);
		// shortcut: overlaps spanning over 32 cues are dropped. Use an interval tree if such files appear.
		std::string text;
		for (int n = 0; it != cues.begin() && n < 32; n++) {
			const Cue &c = *--it;
			if (c.endMs > tMs) {
				until = std::min(until, c.endMs);
				text.insert(0, text.empty() ? c.text : c.text + '\n');
			}
			from = std::max(from, c.endMs > tMs ? c.startMs : c.endMs);
		}
		if (text != texts[i]) {
			texts[i] = std::move(text);
			redraw = true;
		}
	}
}

void SubtitleOverlay::connect(GstElement *overlaycomposition) {
	g_signal_connect(overlaycomposition, "caps-changed",
									 G_CALLBACK(+[](GstElement *, GstCaps *caps, guint width, guint height, gpointer data) {
										 auto *self = static_cast<SubtitleOverlay *>(data);
										 std::lock_guard lock(self->m);
										 if (!caps || !gst_video_info_from_caps(&self->video, caps)) gst_video_info_init(&self->video);
										 self->windowWidth = width;
										 self->windowHeight = height;
										 self->redraw = true;
									 }),
									 this);
	g_signal_connect(overlaycomposition, "draw",
									 G_CALLBACK(+[](GstElement *, GstSample *sample, gpointer data) -> GstVideoOverlayComposition * {
										 GstBuffer *buffer = gst_sample_get_buffer(sample);
										 const GstSegment *segment = gst_sample_get_segment(sample);
										 if (!buffer || !segment || segment->format != GST_FORMAT_TIME) return nullptr;
										 const guint64 t = gst_segment_to_stream_time(segment, GST_FORMAT_TIME, GST_BUFFER_PTS(buffer));
										 if (!GST_CLOCK_TIME_IS_VALID(t)) return nullptr;
										 auto *self = static_cast<SubtitleOverlay *>(data);
										 std::lock_guard lock(self->m);
										 self->update(t / GST_MSECOND);
										 if (self->redraw) self->render();
										 return self->composition ? gst_video_overlay_composition_ref(self->composition) : nullptr;
									 }),
									 this);
}

// Matches the Compose overlay (VideoSubtitleOverlay.kt): 4.5 % of the video height, boxes at the bottom of the
// displayed video, drawn at the window resolution so the sink scales nothing.
void SubtitleOverlay::render() {
	redraw = false;
	if (composition) gst_video_overlay_composition_unref(std::exchange(composition, nullptr));
	const int vw = GST_VIDEO_INFO_WIDTH(&video), vh = GST_VIDEO_INFO_HEIGHT(&video);
	if ((texts[0].empty() && texts[1].empty()) || vw <= 0 || vh <= 0) return;
	// The displayed video: its aspect fitted into the window, the frame without one.
	const double aspect = double(vw) * std::max(1, video.par_n) / (double(vh) * std::max(1, video.par_d));
	const double ww = windowWidth && windowHeight ? windowWidth : vw,
							 wh = windowWidth && windowHeight ? windowHeight : vh;
	const double dw = std::min(ww, wh * aspect), dh = std::min(wh, ww / aspect);
	const int padX = 8, padY = 2, spacing = 4;
	const double px = std::max(12.0, dh * 0.045 * scale / 100);

	PangoContext *ctx = pango_font_map_create_context(pango_cairo_font_map_get_default());
	PangoFontDescription *font = pango_font_description_from_string("Sans");
	pango_font_description_set_absolute_size(font, px * PANGO_SCALE);
	struct Block {
		PangoLayout *layout;
		PangoRectangle extent;
		double r, g, b;
	};
	std::vector<Block> blocks;
	int width = 0, height = 0;
	// Secondary (yellow) above primary (white).
	for (const auto &[text, yellow] : {std::pair{&texts[1], true}, std::pair{&texts[0], false}}) {
		if (text->empty()) continue;
		PangoLayout *layout = pango_layout_new(ctx);
		pango_layout_set_font_description(layout, font);
		pango_layout_set_width(layout, std::max(1, static_cast<int>(dw * 0.9) - 2 * padX) * PANGO_SCALE);
		pango_layout_set_wrap(layout, PANGO_WRAP_WORD_CHAR);
		pango_layout_set_alignment(layout, PANGO_ALIGN_CENTER);
		pango_layout_set_text(layout, text->c_str(), -1);
		PangoRectangle extent;
		pango_layout_get_pixel_extents(layout, nullptr, &extent);
		width = std::max(width, extent.width + 2 * padX);
		height += (height ? spacing : 0) + extent.height + 2 * padY;
		blocks.push_back({layout, extent, 1, 1, yellow ? 0. : 1});
	}
	pango_font_description_free(font);
	g_object_unref(ctx);

	const int stride = cairo_format_stride_for_width(CAIRO_FORMAT_ARGB32, width);
	GstBuffer *buffer = gst_buffer_new_allocate(nullptr, gsize(stride) * height, nullptr);
	GstMapInfo map;
	if (buffer && gst_buffer_map(buffer, &map, GST_MAP_WRITE)) {
		std::memset(map.data, 0, map.size);
		cairo_surface_t *surface =
				cairo_image_surface_create_for_data(map.data, CAIRO_FORMAT_ARGB32, width, height, stride);
		cairo_t *cr = cairo_create(surface);
		double y = 0;
		for (const Block &b : blocks) {
			const double w = b.extent.width + 2 * padX, h = b.extent.height + 2 * padY, x = (width - w) / 2, r = 4;
			cairo_new_sub_path(cr);
			cairo_arc(cr, x + w - r, y + r, r, -G_PI / 2, 0);
			cairo_arc(cr, x + w - r, y + h - r, r, 0, G_PI / 2);
			cairo_arc(cr, x + r, y + h - r, r, G_PI / 2, G_PI);
			cairo_arc(cr, x + r, y + r, r, G_PI, 3 * G_PI / 2);
			cairo_close_path(cr);
			cairo_set_source_rgba(cr, 0, 0, 0, 0.6);
			cairo_fill(cr);
			cairo_set_source_rgb(cr, b.r, b.g, b.b);
			cairo_move_to(cr, x + padX - b.extent.x, y + padY - b.extent.y);
			pango_cairo_update_layout(cr, b.layout);
			pango_cairo_show_layout(cr, b.layout);
			y += h + spacing;
		}
		cairo_destroy(cr);
		cairo_surface_destroy(surface);
		gst_buffer_unmap(buffer, &map);
		// Cairo ARGB32 is native-endian premultiplied ARGB: BGRA on little endian, as the composition format.
		const gsize offset[GST_VIDEO_MAX_PLANES] = {0};
		const gint strides[GST_VIDEO_MAX_PLANES] = {stride};
		gst_buffer_add_video_meta_full(buffer, GST_VIDEO_FRAME_FLAG_NONE, GST_VIDEO_OVERLAY_COMPOSITION_FORMAT_RGB, width,
																	 height, 1, offset, strides);
		// Window pixels to video pixels.
		const double sx = vw / dw, sy = vh / dh;
		const int bottom = static_cast<int>(dh * 0.04);
		const auto rw = static_cast<guint>(std::max(1L, std::lround(width * sx)));
		const auto rh = static_cast<guint>(std::max(1L, std::lround(height * sy)));
		const auto rx = static_cast<gint>(std::lround((dw - width) / 2 * sx));
		const auto ry = static_cast<gint>(std::lround((dh - bottom - height) * sy));
		GstVideoOverlayRectangle *rect =
				gst_video_overlay_rectangle_new_raw(buffer, rx, ry, rw, rh, GST_VIDEO_OVERLAY_FORMAT_FLAG_PREMULTIPLIED_ALPHA);
		composition = gst_video_overlay_composition_new(rect);
		gst_video_overlay_rectangle_unref(rect);
	}
	if (buffer) gst_buffer_unref(buffer);
	for (const Block &b : blocks) g_object_unref(b.layout);
}

} // namespace fermata::subs
