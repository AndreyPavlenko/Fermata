# GStreamer androidmedia finds these by name and registers natives on them.
-keep class org.freedesktop.gstreamer.androidmedia.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
