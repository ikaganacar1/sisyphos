# Release shrinking rules (R8, minify + shrinkResources are on).

# ---- kotlinx.serialization: the official rules, matched to this app's @Serializable DTOs ----
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod, RuntimeVisibleAnnotations, AnnotationDefault
-dontnote kotlinx.serialization.AnnotationsKt

# Serializers: the generated $$serializer classes and every Companion.serializer().
-keep,includedescriptorclasses class net.sisyphos.app.**$$serializer { *; }
-keepclassmembers @kotlinx.serialization.Serializable class net.sisyphos.app.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class net.sisyphos.app.** { static **$* *; }
-keepclassmembers class <2>$<3> { kotlinx.serialization.KSerializer serializer(...); }
-if @kotlinx.serialization.Serializable class net.sisyphos.app.** { public static ** INSTANCE; }
-keepclassmembers class <1> { public static <1> INSTANCE; kotlinx.serialization.KSerializer serializer(...); }

# ---- BouncyCastle: CSR building (bcpkix) and the ASN.1 / operator classes it loads ----
# Only PKCS#10 construction is used and no JCA provider is registered. The ASN.1, operator, PKCS and helper
# packages are kept whole (algorithm tables and identifier finders are reached by name and a half-stripped class would
# only show on the phone at pairing time); the rest of bcprov/bcpkix (providers, TLS, CMS, PQC) is shrunk away.
-keep class org.bouncycastle.asn1.** { *; }
-keep class org.bouncycastle.operator.** { *; }
-keep class org.bouncycastle.pkcs.** { *; }
-keep class org.bouncycastle.util.** { *; }
-keep class org.bouncycastle.jcajce.util.** { *; }

# ---- ML Kit barcode (QR pairing) ----
# Measured on the emulator: with only ML Kit's consumer rules, BarcodeScanning.getClient() threw a
# NullPointerException in the release build as soon as the camera opened. ML Kit finds its components by class
# (registrars named in manifest meta-data, factories looked up by Class); R8 full mode optimised those lookups away.
# Keep ML Kit, its component runtime and its internal implementation packages whole.
-keep class com.google.mlkit.** { *; }
-keep class com.google.firebase.components.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_barcode.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_barcode_bundled.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_common.** { *; }
-keep class com.google.android.gms.internal.mlkit_common.** { *; }
