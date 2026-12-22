
# --- kotlinx-serialization -------------------------------------------------
# Full mode strips the synthetic $$serializer / Companion members the plugin generates
# and the descriptors they reference, which turns every decode into a runtime crash.
-keepattributes *Annotation*, InnerClasses, Signature, RuntimeVisible*Annotations
-dontnote kotlinx.serialization.**

-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
    static **$* *;
}
-keepclassmembers class **$* implements kotlinx.serialization.KSerializer {
    static <1>$* INSTANCE;
    public static ** INSTANCE;
}
-keepclasseswithmembers class ** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class chat.skein.**$$serializer { *; }
-keepclassmembers class chat.skein.** {
    *** Companion;
}

# --- SQLDelight ------------------------------------------------------------
# The generated database implementation is reached reflectively through
# SkeinDb::class.newInstance / ::class.schema.
-keep class chat.skein.db.** { *; }
-keep class app.cash.sqldelight.** { *; }
-dontwarn app.cash.sqldelight.**

# --- Bundled SQLite (JNI entry points) -------------------------------------
-keep class com.osmerion.android.database.** { *; }
-keep class android.database.** { *; }

# --- Ktor / OkHttp ---------------------------------------------------------
-dontwarn org.slf4j.**
-dontwarn io.ktor.**
-dontwarn okhttp3.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# --- Coroutines ------------------------------------------------------------
-keepclassmembers class kotlinx.coroutines.** { volatile <fields>; }
-dontwarn kotlinx.coroutines.**
