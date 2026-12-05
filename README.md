# CamProbe - 极氪车机摄像头 + 车辆数据探测器

探测车机对第三方 App 开放的硬件能力：摄像头（枚举/开流/并发）+ 车辆数据（CarService 属性）+ 传感器 + 系统信息。只需要普通权限，不需要 Shizuku / root。

## 功能

### 摄像头（需 CAMERA 运行时权限）
1. **[1 枚举摄像头]**：`getCameraIdList()` 全量枚举，逐颗 dump 朝向、各格式分辨率（YUV/JPEG/PRIVATE/SurfaceTexture），自动标记疑似四合一合成流（极氪 7X 实测为 EXTERNAL 相机的 1280x5140）
2. **[2 单摄开流]**：逐颗打开并真实推流 3 秒，以帧数验证「能打开」且「能出帧」；无 YUV 输出的相机会自动改用 SurfaceTexture 验证
3. **[3 并发测试]**：测最多同时保持几路开启、多路同时推流是否掉帧
4. **[7 预览识摄]**：全屏逐颗显示实时画面，5 秒自动切换（点屏幕立即换下一颗），顶部标注 camera ID / 朝向 / 已出帧数，4.5 秒无帧自动跳过——用来建立「camera ID ↔ 物理位置」映射
5. **环视冲突测试**：先挂 R 挡唤起 360 环视，再回本 App 点 [2]，观察报 `被占用` 还是 `达上限`

### 车辆数据

**[4 车辆数据]（框架直连）**：纯反射调 android.car，检测 CarService、列服务、读 31 项标准属性。极氪 9X 实测：全部返回「存在但需权限」（signature 级权限锁死第三方）

**[8 Shizuku车辆]（绕过权限墙）**：借 Shizuku 的 shell 身份执行 `cmd car_service get-property-value`（命令在 CarService 进程内以服务自身权限执行，不受第三方权限墙限制），批量读 31 项属性 + dump `dumpsys car_service` 前 400 行用于发现极氪自定义 vendor 属性 ID。需 Shizuku 已启动并授权本 App

**[5 传感器]**：SensorManager 全量清单，车厂自定义传感器会以非标准 type 暴露

**[6 系统信息]**：Build 指纹、全部 system features（含 `android.hardware.type.automotive` 判断）、SystemProperties 试读（含 `vendor.camera.aux.packagelist` 相机白名单属性）

## 使用

1. 安装 APK，打开后授予相机权限（若被自动拒绝，到系统设置-应用里手动开）
2. 依次点 [1]→[2]→[3]→[8]→[5]→[6]，需要确认摄像头物理位置时按 [7]
3. 点 **导出日志**（文件在 `/sdcard/Android/data/com.zeekrprobe.camprobe/files/`）或 **复制日志**，发回分析

## 版本

- **v1.3.0**：新增 [8 Shizuku车辆] 绕过第三方权限墙；预览识摄加固（相机开关移入后台线程，修复相机 2 HAL 卡死导致 ANR；无帧 4.5 秒自动跳过；实时帧数显示）
- v1.2.0：修复 CarService 连接（Car 单例复用）；单摄开流 0 帧自动重试；新增 [7 预览识摄]；测试防重入锁
- v1.1.0：增加车辆数据/传感器/系统信息探测，属性 ID 按 AOSP 源码校准
- v1.0.0：摄像头枚举/开流/并发

## 构建

APK 由本地工具链构建交付（GitHub token 缺 workflow scope，Actions 工作流暂未入库）：

```bash
sdkmanager "platforms;android-35" "build-tools;35.0.0"
gradle --no-daemon assembleDebug
# 产物: app/build/outputs/apk/debug/app-debug.apk
```

## 背景

车外摄像头在极氪车机上通过标准 Camera2 暴露（参考 [zeekr-shortcut-car](https://github.com/dts88/zeekr-shortcut-car)，EVCam 的极氪 fork）。环视鱼眼通常不是 4 颗独立相机，而是 HAL 拼好的一路「四合一合成流」。车辆属性 ID 已从 AOSP `VehiclePropertyIds` 源码校准。
