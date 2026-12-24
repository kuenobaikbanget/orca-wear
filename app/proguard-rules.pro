# Orca Wear release shrinking rules (R8).
# Verified with ./gradlew assembleRelease (minifyEnabled + shrinkResources enabled).

# --- kotlinx.serialization ---------------------------------------------------
# Serializers are looked up reflectively via the generated $$serializer classes and
# the Companion.serializer() method, so both must survive shrinking/obfuscation.
-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.kueno.orcawear.**$$serializer { *; }
-keepclassmembers class dev.kueno.orcawear.** {
    *** Companion;
}
-keepclasseswithmembers class dev.kueno.orcawear.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Serializable model classes are decoded/encoded via their generated serializers.
-keep class dev.kueno.orcawear.model.** { *; }

# --- App components declared in AndroidManifest.xml ---------------------------
# AGP keeps manifest components automatically; these explicit keeps also protect
# them from being renamed, which would break system bindings (tiles, receivers).
-keep class dev.kueno.orcawear.OrcaWearApplication { *; }
-keep class dev.kueno.orcawear.MainActivity { *; }
-keep class dev.kueno.orcawear.NtfyListenerService { *; }
-keep class dev.kueno.orcawear.NotificationReplyReceiver { *; }
-keep class dev.kueno.orcawear.tile.OrcaWearTileService { *; }

# --- Wear Tiles / Protolayout -------------------------------------------------
# TileService implementations are bound by the system via the manifest
# BIND_TILE_PROVIDER intent (AGP also keeps manifest components automatically).
# Protolayout nodes are built directly (no reflection on app classes), so only the
# service subclass needs an explicit keep; dontwarn silences optional-dependency
# noise from the tiles/protolayout libraries.
-keep class * extends androidx.wear.tiles.TileService { *; }
-dontwarn androidx.wear.protolayout.**
-dontwarn androidx.wear.tiles.**

# --- OkHttp / Okio -------------------------------------------------------------
# OkHttp 4.x and Okio ship consumer ProGuard rules that are applied automatically;
# the rules below are defensive extras for optional platform integrations.
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# --- Guava (android flavor, used by Wear Tiles futures) ------------------------
-dontwarn com.google.common.**
-dontwarn com.google.errorprone.**
-dontwarn org.checkerframework.**
