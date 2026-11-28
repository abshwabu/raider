# Keep app native entrypoints, receivers, and OCR manager
-keep class com.aibookreader.ai_book_reader.** { *; }

# Keep Google ML Kit text recognition and vision common classes
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**

# Keep Google Play Services Tasks & Coroutines integration
-keep class com.google.android.gms.tasks.** { *; }
-dontwarn com.google.android.gms.tasks.**
