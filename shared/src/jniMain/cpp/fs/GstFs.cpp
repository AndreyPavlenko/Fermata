#include "GstFs.h"

#include "Fs.h"

#include <gst/base/gstbasesink.h>
#include <gst/base/gstbasesrc.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <memory>
#include <mutex>
#include <string>
#include <type_traits>
#include <utility>
#include <vector>

namespace fs = fermata::fs;

G_DECLARE_FINAL_TYPE(FermataFsSrc, fermata_fs_src, FERMATA, FS_SRC, GstBaseSrc)
G_DECLARE_FINAL_TYPE(FermataFsSink, fermata_fs_sink, FERMATA, FS_SINK, GstBaseSink)

namespace {

// Demuxers pull small reads and every File::read is a network round trip: reads are served from an LRU of aligned
// blocks. Several blocks keep interleaved streams and the index at the end of the file apart.
constexpr gsize kBlock = 1 << 20;
constexpr gsize kBlocks = 4;
constexpr gsize kFlush = 1 << 20; // sink write buffer

GstStaticPadTemplate kSrcTemplate = GST_STATIC_PAD_TEMPLATE("src", GST_PAD_SRC, GST_PAD_ALWAYS, GST_STATIC_CAPS_ANY);
GstStaticPadTemplate kSinkTemplate = GST_STATIC_PAD_TEMPLATE("sink", GST_PAD_SINK, GST_PAD_ALWAYS, GST_STATIC_CAPS_ANY);

enum { PROP_LOCATION = 1 }; // 0 is reserved by GObject

struct Unref {
	void operator()(GstBuffer *b) const { gst_buffer_unref(b); }
};

using Buf = std::unique_ptr<GstBuffer, Unref>;

// A new buffer mapped for writing; freed unless released.
struct Out {
	GstBuffer *buf;
	GstMapInfo map{};

	explicit Out(gsize size) : buf(gst_buffer_new_allocate(nullptr, size, nullptr)) {
		gst_buffer_map(buf, &map, GST_MAP_WRITE);
	}

	~Out() {
		if (!buf) return;
		gst_buffer_unmap(buf, &map);
		gst_buffer_unref(buf);
	}

	GstBuffer *release(gsize size) {
		gst_buffer_unmap(buf, &map);
		gst_buffer_set_size(buf, static_cast<gssize>(size));
		return std::exchange(buf, nullptr);
	}
};

struct Common {
	std::string uri;								// object lock
	std::shared_ptr<fs::File> file; // written by start/stop under the object lock
};

struct Block {
	guint64 index = 0;
	Buf buf; // fewer than kBlock bytes at EOF
};

struct SrcPriv : Common {
	std::vector<Block> cache; // most recently used first; streaming thread only
};

struct SinkPriv : Common {
	std::vector<guint8> pend;		 // streaming thread only
	guint64 start = 0;					 // file position of pend
	std::atomic<guint64> pos{0}; // start + pend.size()
};

} // namespace

struct _FermataFsSrc {
	GstBaseSrc parent;
	SrcPriv *priv;
};

struct _FermataFsSink {
	GstBaseSink parent;
	SinkPriv *priv;
};

template <class T> static Common &common(gpointer self) { return *static_cast<T *>(self)->priv; }

static const gchar *const *protocols(GType) {
	static const std::vector<const gchar *> list = [] {
		std::vector<const gchar *> v;
		for (const auto &f : fs::all()) v.push_back(g_intern_string(std::string(f->scheme()).c_str()));
		v.push_back(nullptr);
		return v;
	}();
	return list.data();
}

template <class T> static gchar *getUri(GstURIHandler *h) {
	const Common &p = common<T>(h);
	GST_OBJECT_LOCK(h);
	gchar *uri = p.uri.empty() ? nullptr : g_strdup(p.uri.c_str());
	GST_OBJECT_UNLOCK(h);
	return uri;
}

template <class T> static gboolean setUri(GstURIHandler *h, const gchar *uri, GError **err) {
	if (uri && !fs::find(uri)) {
		g_set_error(err, GST_URI_ERROR, GST_URI_ERROR_UNSUPPORTED_PROTOCOL, "Unsupported URI: %s", uri);
		return FALSE;
	}
	GST_OBJECT_LOCK(h);
	const bool idle = GST_STATE(h) <= GST_STATE_READY;
	if (idle) common<T>(h).uri = uri ? uri : "";
	GST_OBJECT_UNLOCK(h);
	if (!idle) g_set_error(err, GST_URI_ERROR, GST_URI_ERROR_BAD_STATE, "Cannot change the location while running");
	return idle;
}

template <class T> static void uriInit(gpointer iface, gpointer) {
	auto *i = static_cast<GstURIHandlerInterface *>(iface);
	i->get_type = [](GType) { return std::is_same_v<T, FermataFsSrc> ? GST_URI_SRC : GST_URI_SINK; };
	i->get_protocols = protocols;
	i->get_uri = getUri<T>;
	i->set_uri = setUri<T>;
}

template <class T> static void setProperty(GObject *o, guint id, const GValue *v, GParamSpec *spec) {
	if (id != PROP_LOCATION) {
		G_OBJECT_WARN_INVALID_PROPERTY_ID(o, id, spec);
		return;
	}
	GError *err = nullptr;
	if (setUri<T>(GST_URI_HANDLER(o), g_value_get_string(v), &err)) return;
	GST_WARNING_OBJECT(o, "%s", err->message);
	g_error_free(err);
}

template <class T> static void initProperties(GObjectClass *c) {
	c->set_property = setProperty<T>;
	c->get_property = [](GObject *o, guint id, GValue *v, GParamSpec *spec) {
		if (id == PROP_LOCATION) g_value_take_string(v, getUri<T>(GST_URI_HANDLER(o)));
		else G_OBJECT_WARN_INVALID_PROPERTY_ID(o, id, spec);
	};
	g_object_class_install_property(
			c, PROP_LOCATION,
			g_param_spec_string("location", "Location", "URI of the file", nullptr,
													GParamFlags(G_PARAM_READWRITE | G_PARAM_STATIC_STRINGS | GST_PARAM_MUTABLE_READY)));
}

static GstFlowReturn fail(GstElement *e, int errnum, const char *msg, GstResourceError other) {
	const GstResourceError code = errnum == ENOENT	 ? GST_RESOURCE_ERROR_NOT_FOUND
																: errnum == EACCES ? GST_RESOURCE_ERROR_NOT_AUTHORIZED
																: errnum == ENOSPC ? GST_RESOURCE_ERROR_NO_SPACE_LEFT
																									 : other;
	gst_element_message_full(e, GST_MESSAGE_ERROR, GST_RESOURCE_ERROR, code, g_strdup(msg),
													 g_strdup_printf("errno %d", errnum), __FILE__, GST_FUNCTION, __LINE__);
	return GST_FLOW_ERROR;
}

// f's result, FLUSHING if cancelled, ERROR posted as other unless more specific. No exception reaches GStreamer.
template <class F> static GstFlowReturn run(GstElement *e, GstResourceError other, F &&f) {
	try {
		return f();
	} catch (const fs::Error &err) {
		return err.code == ECANCELED ? GST_FLOW_FLUSHING : fail(e, err.code, err.what(), other);
	} catch (const std::exception &err) {
		return fail(e, EIO, err.what(), other);
	}
}

static gboolean openFile(GstElement *e, Common &p, fs::Mode mode, GstResourceError other) {
	return run(e, other, [&] {
					 GST_OBJECT_LOCK(e);
					 const std::string uri = p.uri;
					 GST_OBJECT_UNLOCK(e);
					 fs::FileSystem *sys = fs::find(uri);
					 if (!sys) throw fs::Error(EINVAL, "Unsupported URI: " + uri);
					 std::shared_ptr<fs::File> f = sys->open(fs::Uri::parse(uri), mode);
					 GST_OBJECT_LOCK(e);
					 p.file = std::move(f);
					 GST_OBJECT_UNLOCK(e);
					 return GST_FLOW_OK;
				 }) == GST_FLOW_OK;
}

static std::shared_ptr<fs::File> file(GstElement *e, const Common &p) {
	GST_OBJECT_LOCK(e);
	auto f = p.file;
	GST_OBJECT_UNLOCK(e);
	return f;
}

static void closeFile(GstElement *e, Common &p) {
	GST_OBJECT_LOCK(e);
	auto f = std::move(p.file);
	GST_OBJECT_UNLOCK(e);
	// f closes here, outside the lock
}

static gboolean cancel(GstElement *e, const Common &p, bool on) {
	if (auto f = file(e, p)) f->cancel(on);
	return TRUE;
}

static gsize readFull(fs::File &f, guint64 pos, guint8 *data, gsize len) {
	gsize n = 0;
	while (n < len) {
		const gsize r = f.read(pos + n, data + n, len - n);
		if (!r) break;
		n += r;
	}
	return n;
}

// Block idx with at least need bytes unless at EOF; refetched if shorter, so a growing file is seen.
static GstBuffer *block(SrcPriv &p, guint64 idx, gsize need) {
	auto &c = p.cache;
	auto it = std::find_if(c.begin(), c.end(), [idx](const Block &b) { return b.index == idx; });
	if (it == c.end() || gst_buffer_get_size(it->buf.get()) < need) {
		Out out(kBlock);
		Buf buf(out.release(readFull(*p.file, idx * kBlock, out.map.data, kBlock)));
		if (it == c.end()) it = c.size() < kBlocks ? c.emplace(c.end()) : c.end() - 1;
		*it = {idx, std::move(buf)};
	}
	std::rotate(c.begin(), it, it + 1);
	return c.front().buf.get();
}

// nullptr at EOF.
static GstBuffer *readAt(SrcPriv &p, guint64 offset, gsize size) {
	const gsize at = offset % kBlock;
	if (at + size <= kBlock) { // within one block: shares its memory
		GstBuffer *b = block(p, offset / kBlock, at + size);
		const gsize len = gst_buffer_get_size(b);
		return len > at ? gst_buffer_copy_region(b, GST_BUFFER_COPY_MEMORY, at, std::min(size, len - at)) : nullptr;
	}
	Out out(size);
	gsize n = 0;
	if (size >= kBlock) n = readFull(*p.file, offset, out.map.data, size); // would only evict the cache
	else
		while (n < size) {
			const guint64 pos = offset + n;
			const gsize skip = pos % kBlock, want = std::min(size - n, kBlock - skip);
			GstBuffer *b = block(p, pos / kBlock, skip + want);
			if (gst_buffer_get_size(b) <= skip) break;
			const gsize got = gst_buffer_extract(b, skip, out.map.data + n, want);
			n += got;
			if (got < want) break;
		}
	return n ? out.release(n) : nullptr;
}

static GstFlowReturn srcCreate(GstBaseSrc *base, guint64 offset, guint size, GstBuffer **buf) {
	return run(GST_ELEMENT(base), GST_RESOURCE_ERROR_READ, [&] {
		GstBuffer *out = readAt(*FERMATA_FS_SRC(base)->priv, offset, size);
		if (!out) return GST_FLOW_EOS;
		*buf = out;
		return GST_FLOW_OK;
	});
}

G_DEFINE_TYPE_WITH_CODE(FermataFsSrc, fermata_fs_src, GST_TYPE_BASE_SRC,
												G_IMPLEMENT_INTERFACE(GST_TYPE_URI_HANDLER, uriInit<FermataFsSrc>))

static void fermata_fs_src_init(FermataFsSrc *self) { self->priv = new SrcPriv(); }

static void fermata_fs_src_class_init(FermataFsSrcClass *klass) {
	auto *gobjectClass = G_OBJECT_CLASS(klass);
	auto *elementClass = GST_ELEMENT_CLASS(klass);
	auto *srcClass = GST_BASE_SRC_CLASS(klass);
	gobjectClass->finalize = [](GObject *o) {
		delete FERMATA_FS_SRC(o)->priv;
		G_OBJECT_CLASS(fermata_fs_src_parent_class)->finalize(o);
	};
	initProperties<FermataFsSrc>(gobjectClass);
	srcClass->start = [](GstBaseSrc *b) {
		return openFile(GST_ELEMENT(b), *FERMATA_FS_SRC(b)->priv, fs::Mode::Read, GST_RESOURCE_ERROR_OPEN_READ);
	};
	srcClass->stop = [](GstBaseSrc *b) -> gboolean {
		auto &p = *FERMATA_FS_SRC(b)->priv;
		p.cache.clear();
		closeFile(GST_ELEMENT(b), p);
		return TRUE;
	};
	srcClass->is_seekable = [](GstBaseSrc *) -> gboolean { return TRUE; };
	srcClass->get_size = [](GstBaseSrc *b, guint64 *size) -> gboolean {
		auto f = file(GST_ELEMENT(b), *FERMATA_FS_SRC(b)->priv);
		if (!f) return FALSE;
		try {
			*size = f->size();
			return TRUE;
		} catch (const std::exception &) {
			return FALSE;
		}
	};
	srcClass->unlock = [](GstBaseSrc *b) { return cancel(GST_ELEMENT(b), *FERMATA_FS_SRC(b)->priv, true); };
	srcClass->unlock_stop = [](GstBaseSrc *b) { return cancel(GST_ELEMENT(b), *FERMATA_FS_SRC(b)->priv, false); };
	srcClass->create = srcCreate;
	gst_element_class_add_static_pad_template(elementClass, &kSrcTemplate);
	gst_element_class_set_static_metadata(elementClass, "Fermata VFS source", "Source/File",
																				"Reads smb:// and other virtual file system URIs", "Fermata");
}

G_DEFINE_TYPE_WITH_CODE(FermataFsSink, fermata_fs_sink, GST_TYPE_BASE_SINK,
												G_IMPLEMENT_INTERFACE(GST_TYPE_URI_HANDLER, uriInit<FermataFsSink>))

// Streaming thread.
static void flush(SinkPriv &p) {
	if (p.pend.empty()) return;
	p.file->write(p.start, p.pend.data(), p.pend.size());
	p.start += p.pend.size();
	p.pend.clear();
}

static GstFlowReturn sinkRender(GstBaseSink *base, GstBuffer *buf) {
	auto &p = *FERMATA_FS_SINK(base)->priv;
	GstMapInfo m;
	if (!gst_buffer_map(buf, &m, GST_MAP_READ)) {
		GST_ELEMENT_ERROR(base, RESOURCE, WRITE, (nullptr), ("Failed to map buffer"));
		return GST_FLOW_ERROR;
	}
	const GstFlowReturn ret = run(GST_ELEMENT(base), GST_RESOURCE_ERROR_WRITE, [&] {
		if (p.pend.size() + m.size > kFlush) flush(p);
		if (m.size >= kFlush) {
			p.file->write(p.start, m.data, m.size);
			p.start += m.size;
		} else p.pend.insert(p.pend.end(), m.data, m.data + m.size);
		p.pos = p.start + p.pend.size();
		return GST_FLOW_OK;
	});
	gst_buffer_unmap(buf, &m);
	return ret;
}

static gboolean sinkEvent(GstBaseSink *base, GstEvent *event) {
	auto &p = *FERMATA_FS_SINK(base)->priv;
	GstFlowReturn ret = GST_FLOW_OK;
	switch (GST_EVENT_TYPE(event)) {
	case GST_EVENT_SEGMENT: { // muxers seek back to rewrite headers
		const GstSegment *seg;
		gst_event_parse_segment(event, &seg);
		if (seg->format == GST_FORMAT_BYTES && seg->start != p.pos)
			ret = run(GST_ELEMENT(base), GST_RESOURCE_ERROR_WRITE, [&] {
				flush(p);
				p.start = p.pos = seg->start;
				return GST_FLOW_OK;
			});
		break;
	}
	case GST_EVENT_EOS:
		ret = run(GST_ELEMENT(base), GST_RESOURCE_ERROR_WRITE, [&] {
			flush(p);
			return GST_FLOW_OK;
		});
		break;
	default:
		break;
	}
	if (ret == GST_FLOW_OK) return GST_BASE_SINK_CLASS(fermata_fs_sink_parent_class)->event(base, event);
	gst_event_unref(event);
	return FALSE;
}

static gboolean sinkQuery(GstBaseSink *base, GstQuery *query) {
	GstFormat format;
	switch (GST_QUERY_TYPE(query)) {
	case GST_QUERY_POSITION:
		gst_query_parse_position(query, &format, nullptr);
		if (format != GST_FORMAT_BYTES && format != GST_FORMAT_DEFAULT) break;
		gst_query_set_position(query, format, static_cast<gint64>(FERMATA_FS_SINK(base)->priv->pos.load()));
		return TRUE;
	case GST_QUERY_FORMATS:
		gst_query_set_formats(query, 2, GST_FORMAT_DEFAULT, GST_FORMAT_BYTES);
		return TRUE;
	case GST_QUERY_URI: {
		gchar *uri = getUri<FermataFsSink>(GST_URI_HANDLER(base));
		gst_query_set_uri(query, uri);
		g_free(uri);
		return TRUE;
	}
	case GST_QUERY_SEEKING:
		gst_query_parse_seeking(query, &format, nullptr, nullptr, nullptr);
		gst_query_set_seeking(query, format, format == GST_FORMAT_BYTES || format == GST_FORMAT_DEFAULT, 0, -1);
		return TRUE;
	default:
		break;
	}
	return GST_BASE_SINK_CLASS(fermata_fs_sink_parent_class)->query(base, query);
}

static void fermata_fs_sink_init(FermataFsSink *self) {
	self->priv = new SinkPriv();
	gst_base_sink_set_sync(GST_BASE_SINK(self), FALSE);
}

static void fermata_fs_sink_class_init(FermataFsSinkClass *klass) {
	auto *gobjectClass = G_OBJECT_CLASS(klass);
	auto *elementClass = GST_ELEMENT_CLASS(klass);
	auto *sinkClass = GST_BASE_SINK_CLASS(klass);
	gobjectClass->finalize = [](GObject *o) {
		delete FERMATA_FS_SINK(o)->priv;
		G_OBJECT_CLASS(fermata_fs_sink_parent_class)->finalize(o);
	};
	initProperties<FermataFsSink>(gobjectClass);
	sinkClass->start = [](GstBaseSink *b) -> gboolean {
		auto &p = *FERMATA_FS_SINK(b)->priv;
		if (!openFile(GST_ELEMENT(b), p, fs::Mode::Write, GST_RESOURCE_ERROR_OPEN_WRITE)) return FALSE;
		p.pend.reserve(kFlush);
		return TRUE;
	};
	sinkClass->stop = [](GstBaseSink *b) -> gboolean {
		auto &p = *FERMATA_FS_SINK(b)->priv;
		const bool ok = run(GST_ELEMENT(b), GST_RESOURCE_ERROR_WRITE, [&] {
											flush(p);
											return GST_FLOW_OK;
										}) == GST_FLOW_OK;
		closeFile(GST_ELEMENT(b), p);
		p.pend.clear();
		p.pend.shrink_to_fit();
		p.start = p.pos = 0;
		return ok;
	};
	sinkClass->unlock = [](GstBaseSink *b) { return cancel(GST_ELEMENT(b), *FERMATA_FS_SINK(b)->priv, true); };
	sinkClass->unlock_stop = [](GstBaseSink *b) { return cancel(GST_ELEMENT(b), *FERMATA_FS_SINK(b)->priv, false); };
	sinkClass->render = sinkRender;
	sinkClass->event = sinkEvent;
	sinkClass->query = sinkQuery;
	gst_element_class_add_static_pad_template(elementClass, &kSinkTemplate);
	gst_element_class_set_static_metadata(elementClass, "Fermata VFS sink", "Sink/File",
																				"Writes smb:// and other virtual file system URIs", "Fermata");
}

void fermata::fs::registerElements() {
	static std::once_flag once;
	std::call_once(once, [] {
		init();
		// No plugin: the factories go straight to the default registry, where URI protocol lookups search.
		gst_element_register(nullptr, "fermatafssrc", GST_RANK_PRIMARY, fermata_fs_src_get_type());
		gst_element_register(nullptr, "fermatafssink", GST_RANK_PRIMARY, fermata_fs_sink_get_type());
	});
}
