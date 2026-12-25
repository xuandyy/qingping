# ProGuard / R8 rules for QingPing

# Keep ML Kit / Firebase ComponentRegistrar implementations & reflective public no-arg constructors
# discovered via ComponentDiscoveryService manifest metadata.
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}
-keep class com.google.mlkit.common.internal.CommonComponentRegistrar {
    public <init>();
}
-keep class com.google.mlkit.vision.common.internal.VisionCommonRegistrar {
    public <init>();
}
-keep class com.google.mlkit.vision.text.internal.TextRegistrar {
    public <init>();
}

# Keep Shizuku AIDL interfaces, UserService, and Shizuku SDK classes
-keep interface com.qingping.app.service.IShizukuGrantService { *; }
-keep class com.qingping.app.service.IShizukuGrantService$* { *; }
-keep class * implements com.qingping.app.service.IShizukuGrantService { *; }
-keep class com.qingping.app.service.ShizukuGrantUserService {
    public <init>(...);
    *;
}
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**

# Keep Android service and receiver entry points
-keep class com.qingping.app.service.QingPingAccessibilityService {
    public <init>();
}
-keep class com.qingping.app.service.GuardianForegroundService {
    public <init>();
}
-keep class com.qingping.app.service.BootCompletedReceiver {
    public <init>();
}
