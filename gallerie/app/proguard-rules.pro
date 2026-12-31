# onnxruntime (KI im Editor): der native Teil sucht diese Klassen per Name (JNI FindClass) -> nicht umbenennen oder entfernen.
-keep class ai.onnxruntime.** { *; }
