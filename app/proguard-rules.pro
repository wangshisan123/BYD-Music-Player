# 保留清单中声明的组件（AGP 会自动生成对应规则，这里显式写明便于阅读）
-keep class com.cheji.music.MainActivity { *; }
-keep class com.cheji.music.PlayerService { *; }
-keep class com.cheji.music.WheelKeyService { *; }
-keep class com.cheji.music.MediaButtonReceiver { *; }
-keep class com.cheji.music.VoiceReceiver { *; }
# 模型类字段通过名称直接访问，混淆后保持一致（调试日志更可读）
-keepclassmembers class com.cheji.music.** { *; }
-dontwarn org.json.**
