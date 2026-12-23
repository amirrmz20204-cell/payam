# Keep libsignal JNI bindings.
-keep class org.signal.libsignal.** { *; }
-keep class org.signal.libsignal.internal.** { *; }
# Keep secp256k1 JNI bindings.
-keep class fr.acinq.secp256k1.** { *; }
# Keep BouncyCastle provider classes used through JCA.
-keep class org.bouncycastle.jcajce.provider.** { *; }
-dontwarn org.bouncycastle.**
