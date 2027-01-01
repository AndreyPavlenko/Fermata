#pragma once

#include <gst/gst.h>

G_BEGIN_DECLS

#define FERMATA_TYPE_WHISPER (fermata_whisper_get_type())
G_DECLARE_FINAL_TYPE(FermataWhisper, fermata_whisper, FERMATA, WHISPER, GstElement)

// Called from the translation thread per sentence with plain text in stream
// time; translation, to targetLang, is empty when off or unavailable.
typedef void (*FermataWhisperCueFunc)(gpointer data, guint64 startMs, guint64 endMs, const char *original,
																			const char *translation, const char *targetLang);

// Clearing returns after any in-flight call, so data may be freed then.
void fermata_whisper_set_cue_func(FermataWhisper *self, FermataWhisperCueFunc func, gpointer data);

// Translates the generated text to lang (ISO 639-1, empty = off) with the
// translator impl and its models in path, see createTranslator.
void fermata_whisper_set_translation(FermataWhisper *self, const char *impl, const char *path, const char *lang);

// Nonzero while playback is gated on filling the downstream lookahead queue.
void fermata_whisper_set_preroll(FermataWhisper *self, guint delayMs);

// Blocks the stream until each chunk is transcribed and translated, for sources read faster than realtime: the
// transcriber drops audio it cannot keep up with. Off by default; set before streaming.
void fermata_whisper_set_blocking(FermataWhisper *self, gboolean blocking);

// Element message posted once per source language the translator has no model
// for; field "src" (string). Setting the translation again re-reports it.
#define FERMATA_TRANSLATION_MISSING "fermata-translation-missing"

G_END_DECLS

// Properties (g_object_set/get): "enabled" (bool, default FALSE: passthrough
// without a transcriber; toggled while streaming), "model-path" (string), "vad-model-path"
// (string, empty = no VAD gating), "language" (string, "auto" or ISO-639-1),
// "use-gpu" (bool), "chunk-duration-ms" (uint, default 3000) and
// "lookahead-ms" (uint, default 10000), both applied only when (re)creating
// the transcriber. Audio is passed through unchanged and
// without added latency; lookahead is provided by a queue downstream.
