# libprofile uses the JNI symbol derived from this exact class and method name.
-keep class app.yoshisumi.kakushi.ProfileBridge {
    native <methods>;
}
# The JNI bridge caches the callback interfaces in JNI_OnLoad.
-keep class app.yoshisumi.kakushi.ConcordNative { native <methods>; }
-keep class app.yoshisumi.kakushi.KakusuNative { native <methods>; }
-keep interface app.yoshisumi.kakushi.FrameReceiver { *; }
-keep interface app.yoshisumi.kakushi.PlatformHost { *; }
# Entry point invoked by app_process from the installed APK, not via an Activity.
-keep class app.yoshisumi.kakushi.RouteHost {
    public static void main(java.lang.String[]);
    native <methods>;
}
