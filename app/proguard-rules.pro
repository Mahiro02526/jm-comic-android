# Keep Chaquopy Python bridge classes and runtime reflection targets
-keep class com.chaquo.python.** { *; }
-dontwarn com.chaquo.python.**

# Keep Kotlin bridge and data models
-keep class com.carya.jm.data.python.** { *; }
-keep class com.carya.jm.data.model.** { *; }
-keep class com.carya.jm.data.update.** { *; }
-keep class com.carya.jm.data.auth.** { *; }
-keep class com.carya.jm.data.network.** { *; }
-keep class com.carya.jm.data.backup.** { *; }

# Keep AndroidX / Compose / Navigation / Coil runtime internals
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keepclassmembers class * extends androidx.lifecycle.ViewModel {
    public <init>(...);
}
-keepclassmembers class * extends androidx.lifecycle.AndroidViewModel {
    public <init>(...);
}

# OkHttp / Okio optional platform warnings
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
