#pragma once

#include <gst/gst.h>

G_BEGIN_DECLS

#define FERMATA_TYPE_SUB_COMBINER (fermata_sub_combiner_get_type())
G_DECLARE_FINAL_TYPE(FermataSubCombiner, fermata_sub_combiner, FERMATA, SUB_COMBINER, GstElement)

// Called from the streaming thread for every buffer of every text stream, never under the combiner lock.
// pad carries the buffer's stream id, caps and segment. data must stay valid until the element reached NULL:
// a call may still run after set_cue_func returns while streaming.
typedef void (*FermataCueFunc)(gpointer data, GstBuffer *buffer, GstPad *pad);

void fermata_sub_combiner_set_cue_func(FermataSubCombiner *self, FermataCueFunc func, gpointer data);

// The stream id passthrough (empty = none) reaches playsink unchanged; otherwise playsink gets gaps only.
void fermata_sub_combiner_select(FermataSubCombiner *self, const char *passthrough);

G_END_DECLS

// text-stream-combiner for playbin3: playbin feeds it every text stream
// (sink_%u request pads); streams are told apart by stream-id.
