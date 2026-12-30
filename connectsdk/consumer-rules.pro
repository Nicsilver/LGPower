# ConnectSDK resolves services/providers by class name (DefaultPlatform, DeviceService,
# ServiceConfig) and LG Cast's native GStreamer/appcast core calls back into Java by name.
-keep class com.connectsdk.** { *; }
-keep class com.lge.lib.lgcast.** { *; }
-keep class org.freedesktop.gstreamer.** { *; }

# Keep source names for field crash reports from the vendored LG pipeline.
-keepattributes SourceFile,LineNumberTable

-dontwarn org.apache.http.**
-dontwarn javax.jmdns.**
