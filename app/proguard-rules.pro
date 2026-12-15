# Keep Android framework components declared in AndroidManifest.xml
-keep public class com.holos.reader.ui.** extends android.app.Activity
-keep public class com.holos.reader.tts.** extends android.app.Activity
-keep public class com.holos.reader.tts.** extends android.app.Service
-keep public class com.holos.reader.update.ApkFileProvider extends android.content.ContentProvider

# ONNX Runtime JNI bindings
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# LiteRT / Google AI Edge JNI & runtime bindings (including transitive AndroidX Startup/Work/Room)
-keep class com.google.ai.edge.litert.** { *; }
-dontwarn com.google.ai.edge.litert.**
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class * extends androidx.room.RoomDatabase$Callback { *; }
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
-keep class * extends androidx.work.Worker { public <init>(android.content.Context, androidx.work.WorkerParameters); }
-keep class * extends androidx.work.ListenableWorker { public <init>(android.content.Context, androidx.work.WorkerParameters); }
-keep class * extends androidx.startup.Initializer { *; }

# Preserve Kotlin metadata & reflection-safe enums/data classes if needed
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
