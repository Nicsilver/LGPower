# JNI bindings for the bundled FDK AAC-ELD encoder. JNI resolves native
# methods by class + method name, so R8 must not rename them in release builds.
# (Android's default proguard-android-optimize.txt keeps native methods too;
# this rule makes the requirement explicit for the consumer app.)
-keep class com.henry.kite.capture.FdkEldNative { *; }
-keepclasseswithmembernames class com.henry.kite.capture.** {
    native <methods>;
}
