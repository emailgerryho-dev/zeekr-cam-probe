package com.zeekrprobe.camprobe

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.SensorManager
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
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceTexture
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import rikka.shizuku.Shizuku

/**
 * CamProbe - 极氪车机摄像头 + 车辆数据探测器
 *
 * 摄像头(普通 CAMERA 权限):
 *  [1] 枚举  [2] 单摄开流(0帧自动重试)  [3] 并发测试  [7] 预览识摄(全屏逐颗看画面)
 * 车辆数据(纯反射 android.car, Car 单例复用):
 *  [4] 框架直连(被极氪 signature 权限挡)  [8] Shizuku shell 绕过权限墙
 *  [5] 传感器  [6] 系统信息
 */
@Suppress("DEPRECATION")
class MainActivity : Activity() {

    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private var mainRoot: View? = null
    private val ui = Handler(Looper.getMainLooper())
    private val logBuf = StringBuilder()
    private val tsFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val busy = AtomicBoolean(false)

    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null

    // 预览识摄
    private var previewActive = false
    private var previewIds = listOf<String>()
    private var previewIdx = -1
    private var previewTex: TextureView? = null
    private var previewInfo: TextView? = null
    private var previewDev: CameraDevice? = null
    private var previewSession: CameraCaptureSession? = null
    private var previewPending: Pair<String, CameraDevice>? = null
    private val previewAdvance = Runnable { nextPreview() }
    private var previewToken = 0
    private val previewFrames = AtomicInteger(0)
    private var previewFacing = ""
    private var watchdog: Runnable? = null
    private val ticker = object : Runnable {
        override fun run() {
            if (!previewActive) return
            val id = previewIds.getOrNull(previewIdx) ?: "?"
            previewInfo?.text = "相机 $id | $previewFacing | ${previewIdx + 1}/${previewIds.size} | 已出帧 ${previewFrames.get()}\n点屏幕=下一颗, 5秒自动切换, 4.5秒无帧自动跳过"
            ui.postDelayed(this, 1000)
        }
    }

    // Shizuku 授权结果
    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { req, grant ->
        if (req == REQ_SHIZUKU) {
            if (grant == PackageManager.PERMISSION_GRANTED) {
                log("Shizuku 已授权")
                runGuarded { probeCarShell() }
            } else log("Shizuku 授权被拒绝")
        }
    }

    // Car 连接单例
    private var carObj: Any? = null

    companion object {
        private const val TAG = "CamProbe"
        private const val REQ_CAMERA = 1001
        private const val REQ_SHIZUKU = 1002

        // AOSP VehiclePropertyIds (十进制, 已对源码校准)
        private val KNOWN_PROPS = listOf(
            "INFO_VIN" to 286261504,
            "INFO_MAKE(品牌)" to 286261505,
            "INFO_MODEL(型号)" to 286261506,
            "INFO_MODEL_YEAR(年款)" to 289407235,
            "INFO_FUEL_CAPACITY(油箱容量ml)" to 291504388,
            "INFO_FUEL_TYPE" to 289472773,
            "INFO_EV_BATTERY_CAPACITY(电池容量Wh)" to 291504390,
            "INFO_EV_CONNECTOR_TYPE" to 289472775,
            "PERF_ODOMETER(总里程km)" to 291504644,
            "PERF_VEHICLE_SPEED(车速m/s)" to 291504647,
            "PERF_STEERING_ANGLE(方向盘角)" to 291504649,
            "FUEL_LEVEL(油量ml)" to 291504903,
            "FUEL_LEVEL_LOW(低油量)" to 287310853,
            "EV_BATTERY_LEVEL(电池电量Wh)" to 291504905,
            "EV_BATTERY_INSTANTANEOUS_CHARGE_RATE(瞬时充电功率)" to 291504908,
            "RANGE_REMAINING(剩余续航m)" to 291504904,
            "DOOR_LOCK(车门锁)" to 371198722,
            "DOOR_POS(车门位置)" to 373295872,
            "GEAR_SELECTION(挡位)" to 289408000,
            "CURRENT_GEAR(当前挡)" to 289408001,
            "IGNITION_STATE(点火状态)" to 289408009,
            "PARKING_BRAKE_ON(手刹)" to 287310850,
            "ABS_ACTIVE" to 287310858,
            "TIRE_PRESSURE(胎压kPa)" to 392168201,
            "ENGINE_OIL_LEVEL(机油位)" to 289407747,
            "ENGINE_COOLANT_TEMP(冷却液温)" to 291504897,
            "EV_CHARGE_PORT_OPEN(充电口开)" to 287310602,
            "EV_CHARGE_PORT_CONNECTED(充电枪插)" to 287310603,
            "FUEL_DOOR_OPEN(油箱盖)" to 287310600,
            "NIGHT_MODE(夜模式)" to 287310855,
            "ENV_OUTSIDE_TEMPERATURE(车外温度)" to 291505923
        )

        private val PROP_NAME = KNOWN_PROPS.associate { (n, id) -> id to n }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        camThread = HandlerThread("cam-probe").also { it.start() }
        camHandler = Handler(camThread!!.looper)
        try { Shizuku.addRequestPermissionResultListener(shizukuPermListener) } catch (_: Throwable) {}
        log("CamProbe v1.4.1 启动 (platform-key 签名版, 已修复 ShizukuProvider 闪退)")
        log("摄像头: [1]枚举 [2]开流 [3]并发 [7]预览识摄 | 车辆: [4]车辆数据(含权限矩阵) [8]Shizuku | [5]传感器 [6]系统信息")
        dumpLastCrash()
        ensurePermission()
    }

    override fun onDestroy() {
        super.onDestroy()
        previewActive = false
        camThread?.quitSafely()
    }

    private fun dumpLastCrash() {
        try {
            val dir = getExternalFilesDir(null) ?: filesDir
            val f = File(dir, "camprobe_crash.txt")
            if (f.exists()) {
                log("===== 检测到上次崩溃堆栈(请把这段发给我) =====")
                log(f.readText().take(4000))
                log("===== 崩溃堆栈结束 =====")
                f.delete()
            }
        } catch (_: Throwable) {
        }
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
        row1.addView(btn("1 枚举摄像头") { runCamTest { enumerate() } })
        row1.addView(btn("2 单摄开流") { runCamTest { openEach() } })
        row1.addView(btn("3 并发测试") { runCamTest { concurrent() } })
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(btn("4 车辆数据") { runGuarded { probeCar() } })
        row2.addView(btn("8 Shizuku车辆") { runGuarded { probeCarShell() } })
        row2.addView(btn("5 传感器") { runGuarded { probeSensors() } })
        row2.addView(btn("6 系统信息") { runGuarded { probeSystem() } })
        val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row3.addView(btn("7 预览识摄") { startPreviewMode() })
        row3.addView(btn("导出日志") { exportLog() })
        row3.addView(btn("复制日志") { copyLog() })
        row3.addView(btn("清空") { logBuf.clear(); logView.text = "" })
        root.addView(row1)
        root.addView(row2)
        root.addView(row3)
        scroll = ScrollView(this)
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
        }
        scroll.addView(logView)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        mainRoot = root
        setContentView(root)
    }

    private fun log(msg: String) {
        val line = "[${tsFmt.format(Date())}] $msg"
        logBuf.append(line).append('\n')
        Log.d(TAG, line)
        ui.post {
            if (::logView.isInitialized) {
                logView.append(line + "\n")
                scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }
    }

    private fun toast(s: String) = ui.post { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    private fun runGuarded(action: () -> Unit) {
        if (!busy.compareAndSet(false, true)) { toast("测试进行中, 请稍候"); return }
        thread {
            try { action() } catch (t: Throwable) { log("!! 线程异常: $t") }
            finally { busy.set(false) }
        }
    }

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

    private fun runCamTest(action: () -> Unit) {
        if (!hasCamPerm()) { toast("请先授予相机权限"); ensurePermission(); return }
        runGuarded(action)
    }

    // ---------- 1. 枚举摄像头 ----------

    private fun enumerate() {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        log("===== 摄像头枚举 =====")
        val ids = try { cm.cameraIdList } catch (t: Throwable) { log("!! getCameraIdList 失败: $t"); return }
        log("共 ${ids.size} 个摄像头 ${ids.joinToString(prefix = "[", postfix = "]")}")
        for (id in ids) dumpCamera(cm, id)
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val combos = cm.concurrentCameraIds
                log("官方并发组合: ${combos.size} 组")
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
                if (minDur > 0) log("    -> 开流将用 ${probe.width}x${probe.height}, 上限约 ${"%.1f".format(1e9 / minDur)} fps")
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

    // ---------- 2. 单摄开流(0帧自动重试) ----------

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
            streamImageReader(dev, pickYuvSize(yuv)!!)
        } else {
            val st = try { map.getOutputSizes(SurfaceTexture::class.java) } catch (t: Throwable) { null }
            val priv = try { map.getOutputSizes(ImageFormat.PRIVATE) } catch (t: Throwable) { null }
            val all = ((st?.toList() ?: emptyList()) + (priv?.toList() ?: emptyList()))
                .distinctBy { it.width to it.height }
            val size = all.maxByOrNull { it.width.toLong() * it.height }
            if (size == null) { log("  无 YUV 也无预览/PRIVATE 尺寸, 跳过"); return }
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
            val ok = stream3s(dev, reader.surface, frames)
            if (!ok) {
                log("    1秒后自动重试...")
                Thread.sleep(1000)
                stream3s(dev, reader.surface, frames)
            }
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
            val ok = stream3s(dev, surf, frames)
            if (!ok) {
                log("    1秒后自动重试...")
                Thread.sleep(1000)
                stream3s(dev, surf, frames)
            }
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
                    if (size == null) { log("  $id 无 YUV 尺寸, 跳过该路"); continue }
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

    // ---------- 7. 预览识摄(v1.3 加固: 开关相机全在后台线程, 无帧看门狗) ----------

    private fun startPreviewMode() {
        if (!hasCamPerm()) { toast("请先授予相机权限"); ensurePermission(); return }
        if (!busy.compareAndSet(false, true)) { toast("测试进行中, 请稍候"); return }
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        previewIds = try { cm.cameraIdList.toList() } catch (t: Throwable) { emptyList() }
        if (previewIds.isEmpty()) { toast("未发现摄像头"); busy.set(false); return }
        previewActive = true
        previewIdx = -1
        previewFrames.set(0)
        val root = FrameLayout(this)
        val tv = TextureView(this)
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                previewPending?.let { (id, d) -> previewPending = null; doStartPreview(id, d) }
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) { previewFrames.incrementAndGet() }
        }
        root.addView(tv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val info = TextView(this).apply {
            textSize = 22f
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            setPadding(32, 16, 32, 16)
        }
        root.addView(info, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        val btnExit = Button(this).apply { text = "退出预览" }
        btnExit.setOnClickListener { stopPreviewMode() }
        root.addView(btnExit, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
        root.setOnClickListener { if (previewActive) nextPreview() }
        previewTex = tv
        previewInfo = info
        setContentView(root)
        ui.post(ticker)
        nextPreview()
    }

    private fun nextPreview() {
        if (!previewActive) return
        ui.removeCallbacks(previewAdvance)
        watchdog?.let { ui.removeCallbacks(it) }
        val token = ++previewToken
        previewIdx++
        if (previewIdx >= previewIds.size) previewIdx = 0
        val id = previewIds[previewIdx]
        previewFrames.set(0)
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        previewFacing = try { facingStr(cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)) } catch (t: Throwable) { "?" }
        previewInfo?.text = "相机 $id | $previewFacing | ${previewIdx + 1}/${previewIds.size} | 打开中...\n点屏幕=下一颗, 5秒自动切换, 4.5秒无帧自动跳过"
        log("预览: 切换到相机 $id")
        // 关闭上一颗 + 打开下一颗, 全部在后台线程(UI线程绝不碰 close/open)
        camHandler?.post {
            closePreviewDeviceSync()
            if (!previewActive || token != previewToken) return@post
            try {
                cm.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(d: CameraDevice) {
                        if (!previewActive || token != previewToken) { thread { try { d.close() } catch (_: Throwable) {} }; return }
                        previewDev = d
                        ui.post {
                            if (!previewActive || token != previewToken) { thread { try { d.close() } catch (_: Throwable) {} }; return@post }
                            val tv2 = previewTex
                            if (tv2 != null && tv2.isAvailable) doStartPreview(id, d) else previewPending = id to d
                        }
                    }
                    override fun onDisconnected(d: CameraDevice) { thread { try { d.close() } catch (_: Throwable) {} } }
                    override fun onError(d: CameraDevice, e: Int) {
                        thread { try { d.close() } catch (_: Throwable) {} }
                        log("预览: 相机 $id 打开失败 ${camErrName(e)}")
                    }
                }, camHandler)
            } catch (t: Throwable) { log("预览: 相机 $id openCamera 异常: $t") }
        }
        // 无帧看门狗: 4.5秒还0帧(共享相机/HAL卡死)自动跳过
        val wd = Runnable {
            if (previewActive && token == previewToken && previewFrames.get() == 0) {
                log("预览: 相机 $id 4.5秒无帧(被系统占用或HAL卡死), 自动跳过")
                nextPreview()
            }
        }
        watchdog = wd
        ui.postDelayed(wd, 4500)
        ui.postDelayed(previewAdvance, 5000)
    }

    private fun pickPreviewSize(sizes: Array<Size>?): Size {
        if (sizes == null || sizes.isEmpty()) return Size(1280, 720)
        val normal = sizes.filter { it.width <= 1920 && it.height <= 1920 }
        return (normal.maxByOrNull { it.width.toLong() * it.height }
            ?: sizes.maxByOrNull { it.width.toLong() * it.height })!!
    }

    private fun doStartPreview(id: String, dev: CameraDevice) {
        val tv = previewTex ?: return
        val st = tv.surfaceTexture ?: return
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val map = cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = try { map?.getOutputSizes(SurfaceTexture::class.java) } catch (t: Throwable) { null }
            val size = pickPreviewSize(sizes)
            st.setDefaultBufferSize(size.width, size.height)
            val surface = Surface(st)
            dev.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (!previewActive) { try { s.close() } catch (_: Throwable) {}; return }
                    previewSession = s
                    try {
                        val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(surface) }.build()
                        s.setRepeatingRequest(req, null, camHandler)
                        log("预览: 相机 $id 开始推流 ${size.width}x${size.height}")
                    } catch (t: Throwable) { log("预览: 推流失败 $t") }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { log("预览: 相机 $id 会话配置失败") }
            }, camHandler)
        } catch (t: Throwable) { log("预览: 建会话异常 $t") }
    }

    // 后台线程专用: close 可能因 HAL 卡死而阻塞, 单开线程 + 2.5s 超时放弃
    private fun closePreviewDeviceSync() {
        val s = previewSession; previewSession = null
        val d = previewDev; previewDev = null
        previewPending = null
        try { s?.stopRepeating() } catch (_: Throwable) {}
        try { s?.close() } catch (_: Throwable) {}
        if (d != null) {
            val t = thread { try { d.close() } catch (_: Throwable) {} }
            try {
                t.join(2500)
                if (t.isAlive) log("预览: 相机关闭超时2.5s(HAL卡死), 放弃句柄继续(不影响切换)")
            } catch (_: Throwable) {}
        }
    }

    private fun stopPreviewMode() {
        previewActive = false
        previewToken++
        ui.removeCallbacks(previewAdvance)
        watchdog?.let { ui.removeCallbacks(it) }
        ui.removeCallbacks(ticker)
        thread { closePreviewDeviceSync() }
        previewTex = null
        previewInfo = null
        mainRoot?.let { setContentView(it) }
        busy.set(false)
        log("退出预览")
    }

    // ---------- 8. 车辆数据(Shizuku shell, 绕过第三方权限墙) ----------

    private fun shExec(cmd: Array<String>, timeoutMs: Long = 8000, maxLines: Int = 200): String {
        return try {
            val m = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java, Array<String>::class.java, String::class.java
            )
            m.isAccessible = true
            val p = m.invoke(null, cmd, null, null) as Process
            val out = StringBuilder()
            val err = StringBuilder()
            val t1 = thread(isDaemon = true) {
                try {
                    val r = p.inputStream.bufferedReader()
                    var n = 0
                    while (n < maxLines) { val line = r.readLine() ?: break; out.append(line).append('\n'); n++ }
                } catch (_: Throwable) {}
            }
            val t2 = thread(isDaemon = true) {
                try {
                    val r = p.errorStream.bufferedReader()
                    var n = 0
                    while (n < 60) { val line = r.readLine() ?: break; err.append(line).append('\n'); n++ }
                } catch (_: Throwable) {}
            }
            t1.join(timeoutMs)
            if (t1.isAlive) out.append("[超时截断]")
            try { p.destroy() } catch (_: Throwable) {}
            t2.join(500)
            (out.toString() + if (err.isNotBlank()) "\n[stderr] $err" else "").trim()
        } catch (t: Throwable) { "EXEC_FAIL: $t" }
    }

    private fun probeCarShell() {
        log("===== 车辆数据(Shizuku shell) =====")
        val ping = try { Shizuku.pingBinder() } catch (t: Throwable) { false }
        if (!ping) {
            log("[X] Shizuku 未运行或未安装 — 请先在车机打开 Shizuku 并启动服务")
            return
        }
        val shzUid = try { Shizuku.getUid() } catch (t: Throwable) { -1 }
        val shzVer = try { Shizuku.getVersion() } catch (t: Throwable) { -1 }
        log("[OK] Shizuku 在运行, 服务uid=$shzUid 版本=$shzVer")
        val granted = try { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED } catch (t: Throwable) { false }
        if (!granted) {
            log("请求 Shizuku 授权中...(请在弹窗点允许/始终允许, 授权后请再按一次本按钮)")
            ui.post { try { Shizuku.requestPermission(REQ_SHIZUKU) } catch (t: Throwable) { log("授权请求失败: $t") } }
            return
        }
        log("[OK] Shizuku 已授权, 以 shell 身份执行 car_service 命令(服务自身权限, 不受第三方权限墙限制)")

        val help = shExec(arrayOf("cmd", "car_service"), 8000, 100)
        log("[*] cmd car_service 帮助/输出:\n${help.take(1500)}")

        val test = shExec(arrayOf("cmd", "car_service", "get-property-value", "291504647", "0"))
        log("[*] 试读 车速PERF_VEHICLE_SPEED(291504647): ${test.take(200)}")
        val useDumpsys = test.isBlank() || test.contains("Unknown", true) || test.contains("usage:", true)
        if (useDumpsys) log("[*] cmd 形态不可用, 改用 dumpsys car_service get-property-value")

        fun cmdFor(pid: Int) = if (useDumpsys)
            arrayOf("dumpsys", "car_service", "get-property-value", pid.toString(), "0")
        else
            arrayOf("cmd", "car_service", "get-property-value", pid.toString(), "0")

        log("[*] 31 项标准属性批量读取(电量/车速/门锁/点火/胎压...):")
        var ok = 0; var fail = 0
        for ((name, pid) in KNOWN_PROPS) {
            val outStr = shExec(cmdFor(pid), 8000, 20)
            val oneLine = outStr.replace('\n', ' ').take(160)
            if (outStr.contains("CarPropertyValue", true) || outStr.contains("mValue", true) || outStr.contains("value", true)) {
                log("  [有值] $name: $oneLine"); ok++
            } else {
                log("  [无值] $name: $oneLine"); fail++
            }
        }
        log("[*] 汇总: 有值 $ok 项, 无值/异常 $fail 项")

        log("[*] dumpsys car_service 前400行(找极氪自定义 vendor 属性ID, 如锁车/哨兵/充电状态):")
        val dump = shExec(arrayOf("sh", "-c", "dumpsys car_service | head -400"), 20000, 420)
        log(dump.ifBlank { "(空)" })
        log("===== shell 探测结束, 请导出日志发回 =====")
    }

    // ---------- 4. 车辆数据探测 ----------

    private fun rootCause(t: Throwable): Throwable {
        var c = t
        while (c is InvocationTargetException && c.targetException != null) c = c.targetException!!
        return c
    }

    private fun propName(pid: Int) = PROP_NAME[pid] ?: "PROP_$pid"

    private fun getOrConnectCar(carClass: Class<*>): Any? {
        val existing = carObj
        if (existing != null) {
            try {
                if (carClass.getMethod("isConnected").invoke(existing) as Boolean) {
                    log("[OK] 复用已连接的 CarService")
                    return existing
                }
            } catch (_: Throwable) {}
        }
        val car: Any = existing ?: try {
            carClass.getMethod("createCar", Context::class.java).invoke(null, applicationContext)
                .also { carObj = it }
        } catch (t: Throwable) {
            log("[X] createCar 失败: ${rootCause(t).javaClass.simpleName}: ${rootCause(t).message?.take(100)}")
            return null
        }
        try {
            carClass.getMethod("connect").invoke(car)
        } catch (t: Throwable) {
            val r = rootCause(t)
            if (r is IllegalStateException && (r.message ?: "").contains("already connected", true)) {
                log("  (Car 已在连接中, 直接等待)")
            } else {
                log("  connect 异常: ${r.javaClass.simpleName}: ${r.message?.take(80)}")
            }
        }
        val isConn = carClass.getMethod("isConnected")
        var i = 0
        while (i < 50) {
            try { if (isConn.invoke(car) as Boolean) { log("[OK] CarService 已连接"); return car } } catch (_: Throwable) {}
            Thread.sleep(200); i++
        }
        log("[X] CarService 连接 10s 超时 -> 框架存在但服务不可用")
        carObj = null
        return null
    }

    private fun probeCar() {
        log("===== 车辆数据探测 =====")

        // 平台签名权限授予矩阵(test-keys ROM + platform key 签名 -> 应全部授予)
        val carPerms = listOf(
            "android.car.permission.CAR_INFO",
            "android.car.permission.CAR_SPEED",
            "android.car.permission.CAR_MILEAGE",
            "android.car.permission.CAR_ENGINE_DETAILED",
            "android.car.permission.CAR_ENERGY",
            "android.car.permission.CAR_ENERGY_PORTS",
            "android.car.permission.CAR_EXTERIOR_ENVIRONMENT",
            "android.car.permission.CAR_EXTERIOR_LIGHTS",
            "android.car.permission.CAR_POWERTRAIN",
            "android.car.permission.CAR_TIRES",
            "android.car.permission.CAR_DYNAMICS_STATE",
            "android.car.permission.CAR_DRIVING_STATE",
            "android.car.permission.CAR_UX_RESTRICTIONS",
            "android.car.permission.CONTROL_CAR_DOORS",
            "android.car.permission.CONTROL_CAR_CLIMATE",
            "android.car.permission.CONTROL_CAR_EXTERIOR_LIGHTS",
            "android.car.permission.CAR_CABIN",
            "android.car.permission.CAR_HVAC",
            "android.car.permission.CAR_VENDOR_EXTENSION"
        )
        var grantedCnt = 0
        log("[*] car 权限授予矩阵(平台签名判定):")
        for (p in carPerms) {
            val g = try { checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED } catch (t: Throwable) { false }
            if (g) grantedCnt++
            log("  ${if (g) "[已授予]" else "[未授予]"} ${p.removePrefix("android.car.permission.")}")
        }
        log("[*] 已授予 $grantedCnt/${carPerms.size}  (若全为0 -> 极氪平台证书非AOSP默认platform key, 需走adb备用路线)")

        // 枚举系统中车/极氪相关自定义权限, 供下一版声明
        try {
            val allPerms = mutableListOf<android.content.pm.PermissionInfo>()
            for (grp in packageManager.getAllPermissionGroups(0)) {
                try { allPerms.addAll(packageManager.queryPermissionsByGroup(grp.name, 0)) } catch (_: Throwable) {}
            }
            try { allPerms.addAll(packageManager.queryPermissionsByGroup(null, 0)) } catch (_: Throwable) {}
            val interesting = allPerms.filter {
                val n = it.name.lowercase(Locale.US)
                n.contains("car") || n.contains("zeekr") || n.contains("vehicle")
            }.distinctBy { it.name }.sortedBy { it.name }
            log("[*] 系统中车相关权限定义 ${interesting.size} 个(前60):")
            for (pi in interesting.take(60)) {
                val g = try { checkSelfPermission(pi.name) == PackageManager.PERMISSION_GRANTED } catch (t: Throwable) { false }
                log("  ${if (g) "[已授予]" else "[未授予]"} ${pi.name} prot=${pi.protectionLevel}")
            }
        } catch (t: Throwable) { log("  权限枚举失败: $t") }

        val carClass = try {
            Class.forName("android.car.Car")
        } catch (t: Throwable) {
            log("[X] android.car.Car 类不存在 -> 非标准 AAOS 或 Car 框架未装载(可尝试云端 API 方案)")
            return
        }
        log("[OK] android.car.Car 类存在")

        val car = getOrConnectCar(carClass) ?: return

        try {
            val getMgr = carClass.getMethod("getCarManager", String::class.java)
            val services = listOf(
                "property", "info", "hvac", "sensor", "audio", "power", "package",
                "drivingstate", "uxrestriction", "diagnostic", "occupant_awareness",
                "media", "navigation", "projection", "watchdog"
            )
            val found = mutableListOf<String>()
            for (s in services) {
                val m = try { getMgr.invoke(car, s) } catch (t: Throwable) { null }
                if (m != null) found.add("$s(${m.javaClass.simpleName})")
            }
            log("[*] 可用 Car 服务: ${if (found.isEmpty()) "无" else found.joinToString(", ")}")

            val cpm = try { getMgr.invoke(car, "property") } catch (t: Throwable) { null }
            if (cpm == null) { log("[X] 无 property 服务"); return }
            val cpmClass = Class.forName("android.car.hardware.property.CarPropertyManager")

            val configs: List<*>? = try {
                cpmClass.getMethod("getPropertyList").invoke(cpm) as List<*>
            } catch (t: Throwable) {
                log("[X] getPropertyList 失败: ${rootCause(t).message?.take(100)}"); null
            }
            log("[*] 对第三方可见属性(getPropertyList): ${configs?.size ?: 0} 个")

            val cfgClass = Class.forName("android.car.hardware.CarPropertyConfig")
            val mId = cfgClass.getMethod("getPropertyId")
            val mAccess = cfgClass.getMethod("getAccess")
            val mMode = cfgClass.getMethod("getChangeMode")
            val mAreaIds = cfgClass.getMethod("getAreaIds")
            val visibleIds = mutableSetOf<Int>()
            if (configs != null) {
                for (cfg in configs) {
                    cfg ?: continue
                    val pid = mId.invoke(cfg) as Int
                    visibleIds.add(pid)
                    val areas = try { (mAreaIds.invoke(cfg) as IntArray).toList() } catch (t: Throwable) { listOf(0) }
                    log("  可见属性 ${propName(pid)} id=$pid(0x${Integer.toHexString(pid)}) access=${mAccess.invoke(cfg)} mode=${mMode.invoke(cfg)} areas=${areas.take(8)}")
                    for (a in areas.take(3)) readProp(cpmClass, cpm, pid, a, "    ")
                }
            }

            log("[*] 标准属性探测(电量/车速/门锁等 31 项):")
            for ((name, pid) in KNOWN_PROPS) {
                if (pid in visibleIds) continue
                readProp(cpmClass, cpm, pid, 0, "  ")
            }

            if (configs != null && configs.isNotEmpty()) subscribeLive(cpmClass, cpm, configs, mId)
        } catch (t: Throwable) {
            log("!! 车辆探测异常: $t")
        }
        log("===== 车辆数据探测结束 =====")
    }

    private fun readProp(cpmClass: Class<*>, cpm: Any, pid: Int, area: Int, indent: String) {
        try {
            val m: Method = cpmClass.getMethod(
                "getProperty",
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!
            )
            val v = m.invoke(cpm, pid, area)
            val vClass = Class.forName("android.car.hardware.property.CarPropertyValue")
            val value = vClass.getMethod("getValue").invoke(v)
            val status = vClass.getMethod("getStatus").invoke(v)
            val areaId = vClass.getMethod("getAreaId").invoke(v)
            log("${indent}[可读] ${propName(pid)} @area=$areaId status=$status 值=${fmtValue(pid, value)}")
        } catch (t: Throwable) {
            val root = rootCause(t)
            val hint = when (root) {
                is SecurityException -> "【存在但需权限】"
                is IllegalArgumentException -> "【不存在/未实现】"
                else -> ""
            }
            log("${indent}[X] ${propName(pid)} @area=$area: ${root.javaClass.simpleName}: ${root.message?.take(90)} $hint")
        }
    }

    private fun subscribeLive(cpmClass: Class<*>, cpm: Any, configs: List<*>, mId: Method) {
        log("[*] 订阅可见属性 5 秒, 观察实时值...")
        try {
            val cbClass = Class.forName("android.car.hardware.property.CarPropertyManager\$CarPropertyEventCallback")
            val vClass = Class.forName("android.car.hardware.property.CarPropertyValue")
            val mPid = vClass.getMethod("getPropertyId")
            val mVal = vClass.getMethod("getValue")
            val counts = ConcurrentHashMap<Int, AtomicInteger>()
            val samples = ConcurrentHashMap<Int, String>()
            val handler = java.lang.reflect.InvocationHandler { p, method, args ->
                when (method.name) {
                    "onChangeEvent" -> {
                        if (args != null && args.isNotEmpty() && args[0] != null) {
                            try {
                                val pid = mPid.invoke(args[0]) as Int
                                val value = mVal.invoke(args[0])
                                counts.getOrPut(pid) { AtomicInteger(0) }.incrementAndGet()
                                samples[pid] = fmtValue(pid, value)
                            } catch (_: Throwable) {}
                        }
                        null
                    }
                    "toString" -> "CamProbeCallback"
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args?.getOrNull(0)
                    else -> null
                }
            }
            val proxy = Proxy.newProxyInstance(cbClass.classLoader, arrayOf(cbClass), handler)
            val reg = cpmClass.getMethod(
                "registerCallback", cbClass,
                Int::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!
            )
            var subscribed = 0
            for (cfg in configs) {
                cfg ?: continue
                val pid = mId.invoke(cfg) as Int
                try { reg.invoke(cpm, proxy, pid, 5.0f); subscribed++ } catch (_: Throwable) {}
            }
            log("  已订阅 $subscribed 个属性, 采样 5 秒...")
            Thread.sleep(5000)
            if (counts.isEmpty()) log("  (5 秒内无任何属性事件)")
            for ((pid, c) in counts) log("  实时: ${propName(pid)} x${c.get()} 最近值=${samples[pid]}")
            try { cpmClass.getMethod("unregisterCallback", cbClass).invoke(cpm, proxy) } catch (_: Throwable) {}
        } catch (t: Throwable) {
            log("  订阅失败: ${rootCause(t).message?.take(100)}")
        }
    }

    private fun fmtValue(pid: Int, v: Any?): String {
        if (v == null) return "null"
        val base = when (v) {
            is IntArray -> v.joinToString(prefix = "[", postfix = "]")
            is FloatArray -> v.joinToString(prefix = "[", postfix = "]")
            is LongArray -> v.joinToString(prefix = "[", postfix = "]")
            is Array<*> -> v.joinToString(prefix = "[", postfix = "]")
            is ByteArray -> "byte[${v.size}]"
            else -> v.toString()
        }
        val dec = when (pid) {
            289408009 -> (v as? Int)?.let {
                " (" + (mapOf(0 to "UNDEFINED", 1 to "LOCK", 2 to "OFF", 3 to "ACC", 4 to "ON", 5 to "START")[it] ?: "?") + ")"
            } ?: ""
            289408000, 289408001 -> (v as? Int)?.let { g ->
                val s = buildString {
                    if (g and 1 != 0) append("N "); if (g and 2 != 0) append("R ")
                    if (g and 4 != 0) append("P "); if (g and 8 != 0) append("D ")
                    if (g and 16 != 0) append("1 "); if (g and 32 != 0) append("2 ")
                }.trim()
                if (s.isNotEmpty()) " ($s)" else ""
            } ?: ""
            291504905 -> (v as? Float)?.let { "  <<电池电量 ${"%.0f".format(it)}Wh, 除以 INFO_EV_BATTERY_CAPACITY 即 SOC%>>" } ?: ""
            291504647 -> (v as? Float)?.let { " (${"%.1f".format(it * 3.6f)} km/h)" } ?: ""
            291504904 -> (v as? Float)?.let { " (${"%.1f".format(it / 1000f)} km)" } ?: ""
            291504644 -> (v as? Float)?.let { " (${"%.1f".format(it)} km)" } ?: ""
            291504903 -> (v as? Float)?.let { " (${"%.0f".format(it)} ml)" } ?: ""
            else -> ""
        }
        return base + dec
    }

    // ---------- 5. 传感器探测 ----------

    private fun probeSensors() {
        log("===== 传感器探测 =====")
        val sm = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        if (sm == null) { log("无 SensorManager"); return }
        val list = sm.getSensorList(android.hardware.Sensor.TYPE_ALL)
        log("共 ${list.size} 个传感器(车厂自定义传感器会以非标准 type 暴露):")
        for (s in list) {
            log("  [type=${s.type}] ${s.name} | typeStr=${s.stringType} | vendor=${s.vendor} | range=${s.maximumRange} | minDelay=${s.minDelay}us")
        }
        log("===== 传感器结束 =====")
    }

    // ---------- 6. 系统信息探测 ----------

    private fun probeSystem() {
        log("===== 系统信息 =====")
        log("MODEL=${Build.MODEL} DEVICE=${Build.DEVICE} PRODUCT=${Build.PRODUCT}")
        log("BRAND=${Build.BRAND} MANUFACTURER=${Build.MANUFACTURER} HARDWARE=${Build.HARDWARE} BOARD=${Build.BOARD}")
        log("SDK=${Build.VERSION.SDK_INT} INCREMENTAL=${Build.VERSION.INCREMENTAL}")
        log("FINGERPRINT=${Build.FINGERPRINT}")
        val pm = packageManager
        val feats = pm.systemAvailableFeatures.mapNotNull { it.name }.sorted()
        log("[*] 系统特性 ${feats.size} 项:")
        for (f in feats) log("  $f")
        log("关键: type.automotive=${pm.hasSystemFeature("android.hardware.type.automotive")} " +
            "gps=${pm.hasSystemFeature("android.hardware.location.gps")} " +
            "camera.any=${pm.hasSystemFeature("android.hardware.camera.any")} " +
            "wifi=${pm.hasSystemFeature("android.hardware.wifi")}")
        log("[*] SystemProperties 读取尝试:")
        try {
            val spClass = Class.forName("android.os.SystemProperties")
            val get = spClass.getMethod("get", String::class.java)
            for (k in listOf(
                "vendor.camera.aux.packagelist",
                "persist.vendor.camera.aux.packagelist",
                "ro.build.fingerprint", "ro.product.model", "ro.product.device",
                "ro.hardware", "ro.build.display.id", "ro.soc.model", "ro.board.platform"
            )) {
                val v = try { get.invoke(null, k) as? String } catch (t: Throwable) { null }
                log("  $k = ${if (v.isNullOrEmpty()) "<空/不可读>" else v}")
            }
        } catch (t: Throwable) { log("  SystemProperties 不可用: $t") }
        log("[*] adbd 本机端口探测(备用路线评估):")
        for (port in listOf(5037, 5555)) {
            val open = try {
                java.net.Socket().use { s -> s.connect(java.net.InetSocketAddress("127.0.0.1", port), 1500); true }
            } catch (t: Throwable) { false }
            log("  127.0.0.1:$port ${if (open) "开放 -> adbd 在线, 可走本地adb(LADB式)路线" else "关闭"}")
        }
        log("===== 系统信息结束 =====")
    }

    // ---------- 能力名映射 ----------

    private fun facingStr(v: Int?) = when (v) {
        0 -> "0 FRONT(朝舱内/前置)"
        1 -> "1 BACK"
        2 -> "2 EXTERNAL(外挂/车外)"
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
