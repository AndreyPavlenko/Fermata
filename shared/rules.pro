# Shared by the Android (R8) and desktop (ProGuard) release builds.
# JNI exports and lookups use these names and signatures at runtime.
-keepclasseswithmembernames class * { native <methods>; }
-keep class me.aap.fermata.player.GstPlayer {
    private void onSnapshot(...);
    private void onStalled(boolean);
    private void onSourceClosed(long);
    private void onNativeReleased();
}
-keep class me.aap.fermata.cast.NativeCastProducer {
    private void onProbed(...);
    private void onEvent(long, int, java.lang.String);
    private void onError(long, int, int, boolean, java.lang.String);
    private void onCues(long);
    private void onSourceClosed(long);
    private void onNativeReleased();
}
-keep class me.aap.fermata.player.AudioTrack {
    public <init>(...);
}
# JNI calls the private constructor taking the TrackId value class unboxed.
-keep class me.aap.fermata.player.SubTrack {
    <init>(...);
}
# NavTools reports route class names to the AI agent.
-keepnames class * implements me.aap.fermata.nav.Route
