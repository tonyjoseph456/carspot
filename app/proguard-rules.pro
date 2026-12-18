# Keep JNI entrypoints and Rust-to-Kotlin callbacks intact under R8/ProGuard.
-keep class com.carspot.player.player.NativePlayerEngine {
    *;
}
-keep interface com.carspot.player.player.NativePlayerEngine$NativeCallback {
    *;
}
-keepclassmembers class * implements com.carspot.player.player.NativePlayerEngine$NativeCallback {
    *;
}
