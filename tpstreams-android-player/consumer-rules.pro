# Keep TPStreams SDK stack traces readable when the consuming application
# enables R8 minification. Optimization remains enabled, while SDK class,
# method, and field names are preserved for diagnostics such as Sentry.
-keep,allowoptimization class com.tpstreams.player.** { *; }

# Playback errors are mostly Media3 exceptions, so keep Media3 names readable
# too. Unused Media3 code can still be removed.
-keep,allowshrinking,allowoptimization class androidx.media3.** { *; }

# Preserve source filenames and line numbers in stack traces.
-keepattributes SourceFile,LineNumberTable
