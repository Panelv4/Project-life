# HandTrace v0.1 — keep MediaPipe / OpenCV / serialization entry points intact.
-keep class com.google.mediapipe.** { *; }
-keep class org.opencv.** { *; }
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepattributes *Annotation*, InnerClasses
-dontwarn org.slf4j.**
