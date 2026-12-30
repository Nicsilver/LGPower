-keep class com.nic.lgpower.** { *; }

# JSch (TV logs over root / Developer Mode SSH) loads key-exchange, cipher and
# host-key implementations reflectively by class name, so R8 must keep the whole
# library and not warn about optional BouncyCastle/Ed25519 classes it references.
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
-dontwarn org.bouncycastle.**
