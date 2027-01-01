#include "SubCombiner.h"

#include <mutex>
#include <string>
#include <vector>

namespace {

GstStaticPadTemplate kSinkTemplate =
		GST_STATIC_PAD_TEMPLATE("sink_%u", GST_PAD_SINK, GST_PAD_REQUEST, GST_STATIC_CAPS_ANY);
GstStaticPadTemplate kSrcTemplate = GST_STATIC_PAD_TEMPLATE("src", GST_PAD_SRC, GST_PAD_ALWAYS, GST_STATIC_CAPS_ANY);

struct Priv {
	std::mutex lock;
	std::mutex out;					 // serializes src output; held across pushes, so never under lock
	std::string passthrough; // empty = none
	FermataCueFunc cue = nullptr;
	gpointer data = nullptr;
	GstPad *driver = nullptr; // owned; last pad that pushed on src
	bool dirty = true;				// src must be resynced with driver's sticky events
};

// Decision for one item arriving on a sink pad.
struct Route {
	bool drive = false; // only the driver pad reaches src
	bool pass = false;	// forward data unchanged, else replace by gaps
	bool resync = false;
};

} // namespace

struct _FermataSubCombiner {
	GstElement parent;
	GstPad *src;
	Priv *priv;
};

G_DEFINE_TYPE(FermataSubCombiner, fermata_sub_combiner, GST_TYPE_ELEMENT)

static bool hasId(GstPad *pad, const std::string &id) {
	if (id.empty()) return false;
	gchar *sid = gst_pad_get_stream_id(pad);
	const bool same = sid && id == sid;
	g_free(sid);
	return same;
}

// The passthrough pad drives src; any pad does when there is none (yet), so
// playsink's text chain never starves and stalls video.
// Caller holds priv->lock.
static Route route(FermataSubCombiner *self, GstPad *pad) {
	Priv &p = *self->priv;
	Route r;
	r.pass = r.drive = hasId(pad, p.passthrough);
	if (!r.drive) {
		GST_OBJECT_LOCK(self);
		GstPad *driver = nullptr;
		for (GList *l = GST_ELEMENT(self)->sinkpads; l; l = l->next) {
			if (!driver) driver = GST_PAD(l->data);
			if (hasId(GST_PAD(l->data), p.passthrough)) {
				driver = GST_PAD(l->data);
				break;
			}
		}
		GST_OBJECT_UNLOCK(self);
		r.drive = driver == pad;
	}
	if (!r.drive) return r;
	r.resync = p.dirty || p.driver != pad;
	p.dirty = false;
	if (p.driver != pad) gst_object_replace(reinterpret_cast<GstObject **>(&p.driver), GST_OBJECT(pad));
	return r;
}

// Serializes src output across driver switches. Not owned when pad stopped
// driving after route(), so a stale driver can't interleave with the new one.
static std::unique_lock<std::mutex> lockOutput(Priv &p, GstPad *pad) {
	std::unique_lock<std::mutex> out(p.out);
	std::lock_guard<std::mutex> lock(p.lock);
	if (p.driver != pad) out.unlock();
	return out;
}

static GstEvent *textCaps() {
	GstCaps *caps = gst_caps_new_simple("text/x-raw", "format", G_TYPE_STRING, "utf8", nullptr);
	GstEvent *event = gst_event_new_caps(caps);
	gst_caps_unref(caps);
	return event;
}

// Re-sends the driver's stream-start/caps/segment so src matches it.
static void resync(FermataSubCombiner *self, GstPad *pad, bool pass) {
	std::vector<GstEvent *> events;
	gst_pad_sticky_events_foreach(
			pad,
			[](GstPad *, GstEvent **event, gpointer out) -> gboolean {
				if (GST_EVENT_TYPE(*event) != GST_EVENT_EOS)
					static_cast<std::vector<GstEvent *> *>(out)->push_back(gst_event_ref(*event));
				return TRUE;
			},
			&events);
	for (GstEvent *event : events) {
		if (!pass && GST_EVENT_TYPE(event) == GST_EVENT_CAPS) {
			gst_event_unref(event);
			event = textCaps();
		}
		gst_pad_push_event(self->src, event);
	}
}

static GstFlowReturn sink_chain(GstPad *pad, GstObject *parent, GstBuffer *buffer) {
	auto *self = FERMATA_SUB_COMBINER(parent);
	Priv &p = *self->priv;
	Route r;
	FermataCueFunc cue;
	gpointer data;
	{
		std::lock_guard<std::mutex> lock(p.lock);
		r = route(self, pad);
		cue = p.cue;
		data = p.data;
	}
	// Unlocked: the cue func takes the owner's locks.
	if (cue) cue(data, buffer, pad);
	std::unique_lock<std::mutex> out;
	if (r.drive) out = lockOutput(p, pad);
	if (!out) {
		gst_buffer_unref(buffer);
		return GST_FLOW_OK;
	}
	if (r.resync) resync(self, pad, r.pass);
	if (r.pass) return gst_pad_push(self->src, buffer);
	const GstClockTime pts = GST_BUFFER_PTS(buffer);
	const GstClockTime duration = GST_BUFFER_DURATION(buffer);
	gst_buffer_unref(buffer);
	if (GST_CLOCK_TIME_IS_VALID(pts)) gst_pad_push_event(self->src, gst_event_new_gap(pts, duration));
	return GST_FLOW_OK;
}

static gboolean sink_event(GstPad *pad, GstObject *parent, GstEvent *event) {
	auto *self = FERMATA_SUB_COMBINER(parent);
	Route r;
	{
		std::lock_guard<std::mutex> lock(self->priv->lock);
		r = route(self, pad);
	}
	const bool serialized = gst_event_type_get_flags(GST_EVENT_TYPE(event)) & GST_EVENT_TYPE_SERIALIZED;
	// Unserialized ones (flush-start) bypass output lock: they unblock a push holding it.
	std::unique_lock<std::mutex> out;
	if (r.drive && serialized) out = lockOutput(*self->priv, pad);
	// Non-driver events are still stored on pad (stream-id, caps, segment).
	if (!r.drive || (serialized && !out)) {
		gst_event_unref(event);
		return TRUE;
	}
	if (r.resync && serialized) resync(self, pad, r.pass);
	if (!r.pass && GST_EVENT_TYPE(event) == GST_EVENT_CAPS) {
		gst_event_unref(event);
		event = textCaps();
	}
	return gst_pad_push_event(self->src, event);
}

static gboolean sink_query(GstPad *pad, GstObject *parent, GstQuery *query) {
	switch (GST_QUERY_TYPE(query)) {
	case GST_QUERY_CAPS: {
		GstCaps *filter;
		gst_query_parse_caps(query, &filter);
		GstCaps *caps = filter ? gst_caps_ref(filter) : gst_caps_new_any();
		gst_query_set_caps_result(query, caps);
		gst_caps_unref(caps);
		return TRUE;
	}
	case GST_QUERY_ACCEPT_CAPS:
		gst_query_set_accept_caps_result(query, TRUE);
		return TRUE;
	default:
		return gst_pad_query_default(pad, parent, query);
	}
}

// Upstream events (seek, reconfigure) go to the driver only.
static gboolean src_event(GstPad *pad, GstObject *parent, GstEvent *event) {
	auto *self = FERMATA_SUB_COMBINER(parent);
	GstPad *driver;
	{
		std::lock_guard<std::mutex> lock(self->priv->lock);
		driver = self->priv->driver ? GST_PAD(gst_object_ref(self->priv->driver)) : nullptr;
	}
	if (!driver) return gst_pad_event_default(pad, parent, event);
	const gboolean res = gst_pad_push_event(driver, event);
	gst_object_unref(driver);
	return res;
}

static GstPad *request_new_pad(GstElement *element, GstPadTemplate *templ, const gchar *name, const GstCaps *) {
	GstPad *pad = gst_pad_new_from_template(templ, name);
	gst_pad_set_chain_function(pad, sink_chain);
	gst_pad_set_event_function(pad, sink_event);
	gst_pad_set_query_function(pad, sink_query);
	gst_element_add_pad(element, pad);
	return pad;
}

static void release_pad(GstElement *element, GstPad *pad) {
	auto *self = FERMATA_SUB_COMBINER(element);
	{
		std::lock_guard<std::mutex> lock(self->priv->lock);
		if (self->priv->driver == pad) {
			gst_clear_object(&self->priv->driver);
			self->priv->dirty = true;
		}
	}
	gst_element_remove_pad(element, pad);
}

void fermata_sub_combiner_set_cue_func(FermataSubCombiner *self, FermataCueFunc func, gpointer data) {
	std::lock_guard<std::mutex> lock(self->priv->lock);
	self->priv->cue = func;
	self->priv->data = data;
}

void fermata_sub_combiner_select(FermataSubCombiner *self, const char *passthrough) {
	std::lock_guard<std::mutex> lock(self->priv->lock);
	self->priv->passthrough = passthrough ? passthrough : "";
	self->priv->dirty = true;
}

static void fermata_sub_combiner_finalize(GObject *object) {
	auto *self = FERMATA_SUB_COMBINER(object);
	gst_clear_object(&self->priv->driver);
	delete self->priv;
	G_OBJECT_CLASS(fermata_sub_combiner_parent_class)->finalize(object);
}

static void fermata_sub_combiner_init(FermataSubCombiner *self) {
	self->priv = new Priv();
	self->src = gst_pad_new_from_static_template(&kSrcTemplate, "src");
	gst_pad_set_event_function(self->src, src_event);
	gst_element_add_pad(GST_ELEMENT(self), self->src);
}

static void fermata_sub_combiner_class_init(FermataSubCombinerClass *klass) {
	auto *elementClass = GST_ELEMENT_CLASS(klass);
	G_OBJECT_CLASS(klass)->finalize = fermata_sub_combiner_finalize;
	elementClass->request_new_pad = request_new_pad;
	elementClass->release_pad = release_pad;
	gst_element_class_add_static_pad_template(elementClass, &kSinkTemplate);
	gst_element_class_add_static_pad_template(elementClass, &kSrcTemplate);
	gst_element_class_set_static_metadata(elementClass, "Fermata subtitle combiner", "Generic",
																				"Routes one text stream to playsink and taps every one as cues", "Fermata");
}
