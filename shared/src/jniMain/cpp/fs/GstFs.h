#pragma once

// GStreamer elements over Fs.h: fermatafssrc (GstBaseSrc) and fermatafssink (GstBaseSink), URI handlers of every
// registered scheme, so playbin3/uridecodebin/uridecodebin3 read smb:// etc. and gst_element_make_from_uri writes it.

namespace fermata::fs {

// Calls init(), then registers both elements once, after gst_init(). Thread-safe, idempotent.
void registerElements();

} // namespace fermata::fs
