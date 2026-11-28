# CameraX、Material 都自带 consumer 规则，这里只需要补少量规则。

# 保留行号便于定位崩溃
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# CameraX 内部大量通过配置键、设备兼容项（Quirk）和 OpenGL 渲染管线工作，
# R8 全量优化后录像画面可能异常（黑屏、无画面写入），整体保留不做优化
-keep class androidx.camera.** { *; }
-dontwarn androidx.camera.**

# 清单里注册的组件由 AAPT 自动 keep，无需额外规则
