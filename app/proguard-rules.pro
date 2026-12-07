# NOTE (UI-R5, 7 Des 2026): the old package-wide keeps for
# id.vern.antigravity.{data,service,oauth,install}.** were removed. A grep of
# all 23 files in those packages found no reflection use (no Class.forName,
# no reflective instantiation, no @Serializable/@Parcelize, no Gson/Moshi):
# the classes are only referenced directly from app code, so R8 keeps what
# is reachable. The targeted kotlinx.serialization rules below still cover
# every @Serializable class in the app. The BuildConfig keep stays: the
# OAuth client secret lives in BuildConfig by design (CI-injected) and its
# rotation is Vern's task (SEC-S-4, known residual, not fixed here).

-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.SerializationKt
-keepclassmembers class * {
    *** Companion;
}
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class * {
    @kotlinx.serialization.SerialName <fields>;
}

-dontwarn kotlinx.coroutines.**
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}

-keep class coil.** { *; }
-dontwarn coil.**

-keep class id.vern.antigravity.BuildConfig { *; }
