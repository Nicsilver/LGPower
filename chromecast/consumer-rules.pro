# The protocol core, capture and encode layers are consumed across a module boundary and threaded
# through lambdas, listeners and background threads. Keeping the whole app.castmirror surface
# removes any risk of R8 stripping a path it cannot see, at a negligible size cost.
-keep class app.castmirror.** { *; }

# Preserve source file names and line numbers in stack traces for field crash reports.
-keepattributes SourceFile,LineNumberTable
