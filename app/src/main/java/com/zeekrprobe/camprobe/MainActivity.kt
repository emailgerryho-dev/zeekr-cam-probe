package com.zeekrprobe.camprobe

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * CamProbe - 极氪车机摄像头探测器
 *
 * 三个测试，全部只用普通 CAMERA 运行时权限，不需要 Shizuku/root：
 *  1. 枚举: getCameraIdList() + 每颗摄像头的能力表(朝向/分辨率/格式/并发组合)，识别四合一合成流
 *  2. 单摄开流: 逐颗打开并实际推流 3 秒，验证「能打开」且「能出帧」
 *  3. 并发测试: 同时保持多路开启 + 多路同时推流，测独占策略
 *
 * 环视冲突测试: 先挂 R 挡唤起 360 环视，回到本 App 再点 [2]，看同一路报什么错。
 */
@Suppress("DEPRECATION")
class MainActivity : Activity() {

    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private val ui = Handler(Looper.getMainLooper())
    private val logBuf = StringBuilder()
    private val tsFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null

    companion object {
        private const val TAG = "CamProbe"
        private const val REQ_CAMERA = 1001
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        camThread = HandlerThread("cam-probe").also { it.start() }
        camHandler = Handler(camThread!!.looper)
        log("CamProbe 启动。操作顺序: [1] 枚举 -> [2] 单摄开流 -> [3] 并发 -> 导出/复制日志发回")
        log("环视冲突测试: 先挂 R 挡唤起 360 影像, 回桌面打开本 App 再点 [2]")
        ensurePermission()
    }

    override fun onDestroy() {
        super.onDestroy()
        camThread?.quitSafely()
    }

    // ---------- UI ----------

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 12, 24, 12)
        }
        fun btn(label: String, act: () -> Unit): Button {
            val b = Button(this)
            b.text = label
            b.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            b.setOnClickListener { act() }
            return b
        }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(btn("1 枚举摄像头") { runIfPermitted { enumerate() } })
        row1.addView(btn("2 单摄开流") { runIfPermitted { openEach() } })
        row1.addView(btn("3 并发测试") { runIfPermitted { concurrent() } })
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(btn("导出日志") { exportLog() })
        row2.addView(btn("复制日志") { copyLog() })
        row2.addView(btn("清空") { logBuf.clear(); logView.text = "" })
        root.addView(row1)
        root.addView(row2)
        scroll = ScrollView(this)
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
        }
        scroll.addView(logView)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun log(msg: String) {
        val line = "[${tsFmt.format(Date())}] $msg"
        logBuf.append(line).append('\n')
        Log.d(TAG, line)
        ui.post {
            logView.append(line + "\n")
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun toast(s: String) = ui.post { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    // ---------- 权限 ----------

    private fun hasCamPerm() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermission() {
        if (hasCamPerm()) log("CAMERA 权限: 已授予")
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            val ok = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            log("CAMERA 权限申请结果: ${if (ok) "已授予" else "被拒绝!!(车机可能自动拒绝, 需到设置里手动开)"}")
        }
    }

    private fun runIfPermitted(action: () -> Unit) {
        if (!hasCamPerm()) {
            toast("请先授予相机权限")
            ensurePermission()
            return
        }
        thread { try { action() } catch (t: Throwable) { log("!! 测试线程异常: $t") } }
    }

    // ---------- 1. 枚举 ----------

    private fun enumerate() {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        log("===== 设备信息 =====")
        log("MODEL=${Build.MODEL} DEVICE=${Build.DEVICE} PRODUCT=${Build.PRODUCT}")
        log("SDK=${Build.VERSION.SDK_INT} BRAND=${Build.BRAND} MANUFACTURER=${Build.MANUFACTURER}")
        log("FINGERPRINT=${Build.FINGERPRINT}")
        val ids = try { cm.cameraIdList } catch (t: Throwable) { log("!! getCameraIdList 失败: $t"); return }
        log("===== 枚举: 共 ${ids.size} 个摄像头 ${ids.joinToString(prefix="[", postfix="]")} =====")
        for (id in ids) dumpCamera(cm, id)
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val combos = cm.concurrentCameraIds
                log("===== 官方并发组合: ${combos.size} 组 =====")
                if (combos.isEmpty()) log("  (无声明)")
                for (c in combos) log("  ${c.joinToString(" + ")}")
            } catch (t: Throwable) { log("  concurrentCameraIds 读取失败: $t") }
        } else log("(SDK<30, 不支持 concurrentCameraIds)")
        log("===== 枚举结束 =====")
    }

    private fun dumpCamera(cm: CameraManager, id: String) {
        try {
            val c = cm.getCameraCharacteristics(id)
            log("----- 相机 $id -----")
            log("  朝向: ${facingStr(c.get(CameraCharacteristics.LENS_FACING))}")
            log("  硬件级别: ${hwStr(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL))}")
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            log("  capabilities: ${caps?.joinToString(", ") { capStr(it) }}")
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) { log("  !! 无 StreamConfigurationMap"); return }
            dumpSizes(map, ImageFormat.YUV_420_888, "YUV_420_888")
            dumpSizes(map, ImageFormat.JPEG, "JPEG")
            dumpSizes(map, ImageFormat.PRIVATE, "PRIVATE")
            dumpSizesSt(map)
            if (Build.VERSION.SDK_INT >= 28) {
                val phys = c.physicalCameraIds
                if (!phys.isNullOrEmpty()) log("  物理子摄: $phys")
            }
        } catch (t: Throwable) { log("  读取相机 $id 能力失败: $t") }
    }

    private fun dumpSizes(map: StreamConfigurationMap, format: Int, name: String) {
        val sizes = try { map.getOutputSizes(format) } catch (t: Throwable) { null }
        if (sizes == null) { log("  $name: (不支持)"); return }
        val sorted = sizes.sortedByDescending { it.width.toLong() * it.height }
        val top = sorted.take(4).joinToString { "${it.width}x${it.height}${compositeTag(it)}" }
        log("  $name: ${sizes.size} 种, Top: $top")
        if (format == ImageFormat.YUV_420_888 && sizes.isNotEmpty()) {
            val probe = pickYuvSize(sizes)
            if (probe != null) {
                val minDur = try { map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, probe) } catch (t: Throwable) { -1L }
                if (minDur > 0) log("    -> 开流测试将用 ${probe.width}x${probe.height}, 该尺寸上限约 ${"%.1f".format(1e9 / minDur)} fps")
            }
        }
    }

    private fun dumpSizesSt(map: StreamConfigurationMap) {
        val sizes = try { map.getOutputSizes(SurfaceTexture::class.java) } catch (t: Throwable) { null }
        if (sizes == null) { log("  SurfaceTexture: (不支持)"); return }
        val sorted = sizes.sortedByDescending { it.width.toLong() * it.height }
        val top = sorted.take(4).joinToString { "${it.width}x${it.height}${compositeTag(it)}" }
        log("  SurfaceTexture(预览): ${sizes.size} 种, Top: $top")
    }

    /** 标记疑似四合一合成流的尺寸: 极氪 7X 实测为 1280x5140(EXTERNAL 相机); 其他长条按比例>=3:1 推断 */
    private fun compositeTag(s: Size): String {
        if (s.width == 1280 && s.height == 5140) return "  <<极氪7X实测合成流尺寸>>"
        val ratio = maxOf(s.width, s.height).toFloat() / minOf(s.width, s.height)
        return if (ratio >= 3f) "  <<疑似四合一长条, 比例${"%.1f".format(ratio)}:1>>" else ""
    }

    private fun pickYuvSize(sizes: Array<Size>?): Size? {
        if (sizes == null || sizes.isEmpty()) return null
        val normal = sizes.filter { it.width <= 1920 && it.height <= 1920 }
        return (normal.maxByOrNull { it.width.toLong() * it.height }
            ?: sizes.minByOrNull { it.width.toLong() * it.height })
    }

    // ---------- 2. 单摄开流 ----------

    private fun openEach() {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val ids = cm.cameraIdList
        log("===== 单摄开流测试: ${ids.size} 个 =====")
        for (id in ids) {
            log(">>> 相机 $id")
            val r = openBlocking(cm, id)
            val dev = r.dev
            if (dev == null) { log("  打开失败: ${r.error}"); continue }
            log("  打开成功, 建会话推流 3 秒...")
            streamOne(cm, id, dev)
            try { dev.close() } catch (_: Throwable) {}
            log("  已关闭, 间隔 1s")
            Thread.sleep(1000)
        }
        log("===== 单摄开流结束 =====")
    }

    private fun streamOne(cm: CameraManager, id: String, dev: CameraDevice) {
        val chars = cm.getCameraCharacteristics(id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: run { log("  无能力表, 跳过"); return }
        val yuv = try { map.getOutputSizes(ImageFormat.YUV_420_888) } catch (t: Throwable) { null }
        if (yuv != null && yuv.isNotEmpty()) {
            val size = pickYuvSize(yuv)!!
            streamImageReader(dev, size)
        } else {
            val st = try { map.getOutputSizes(SurfaceTexture::class.java) } catch (t: Throwable) { null }
            val priv = try { map.getOutputSizes(ImageFormat.PRIVATE) } catch (t: Throwable) { null }
            val all = ((st?.toList() ?: emptyList()) + (priv?.toList() ?: emptyList()))
                .distinctBy { it.width to it.height }
            val size = all.maxByOrNull { it.width.toLong() * it.height }
            if (size == null) { log("  无 YUV 也无预览/PRIVATE 尺寸, 跳过出帧验证"); return }
            log("  无 YUV 输出(疑似合成流/私有流), 改用 SurfaceTexture 验证 ${size.width}x${size.height}")
            streamSurfaceTexture(dev, size)
        }
    }

    private fun streamImageReader(dev: CameraDevice, size: Size) {
        var reader: ImageReader? = null
        try {
            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
            val frames = AtomicInteger(0)
            reader.setOnImageAvailableListener({ r ->
                r.acquireLatestImage()?.let { it.close(); frames.incrementAndGet() }
            }, camHandler)
            stream3s(dev, reader.surface, frames)
        } catch (t: Throwable) {
            log("    ImageReader 推流异常: $t")
        } finally {
            try { reader?.close() } catch (_: Throwable) {}
        }
    }

    private fun streamSurfaceTexture(dev: CameraDevice, size: Size) {
        var st: SurfaceTexture? = null
        var surf: Surface? = null
        try {
            st = SurfaceTexture(0)
            st.setDefaultBufferSize(size.width, size.height)
            surf = Surface(st)
            val frames = AtomicInteger(0)
            st.setOnFrameAvailableListener({ frames.incrementAndGet() }, camHandler)
            stream3s(dev, surf, frames)
        } catch (t: Throwable) {
            log("    SurfaceTexture 推流异常: $t")
        } finally {
            try { st?.setOnFrameAvailableListener(null) } catch (_: Throwable) {}
            try { surf?.release() } catch (_: Throwable) {}
            try { st?.release() } catch (_: Throwable) {}
        }
    }

    private fun stream3s(dev: CameraDevice, surface: Surface, frames: AtomicInteger): Boolean {
        val latch = CountDownLatch(1)
        var session: CameraCaptureSession? = null
        var cfgErr: String? = null
        try {
            dev.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { session = s; latch.countDown() }
                override fun onConfigureFailed(s: CameraCaptureSession) { cfgErr = "onConfigureFailed"; latch.countDown() }
            }, camHandler)
        } catch (t: Throwable) { log("    建会话异常: $t"); return false }
        if (!latch.await(8, TimeUnit.SECONDS)) { log("    建会话超时(8s)"); return false }
        val s = session ?: run { log("    会话配置失败: $cfgErr"); return false }
        return try {
            val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(surface) }.build()
            frames.set(0)
            s.setRepeatingRequest(req, null, camHandler)
            Thread.sleep(3000)
            val n = frames.get()
            log("    出帧: 3秒 $n 帧 (~${"%.1f".format(n / 3.0)} fps) ${if (n > 0) "[可用]" else "[打开成功但0帧-无画面]"}")
            n > 0
        } catch (t: Throwable) {
            log("    推流异常: $t")
            false
        } finally {
            try { s.stopRepeating() } catch (_: Throwable) {}
            try { s.close() } catch (_: Throwable) {}
        }
    }

    // ---------- 3. 并发测试 ----------

    private data class Lane(val id: String, val dev: CameraDevice, val reader: ImageReader, val frames: AtomicInteger)

    private fun concurrent() {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val ids = cm.cameraIdList
        log("===== 并发测试: 共 ${ids.size} 个摄像头 =====")
        if (ids.size < 2) { log("不足 2 个摄像头, 跳过"); return }

        log("阶段A: 依次打开并保持不关, 测最大同时开启数")
        val opened = mutableListOf<Pair<String, CameraDevice>>()
        for (id in ids) {
            val r = openBlocking(cm, id)
            if (r.dev != null) {
                opened.add(id to r.dev)
                log("  + $id 打开成功 (当前同时保持 ${opened.size} 路)")
            } else {
                log("  - $id 打开失败: ${r.error}")
            }
        }
        log("阶段A结果: ${opened.size}/${ids.size} 路可同时保持开启")

        if (opened.size >= 2) {
            log("阶段B: ${opened.size} 路同时推流 3 秒")
            val lanes = mutableListOf<Lane>()
            for ((id, dev) in opened) {
                try {
                    val chars = cm.getCameraCharacteristics(id)
                    val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val yuv = try { map?.getOutputSizes(ImageFormat.YUV_420_888) } catch (t: Throwable) { null }
                    val size = pickYuvSize(yuv)
                    if (size == null) { log("  $id 无 YUV 尺寸, 并发推流跳过该路"); continue }
                    val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
                    val frames = AtomicInteger(0)
                    reader.setOnImageAvailableListener({ r2 ->
                        r2.acquireLatestImage()?.let { it.close(); frames.incrementAndGet() }
                    }, camHandler)
                    lanes.add(Lane(id, dev, reader, frames))
                } catch (t: Throwable) { log("  $id 准备失败: $t") }
            }
            val active = mutableListOf<Pair<Lane, CameraCaptureSession>>()
            for (lane in lanes) {
                val latch = CountDownLatch(1)
                var sess: CameraCaptureSession? = null
                try {
                    lane.dev.createCaptureSession(listOf(lane.reader.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) { sess = s; latch.countDown() }
                        override fun onConfigureFailed(s: CameraCaptureSession) { latch.countDown() }
                    }, camHandler)
                    if (latch.await(6, TimeUnit.SECONDS) && sess != null) {
                        active.add(lane to sess!!)
                        log("  ${lane.id} 会话 OK")
                    } else log("  ${lane.id} 会话失败")
                } catch (t: Throwable) { log("  ${lane.id} 会话异常: $t") }
            }
            for ((lane, s) in active) {
                try {
                    val req = lane.dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        .apply { addTarget(lane.reader.surface) }.build()
                    lane.frames.set(0)
                    s.setRepeatingRequest(req, null, camHandler)
                } catch (t: Throwable) { log("  ${lane.id} 推流启动异常: $t") }
            }
            Thread.sleep(3000)
            for ((lane, _) in active) log("  并发推流 ${lane.id}: ${lane.frames.get()} 帧/3s")
            active.forEach { try { it.second.stopRepeating(); it.second.close() } catch (_: Throwable) {} }
            lanes.forEach { try { it.reader.close() } catch (_: Throwable) {} }
        }
        opened.forEach { try { it.second.close() } catch (_: Throwable) {} }
        log("===== 并发测试结束 =====")
    }

    // ---------- 打开辅助 ----------

    private data class OpenResult(val dev: CameraDevice?, val error: String?)

    private fun openBlocking(cm: CameraManager, id: String, timeoutSec: Long = 8): OpenResult {
        val latch = CountDownLatch(1)
        val holder = arrayOfNulls<CameraDevice>(1)
        val err = arrayOfNulls<String>(1)
        try {
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { holder[0] = d; latch.countDown() }
                override fun onDisconnected(d: CameraDevice) {
                    err[0] = "onDisconnected(被系统断开/抢占)"
                    try { d.close() } catch (_: Throwable) {}
                    latch.countDown()
                }
                override fun onError(d: CameraDevice, error: Int) {
                    err[0] = "onError ${camErrName(error)}"
                    try { d.close() } catch (_: Throwable) {}
                    latch.countDown()
                }
            }, camHandler)
        } catch (e: CameraAccessException) {
            return OpenResult(null, "CameraAccessException ${caeReason(e.reason)}")
        } catch (e: SecurityException) {
            return OpenResult(null, "SecurityException: ${e.message}")
        } catch (t: Throwable) {
            return OpenResult(null, t.toString())
        }
        if (!latch.await(timeoutSec, TimeUnit.SECONDS)) return OpenResult(null, "打开超时 ${timeoutSec}s 无回调")
        return if (holder[0] != null) OpenResult(holder[0], null)
        else OpenResult(null, err[0] ?: "未知错误")
    }

    private fun camErrName(e: Int) = when (e) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "ERROR_CAMERA_IN_USE(1,被占用)"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "ERROR_MAX_CAMERAS_IN_USE(2,达同时开启上限)"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "ERROR_CAMERA_DISABLED(3,被策略禁用)"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "ERROR_CAMERA_DEVICE(4,设备错误)"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "ERROR_CAMERA_SERVICE(5,服务错误)"
        else -> "ERROR_$e"
    }

    private fun caeReason(r: Int) = when (r) {
        CameraAccessException.CAMERA_IN_USE -> "CAMERA_IN_USE(4,被占用)"
        CameraAccessException.MAX_CAMERAS_IN_USE -> "MAX_CAMERAS_IN_USE(5,达上限)"
        CameraAccessException.CAMERA_DISABLED -> "CAMERA_DISABLED(1,被禁用)"
        CameraAccessException.CAMERA_DISCONNECTED -> "CAMERA_DISCONNECTED(2,未连接)"
        CameraAccessException.CAMERA_ERROR -> "CAMERA_ERROR(3)"
        else -> "reason=$r"
    }

    // ---------- 能力名映射 ----------

    private fun facingStr(v: Int?) = when (v) {
        0 -> "0 FRONT(朝舱内/前置)"
        1 -> "1 BACK"
        2 -> "2 EXTERNAL(外挂/车外-极氪环视合成流就是这个)"
        null -> "null"
        else -> "未知($v)"
    }

    private fun hwStr(v: Int?) = when (v) {
        0 -> "0 LIMITED"; 1 -> "1 FULL"; 2 -> "2 LEGACY"; 3 -> "3 LEVEL_3"; 4 -> "4 EXTERNAL"
        null -> "null"; else -> "未知($v)"
    }

    private fun capStr(c: Int) = when (c) {
        0 -> "BACKWARD_COMPATIBLE"; 1 -> "MANUAL_SENSOR"; 2 -> "MANUAL_POST_PROCESSING"
        3 -> "RAW"; 4 -> "PRIVATE_REPROCESSING"; 5 -> "READ_SENSOR_SETTINGS"
        6 -> "BURST_CAPTURE"; 7 -> "YUV_REPROCESSING"; 8 -> "DEPTH_OUTPUT"
        9 -> "CONSTRAINED_HIGH_SPEED_VIDEO"; 10 -> "MOTION_TRACKING"; 11 -> "LOGICAL_MULTI_CAMERA"
        12 -> "MONOCHROME"; 13 -> "SECURE_IMAGE_DATA"; 14 -> "SYSTEM_CAMERA"
        15 -> "OFFLINE_PROCESSING"; 16 -> "ULTRA_HIGH_RESOLUTION_SENSOR"
        17 -> "REMOSAIC_REPROCESSING"; 18 -> "DYNAMIC_RANGE_TEN_BIT"
        19 -> "STREAM_USE_CASE"; 20 -> "COLOR_SPACE_PROFILES"
        else -> "cap$c"
    }

    // ---------- 日志导出 ----------

    private fun exportLog() {
        try {
            val dir = getExternalFilesDir(null) ?: filesDir
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val f = File(dir, "camprobe_$ts.txt")
            f.writeText(logBuf.toString())
            log("日志已保存: ${f.absolutePath}")
            try {
                val i = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "CamProbe 日志 $ts")
                    putExtra(Intent.EXTRA_TEXT, logBuf.toString())
                }
                startActivity(Intent.createChooser(i, "分享日志"))
            } catch (t: Throwable) {
                log("(车机无可用分享渠道, 可用[复制日志]或到上面的路径取文件)")
            }
        } catch (t: Throwable) { log("导出失败: $t") }
    }

    private fun copyLog() {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("camprobe", logBuf.toString()))
            toast("日志已复制到剪贴板")
        } catch (t: Throwable) { log("复制失败: $t") }
    }
}
