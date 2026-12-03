# CamProbe - 极氪车机摄像头探测器

探测车机上有哪些摄像头对第三方 App 开放、能否打开、能否实际出帧、能否多路并发。只需要普通相机权限，不需要 Shizuku / root。

## 安装

车机浏览器下载最新 APK：

```
https://github.com/emailgerryho-dev/zeekr-cam-probe/releases/latest/download/camprobe.apk
```

## 使用

1. 打开 App，授予相机权限（若被自动拒绝，到系统设置-应用里手动开启）
2. 点 **[1 枚举摄像头]**：列出 `getCameraIdList()` 全部摄像头及能力表（朝向、各格式分辨率、并发组合）
3. 点 **[2 单摄开流]**：逐颗打开并实际推流 3 秒，验证「能打开」且「能出帧」
4. 点 **[3 并发测试]**：测最多同时开几路、多路同时推流是否掉帧
5. **环视冲突测试**：先挂 R 挡唤起 360 环视，再回到本 App 点 [2]，观察同一路报 `ERROR_CAMERA_IN_USE` 还是 `ERROR_MAX_CAMERAS_IN_USE`
6. 点 **导出日志**（文件在 `/sdcard/Android/data/com.zeekrprobe.camprobe/files/`）或 **复制日志**，把日志发回分析

## 判读口径

- 枚举到 + 打开成功 + 3 秒有帧 = 完全可用
- 打开成功但 0 帧 = HAL 限制，需要特殊配置（合成流常见，需按私有格式处理）
- 枚举到但打开报 IN_USE / DISABLED / SecurityException = 被独占或权限墙
- 7X 上实测：车外环视是一颗 `EXTERNAL` 相机的四合一合成流，尺寸 `1280x5140`；9X 上以实际枚举为准

## 背景

车外摄像头在极氪车机上通过标准 Camera2 暴露（参考 [zeekr-shortcut-car](https://github.com/dts88/zeekr-shortcut-car)，EVCam 的极氪 fork）。环视鱼眼通常不是 4 颗独立相机，而是 HAL 拼好的一路「四合一合成流」。本探测器的识别逻辑（合并 PRIVATE/SurfaceTexture 尺寸清单、按长宽比找条带尺寸）与该项目的实测结论一致。
