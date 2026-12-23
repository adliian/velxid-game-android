# Keep JNI bridge methods and callbacks invoked from native C++
-keep class id.velx.game.rdp.NativeRdpBridge {
    *;
}
-keep interface id.velx.game.rdp.NativeRdpBridge$Callback {
    *;
}
-keepclassmembers class * implements id.velx.game.rdp.NativeRdpBridge$Callback {
    void onStateChanged(int, java.lang.String);
    void onDesktopResized(int, int);
}
