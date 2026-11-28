# MotionCam（本地监控）

把闲置的安卓手机变成一台**纯本地**的移动侦测摄像头：实时预览、检测到物体移动自动录像、按日期回放、存满后循环覆盖最旧录像。所有数据只存在手机里，不上传任何云端。

## 功能

**监控与检测**
- 实时预览，前后镜头切换，监控时可黑屏省电（双击退出）
- 移动检测只看"画面中真正在动的物体"：
  - 忽略光线变化：开关灯、自动曝光、阴影、光斑
  - 忽略镜头轻微抖动：整幅画面一起平移不算移动
  - 弱光模式：画面变暗时自动提高阈值，减少噪点误触发
  - 按单个目标面积判断，占画面很小的物体也能触发（灵敏度 100 约为画面的 0.02%）
- 屏蔽区域：在画面上涂抹不需要检测的区域（如窗外的树、电视）
- 定时布防：每天按时间段自动开始/停止，支持跨夜
- **只识别人和宠物**（可选）：移动成立后再用本地模型（TensorFlow Lite + EfficientDet-Lite0）确认画面里有没有人、猫、狗，只有识别到才录像。识别严格程度分宽松 / 标准 / 严格三档。模型随 APK 打包，识别全程在手机本地完成，不联网

**录像**
- 只保存有移动的片段：预录 0/2/3/5 秒（默认 2 秒），移动结束后再录 1.5 秒即停止，首尾按检测时间精确裁剪；录像期间检测频率从每 200 ms 提高到每 100 ms
- 监控过程中即时落盘：移动结束或每满 60 秒就保存一段，不用停止监控就能在回放里看到
- 分辨率 480P / 720P / 1080P / 4K、帧率 10～60 帧可选，并预估 1 小时录像的体积
- 可选在录像左上角叠加时间水印

**回放与存储**
- 按日期分组的录像列表，24 小时时间轴标出每段录像的时间，上一段/下一段、逐帧查看
- 播放时可选显示红框标出移动区域（设置 → 录像 → 回放时显示检测框，默认关闭）：录像期间每 120 ms 记一条框位置（预录段也记），播放时在相邻记录之间插值，按 30 帧/秒刷新；记录时减掉了录像启动延迟，避免整段框比画面偏晚
- 缩略图在保存录像时生成，录像多时列表滚动也不卡
- 多选后批量删除、锁定、导出到相册（`Movies/本地监控`）
- 存储上限 1～100 GB 可选，也可自定义；存满后自动删除最旧的录像，锁定的录像不会被覆盖
- 手机剩余空间不足 500 MB 时也会提前覆盖

**长时间运行**
- 前台服务运行，崩溃后自动恢复监控，可开机自动恢复
- 过热保护：电池温度达到 43℃ 降到 480P / 15 帧，降到 38℃ 以下恢复
- 低电量保护：未充电且电量低于 15% 时降到 480P / 15 帧并通知，充电或回到 20% 以上恢复
- 运行日志：记录崩溃、恢复、相机重连、降画质、循环覆盖等事件，在「设置 → 长时间运行」里查看
- 未充电提醒

**其他**
- 本地提醒：检测到移动时通知栏提醒 / 振动 / 提示音（30 秒内不重复）
- 局域网查看：同一 Wi-Fi 下用浏览器打开 `http://手机IP:8080`，输入访问码后可看实时画面和回放；只接受局域网地址访问，连续输错 5 次后按 IP 锁定
- 应用锁：4～8 位数字 PIN，离开 App 超过 1 分钟后需要重新输入；连续输错 5 次锁定 30 秒，之后每次翻倍，最长 1 小时
- 关于：设置页底部显示版本号、versionCode 和构建时间，点一下可复制版本信息

## 环境要求

- 安卓 7.0（API 24）及以上，目标 API 34
- 构建：JDK 17、Android SDK（compileSdk 34），Gradle 8.7 / AGP 8.5.2 / Kotlin 1.9.24（由 Gradle Wrapper 自动下载）

## 构建与安装

```bash
git clone https://github.com/CharlesWu123/MotionCam.git
cd MotionCam

# 指定 Android SDK 路径（二选一）
echo "sdk.dir=/path/to/android-sdk" > local.properties
# 或 export ANDROID_HOME=/path/to/android-sdk

./gradlew assembleDebug
```

生成的 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`，安装方式：

- 手机打开 USB 调试后执行 `adb install -r app/build/outputs/apk/debug/app-debug.apk`
- 或把 APK 传到手机上直接点开安装

运行单元测试（移动检测算法、运动框换算、PIN 锁定）：

```bash
./gradlew testDebugUnitTest
```

### 发布新版本（GitHub Actions）

推送到 `main` 时会自动跑单元测试并打包 APK（在 Actions 页面的 Artifacts 里下载）。推送 `v*` 标签时还会自动创建 Release 并附上 APK：

```bash
# 先在 app/build.gradle.kts 里递增 versionCode 和 versionName，
# 再到 CHANGELOG.md 里加一节「## v1.1.1」写清这个版本改了什么
git tag v1.1 && git push origin v1.1
```

Release 说明由 CI 从 `CHANGELOG.md` 里取与标签同名的一节，再自动附上安装方法和 APK 的 SHA-256。没写这一节时会退回列出上一个标签以来的提交记录，并给出警告。

补写或修改已有版本的说明：直接改 `CHANGELOG.md` 后执行 `gh release edit <标签> --notes-file <文件>`，或到 Releases 页面手动编辑。

发版必须使用固定的正式签名密钥，否则用户无法覆盖安装旧版本。首次配置：

```bash
# 1. 生成密钥（只需一次，务必备份 .jks 文件和密码，丢失后用户只能卸载重装）
keytool -genkeypair -v -keystore motioncam-release.jks -alias motioncam \
  -keyalg RSA -keysize 2048 -validity 36500

# 2. 在 GitHub 仓库 Settings → Secrets and variables → Actions 中添加：
#    KEYSTORE_BASE64       base64 -i motioncam-release.jks 的输出
#    SIGNING_STORE_PASSWORD  密钥库密码
#    SIGNING_KEY_ALIAS       motioncam
#    SIGNING_KEY_PASSWORD    密钥密码
```

本地打 release 包时，在项目根目录新建 `keystore.properties`（已在 `.gitignore` 中，不会提交）：

```properties
storeFile=motioncam-release.jks
storePassword=...
keyAlias=motioncam
keyPassword=...
```

没有配置密钥时，本地 `assembleRelease` 会退回 debug 签名。

> 从 v1.0 升级：v1.0 使用的是 debug 签名，换成正式签名后，需要先卸载 v1.0 再安装新版本。卸载会删除录像，请先把需要保留的录像导出到相册。

## 使用建议

1. 首次打开授予相机、麦克风、通知权限，点「开始监控」。
2. 长时间监控请接上充电器，并在设置里开启「允许后台运行（忽略电池优化）」。
3. 需要开机自动恢复时，授予「显示在其他应用上层」权限。华为 / 荣耀手机还需在「设置 → 应用和服务 → 应用启动管理」中把本应用改为手动管理，并打开自启动和后台活动。
4. 录像存放在应用私有目录 `Android/data/com.local.motioncam/files/Movies`，卸载应用会一并删除。需要长期保留的录像请先导出到相册。

## 移动检测原理

检测在 `MotionAnalyzer.kt` 中实现，平时每 200 ms 分析一帧，录像期间每 100 ms 一帧：

1. 把亮度图按块平均缩到 160×120 降噪。
2. **镜头抖动过滤**：在 ±8 格范围内搜索与上一帧最吻合的整体平移（归一化互相关）。如果整幅画面平移后高度吻合、且比不平移时明显更吻合，判定为镜头抖动，这一帧不做判定。
3. **光照补偿**：与缓慢更新的背景模型比较前，先按全局亮度比例补偿（开关灯、自动曝光）。
4. **弱光模式**：平均亮度低于 40（0～255）时把差分阈值放大 1.8 倍，高于 50 时恢复。
5. **阴影 / 光斑过滤**：变化的格子如果 3×3 邻域的明暗比例一致，说明纹理还在、只是变亮变暗，视为光照；墙面等无纹理区域改用色度判断。
6. **帧间运动**：只有既不同于背景、又相对上一帧在动的区域才算移动物体。停下的物体会很快融入背景，不会一直触发录像。
7. 前景格子做 8 连通聚类，最大目标面积超过阈值、且连续 2 帧成立才判定为移动，同时记录该目标的外接框。

## 识别人和宠物

开启「设置 → 移动检测 → 只识别人和宠物」后，移动成立的那一帧会再交给本地模型确认，最多每 400 ms 一次：

1. 相机帧（YUV_420_888）按旋转角度转正，等比缩放后居中放进 320×320 输入图，空白处填灰（letterbox），直接写进模型输入缓冲，不经过 Bitmap。
2. EfficientDet-Lite0 推理，得到 25 个候选框的类别与得分，只保留人（person）、猫（cat）、狗（dog），且得分高于阈值（宽松 30% / 标准 50% / 严格 70%）的目标。
3. 识别到目标才触发录像，并在运行日志里记一条 `[识别] 识别到人 62%`；主界面顶部会实时显示最近一次识别结果。

模型和标签在 `app/src/main/assets/`（`efficientdet_lite0.tflite`、`coco_labels.txt`），随 APK 打包，运行时不联网。模型加载失败时自动退回纯移动检测，不会因为识别不可用而漏录。

APK 因此从约 5.7 MB 增加到约 15.8 MB（模型 4.4 MB，TensorFlow Lite 运行库 arm64 + armv7 共 5.6 MB）。只想瘦身的话，可以在 `app/build.gradle.kts` 里去掉 `armeabi-v7a`，再省约 2.2 MB。

## 项目结构

```
app/src/main/java/com/local/motioncam/
├── MainActivity.kt        实时预览、开始/停止监控、屏蔽区域、黑屏
├── MonitorService.kt      前台服务：相机绑定、检测、录像调度、过热与低电量保护
├── MotionAnalyzer.kt      移动检测算法
├── ObjectDetector.kt      本地识别（TensorFlow Lite，只识别人/猫/狗）
├── Letterbox.kt           识别输入的等比缩放与灰边换算
├── EventRecorder.kt       预录分段、事件录像、首尾裁剪、按时切段、运动框记录
├── ClipMerger.kt          片段无损拼接与裁剪（MediaExtractor / MediaMuxer）
├── ClipStore.kt           录像存储、循环覆盖、锁定、导出到相册
├── ClipMeta.kt            每段录像的缩略图和运动框记录（同名 .jpg / .json）
├── BoxMapper.kt           运动框从分析画面到录像画面的坐标换算
├── ClipListActivity.kt    回放列表：按日期分组、多选删除/锁定/导出
├── PlayerActivity.kt      播放器：运动框叠加、上一段/下一段、逐帧
├── SettingsActivity.kt    设置界面
├── Settings.kt            设置项与码率、体积估算
├── LanServer.kt           局域网查看 HTTP 服务（实时 MJPEG、回放、登录限速）
├── RunLog.kt              运行日志
├── Alerts.kt              本地提醒
├── Watermark.kt           时间水印
└── ...
```

## 隐私

- 不申请任何云端账号，不包含统计或广告 SDK，录像只写入本机存储。
- 人/宠物识别用的是打包在 APK 内的 TensorFlow Lite 模型，推理全部在手机本地完成，不上传画面，也不会在后台下载模型。
- `INTERNET` 权限仅用于局域网查看，该功能默认关闭；开启后只响应局域网地址，并需要访问码。
- 请遵守当地法律，不要在未告知的情况下拍摄他人。

## License

[MIT](LICENSE)
