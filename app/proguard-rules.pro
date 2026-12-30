-keep class com.nic.lgpower.** { *; }

# JSch loads algorithms reflectively.
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
-dontwarn org.bouncycastle.**

# ConnectSDK's unused EdDSA helper references a JDK-internal X.509 class absent on Android.
-dontwarn sun.security.x509.**
