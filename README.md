# CamProbe - 极氪车机摄像头 + 车辆数据探测器

探测车机对第三方 App 开放的硬件能力：摄像头（枚举/开流/并发）+ 车辆数据（CarService 属性）+ 传感器 + 系统信息。只需要普通权限，不需要 Shizuku / root。

## 功能

### 摄像头（需 CAMERA 运行时权限）
1. **[1 枚举摄像头]**：`getCameraIdList()` 全量枚举，逐颗 dump 朝向、各格式分辨率（YUV/JPEG/PRIVATE/SurfaceTexture），自动标记疑似四合一合成流（极氪 7X 实测为 EXTERNAL 相机的 1280x5140）
2. **[2 单摄开流]**：逐颗打开并真实推流 3 秒，以帧数验证「能打开」且「能出帧」；无 YUV 输出的相机会自动改用 SurfaceTexture 验证
3. **[3 并发测试]**：测最多同时保持几路开启、多路同时推流是否掉帧
4. **环视冲突测试**：先挂 R 挡唤起 360 环视，再回本 App 点 [2]，观察报 `被占用` 还是 `达上限`

### 车辆数据（纯反射调 android.car，无需特殊权限）
**[4 车辆数据]**：
- 检测 `android.car.Car` 框架是否存在、CarService 能否连接
- 列出可用 Car 服务（property/hvac/power/drivingstate 等 15 种）
- `getPropertyList()`：对第三方可见的车辆属性清单 + 逐个读当前值
- 31 个 AOSP 标准属性 ID 逐一试读（电量、车速、门锁、车门、挡位、点火、手刹、胎压、续航、充电口、车外温度……），结果分三档：
  - `[可读]` → 直接出值（速度自动换算 km/h，电量标注 Wh，挡位/点火状态自动解码）
  - `SecurityException` → 属性存在但被权限挡住
  - `IllegalArgumentException` → 该车未实现此属性
- 订阅可见属性 5 秒，抓实时变化值

**[5 传感器]**：SensorManager 全量清单，车厂自定义传感器会以非标准 type 暴露

**[6 系统信息]**：Build 指纹、全部 system features（含 `android.hardware.type.automotive` 判断）、SystemProperties 试读（含 `vendor.camera.aux.packagelist` 相机白名单属性）

## 使用

1. 安装 APK，打开后授予相机权限（若被自动拒绝，到系统设置-应用里手动开）
2. 依次点 [1]→[2]→[3]→[4]→[5]→[6]
3. 点 **导出日志**（文件在 `/sdcard/Android/data/com.zeekrprobe.camprobe/files/`）或 **复制日志**，发回分析

## 构建

APK 由本地工具链构建交付（GitHub token 缺 workflow scope，Actions 工作流暂未入库）：

```bash
sdkmanager "platforms;android-35" "build-tools;35.0.0"
gradle --no-daemon assembleDebug
# 产物: app/build/outputs/apk/debug/app-debug.apk
```

## 背景

车外摄像头在极氪车机上通过标准 Camera2 暴露（参考 [zeekr-shortcut-car](https://github.com/dts88/zeekr-shortcut-car)，EVCam 的极氪 fork）。环视鱼眼通常不是 4 颗独立相机，而是 HAL 拼好的一路「四合一合成流」。车辆属性 ID 已从 AOSP `VehiclePropertyIds` 源码校准。
