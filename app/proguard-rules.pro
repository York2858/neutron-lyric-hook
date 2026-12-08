-dontwarn de.robv.android.xposed.**
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations
-keep class io.github.neutronlyrichook.HookEntry { *; }
-keep class io.github.neutronlyrichook.HookEntry$Companion { *; }
-keepclassmembers class io.github.neutronlyrichook.** {
    native <methods>;
}
