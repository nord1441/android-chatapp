# ---------------------------------------------------------------------------
# Release (R8) keep rules for CharacterChat. Every rule is explained; unit tests
# cannot catch a release-only crash from stripped classes, so these are generous
# for anything reachable by name/reflection.
# ---------------------------------------------------------------------------

# 1. JNI: libmmdchat.so binds Java_uk_nordtek_characterchat_avatar_NativeRenderer_*
#    by symbol name. The class, its methods and the static initialiser
#    (System.loadLibrary) must keep their names and must not be removed.
-keep class uk.nordtek.characterchat.avatar.NativeRenderer { *; }
-keepclasseswithmembers,includedescriptorclasses class * {
    native <methods>;
}

# 2. Application class and manifest components are referenced by name from the
#    manifest (AAPT2 generates keeps too; this is belt and braces).
-keep class uk.nordtek.characterchat.CharacterChatApp { *; }
-keep class uk.nordtek.characterchat.MainActivity { *; }

# 3. WorkManager instantiates workers by class name (stored in its own DB), and
#    uses the (Context, WorkerParameters) constructor reflectively.
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class uk.nordtek.characterchat.memory.PendingOpWorker { *; }

# 4. ViewModel factories are plain Factory objects, but keep ViewModel subclasses
#    in case a default factory is ever used.
-keep class * extends androidx.lifecycle.ViewModel { <init>(...); }

# 5. kotlinx.serialization (library-recommended rules).
-keepattributes *Annotation*, InnerClasses, Signature, RuntimeVisibleAnnotations, AnnotationDefault
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class uk.nordtek.characterchat.**$$serializer { *; }
-keepclassmembers class uk.nordtek.characterchat.** {
    *** Companion;
}
-keepclasseswithmembers class uk.nordtek.characterchat.** {
    kotlinx.serialization.KSerializer serializer(...);
}
# Serializable models are persisted/sent as JSON: keep their property names.
-keepclassmembers @kotlinx.serialization.Serializable class uk.nordtek.characterchat.** {
    <fields>;
}

# 6. Enums persisted or sent by name (Emotion, Provider, BackgroundType,
#    PendingKind, ...): constant names must not be renamed; values()/valueOf()
#    are used by enum lookups and by serialization.
-keepclassmembers enum uk.nordtek.characterchat.** {
    <fields>;
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# 7. Room: the generated *_Impl classes are loaded reflectively by name
#    (Room.databaseBuilder -> Class.forName(AppDatabase_Impl)). Room's AAR ships
#    consumer rules for RoomDatabase subclasses; keep ours explicitly too.
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class uk.nordtek.characterchat.data.AppDatabase_Impl { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-keep class **_Impl { <init>(...); }

# 8. OkHttp / Okio: optional TLS providers are probed by name; they are absent
#    on Android and the warnings are harmless.
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# 9. Keep readable stack traces for crash reports.
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile
