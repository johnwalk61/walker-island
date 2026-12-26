# Walker Island R8 keeps: Shizuku binder APIs are called reflectively and
# via its provider; accessibility/notification services are instantiated
# by the framework from the manifest.
-keep class rikka.shizuku.** { *; }
-keep class org.lsposed.hiddenapibypass.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn org.lsposed.hiddenapibypass.**
-keep class com.walker.walkerisland.IslandAccessibilityService { *; }
-keep class com.walker.walkerisland.IslandNotificationListener { *; }
-keep class com.walker.walkerisland.MainActivity { *; }
