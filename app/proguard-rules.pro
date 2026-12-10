# Media3 @UnstableApi используется изолированно (SilenceMonitor/adapter).
-keep class androidx.media3.common.audio.AudioProcessor { *; }
-keep class androidx.media3.exoplayer.audio.DefaultAudioSink$* { *; }

# kotlinx-serialization: DTO каталога и погоды (Open-Meteo)
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class app.radiorise.data.remote.** {
    *** Companion;
}
-keepclasseswithmembers class app.radiorise.data.remote.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class app.radiorise.data.weather.** { *; }
-keepclassmembers class app.radiorise.data.weather.** {
    *** Companion;
}
-keepclasseswithmembers class app.radiorise.data.weather.** {
    kotlinx.serialization.KSerializer serializer(...);
}
