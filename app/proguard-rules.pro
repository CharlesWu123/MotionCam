# CameraX、Material、ML Kit 都自带 consumer 规则，这里只需要保留少量反射用到的类。

# Kotlin 元数据（反射/序列化未使用，保留行号便于定位崩溃）
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# 清单里注册的组件由 AAPT 自动 keep，无需额外规则
