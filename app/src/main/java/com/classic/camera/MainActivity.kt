package com.classic.camera

import android.Manifest
import androidx.appcompat.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.GLSurfaceView
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLContext
import javax.microedition.khronos.egl.EGLDisplay
import android.net.Uri
import android.provider.MediaStore
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import com.google.android.material.button.MaterialButton
import android.widget.ImageButton
import android.widget.LinearLayout
import com.google.android.material.slider.Slider
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.classic.camera.databinding.DialogSettingsBinding
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {

    // UI 组件
    private lateinit var glSurfaceView: GLSurfaceView
    private lateinit var btnShutter: MaterialButton
    private lateinit var btnLastPhoto: ImageButton
    private lateinit var btnSettings: ImageButton
    private lateinit var lensButtonBar: LinearLayout

    // 手动曝光控制 UI
    private lateinit var sbShutterSpeed: Slider
    private lateinit var sbIso: Slider
    private lateinit var tvShutterSpeed: TextView
    private lateinit var tvIso: TextView
    private lateinit var tvSliderLeftName: TextView
    private lateinit var tvSliderRightName: TextView
    /** 主界面左 / 右滑块当前绑定的参数。 */
    private var leftSliderParam = MainSliderParam.SHUTTER
    private var rightSliderParam = MainSliderParam.ISO
    /** 快门 / ISO 的滑块进度（即使当前未显示在主滑块栏也保留，用于切换镜头与持久化）。 */
    private var shutterProgress = 0
    private var isoProgress = 0
    private var wasShutterManual = false
    private var wasIsoManual = false
    // 状态栏
    private lateinit var tvStatusShutter: TextView
    private lateinit var tvStatusIso: TextView
    private lateinit var tvStatusFilter: TextView

    private var pipeline: RawPipeline? = null
    private var gpuAlignMerge: GpuAlignMerge? = null
    private var lastAppliedPreviewAspect: Float = 0f

    /** 切换镜头期间丢弃残留帧：为 true 时 onRawFrame 直接返回，避免旧帧被新参数重绘。 */
    @Volatile private var previewDropFrames = false
    /** 待应用到 pipeline 的新镜头参数（等新会话配置完成后才真正应用）。 */
    @Volatile private var pendingLensParams: LensInfo? = null
    /** 首帧预览日志只打一次。 */
    @Volatile private var firstPreviewFrameLogged = false
    /** onCreate 已同步打开相机：跳过紧随其后的首次 onResume 重开，避免双重打开。 */
    private var cameraOpenedOnCreate = false
    /** GPU 多帧管线是否已惰性初始化。 */
    @Volatile private var alignerInitDone = false

    // Camera2 相关
    private lateinit var cameraManager: CameraManager
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private var cameraController: CameraController? = null

    // 手动曝光控制器
    private var manualController: ManualController? = null

    // 加速度传感器：检测手机朝向
    private var sensorManager: SensorManager? = null
    private var accelerometerSensor: Sensor? = null
    private var deviceOrientation: Int = 0  // 0/90/180/270

    /** 滑块调节震动节流：上次震动的 progress 值。 */
    private var lastShutterTick = 0
    private var lastIsoTick = 0

    /** 拍照处理中连续震动。 */
    private var captureVibRunning = false
    private val captureVibHandler = Handler(Looper.getMainLooper())

    /** 当前滤镜路径（空串=无滤镜） */
    /** 设置弹窗引用 */
    private var settingsDialog: AlertDialog? = null

    private var colorTempKelvin = 6500
    private var colorTint = 0
    private var colorTempGains = floatArrayOf(1f, 1f, 1f)

    private var currentFilterPath: String = ""
        set(value) {
            field = value
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString("current_filter_path", value).apply()
        }

    /** 设备上最新一张照片的 URI（为空串表示无照片） */
    private var lastPhotoUri: String = ""
    private var allPhotoUris: List<String> = emptyList()
    private var currentPhotoIndex: Int = 0

    // P2/P3：启动期 IO 后台化
    /** MediaStore 查询 + 照片缩略图解码（串行队列，防止结果乱序回帖）。 */
    private val photoExecutor = Executors.newSingleThreadExecutor()
    /** 上次选中滤镜 .cube 的后台解析（与 photoExecutor 相互独立、并行工作）。 */
    private val lutExecutor = Executors.newSingleThreadExecutor()
    /**
     * P3 保险：滤镜恢复流程是否已结算（应用成功或用户已抢先选择均算结算）。
     * dispatch 时在主线程置 false，恢复完成时在 GL 线程置 true；onGluReady 在 GL 线程读取。
     */
    @Volatile private var lutRestoreApplied = true

    // ---- LUT 选择器 ----
    private lateinit var lutAdapter: LutSelectorAdapter
    private lateinit var lutRecyclerView: RecyclerView

    /** 滤镜选择结果接收器 */
    private val filterLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != RESULT_OK) {
            loadLutList()
            return@registerForActivityResult
        }
        val path = result.data?.getStringExtra("filter_path") ?: ""
        currentFilterPath = path
        lutAdapter.selectedPath = path
        tvStatusFilter.text = if (path.isNotEmpty()) java.io.File(path).nameWithoutExtension else ""
        // 先在主线程加载 .cube 文件（避免 GL 线程做 I/O）
        val lut = if (path.isNotEmpty()) LutUtils.loadCubeFile(java.io.File(path)) else null
        glSurfaceView.queueEvent {
            pipeline?.setLut(lut)
            if (lut != null) {
                Log.d(LOG_TAG, "滤镜已应用: $path")
            } else if (path.isNotEmpty()) {
                Log.w(LOG_TAG, "滤镜文件加载失败: $path")
            }
            // 强制刷新画面
            glSurfaceView.requestRender()
        }
    }

    // 已探测的镜头列表与当前选中
    private var lensList: List<LensInfo> = emptyList()
    private var selectedLens: LensInfo? = null

    /** 当前选中镜头是否开启 2× 数码变焦（再次点击同一镜头切换）。 */
    @Volatile private var zoom2xEnabled = false

    private val LOG_TAG = "ClassicCamera"

    /** 权限暂存：用户授予权限后自动继续被中断的操作。 */
    private var pendingPermissionAction: (() -> Unit)? = null
    private var pendingMediaPermissionAction: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        StartupTrace.mark("MainActivity.onCreate begin")

        val themePref = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString("theme", "classic")
        when (themePref) {
            "classic" -> setTheme(R.style.Theme_古法相机)
            "macaron" -> setTheme(R.style.Theme_古法相机_马卡龙)
            "berry" -> setTheme(R.style.Theme_古法相机_脏脏莓咖)
            "mint" -> setTheme(R.style.Theme_古法相机_蜜桃薄荷)
            "sakura" -> setTheme(R.style.Theme_古法相机_夜樱)
            "blossom" -> setTheme(R.style.Theme_古法相机_浅樱)
            "graphite" -> setTheme(R.style.Theme_古法相机_石墨)
            "wine" -> setTheme(R.style.Theme_古法相机_醉莓)
            else -> setTheme(R.style.Theme_古法相机)
        }

        setContentView(R.layout.activity_main)
        StartupTrace.mark("setContentView done")

        // 使用中保持屏幕常亮（拍照取景不熄屏）
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        glSurfaceView = findViewById(R.id.glSurfaceView)
        btnShutter = findViewById(R.id.btnShutter)
        btnLastPhoto = findViewById(R.id.btnLastPhoto)
        btnSettings = findViewById(R.id.btnSettings)
        lensButtonBar = findViewById(R.id.lensButtonBar)

        // 手动控制 UI
        sbShutterSpeed = findViewById(R.id.sbShutterSpeed)
        sbIso = findViewById(R.id.sbIso)
        tvShutterSpeed = findViewById(R.id.tvShutterSpeed)
        tvIso = findViewById(R.id.tvIso)
        tvSliderLeftName = findViewById(R.id.tvSliderLeftName)
        tvSliderRightName = findViewById(R.id.tvSliderRightName)
        // 状态栏
        tvStatusShutter = findViewById(R.id.tvStatusShutter)
        tvStatusIso = findViewById(R.id.tvStatusIso)
        tvStatusFilter = findViewById(R.id.tvStatusFilter)

        // GL 上下文：仅设置 MAJOR=3，EGL 自动返回设备支持的最高 3.x 版本（S23→ES 3.2）
        glSurfaceView.setEGLContextFactory(object : GLSurfaceView.EGLContextFactory {
            override fun createContext(egl: EGL10, display: EGLDisplay, eglConfig: EGLConfig): EGLContext {
                val attr = intArrayOf(0x3098, 3, 0x3038) // EGL_CONTEXT_CLIENT_VERSION = 3
                return egl.eglCreateContext(display, eglConfig, EGL10.EGL_NO_CONTEXT, attr)
            }
            override fun destroyContext(egl: EGL10, display: EGLDisplay, context: EGLContext) {
                egl.eglDestroyContext(display, context)
            }
        })
        pipeline = RawPipeline()
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.also {
            pipeline?.blackLevelOffset = it.getInt("black_level_offset", 0).toFloat()
            pipeline?.whiteLevelOffset = it.getInt("white_level_offset", 0).toFloat()
            pipeline?.toneMapD = it.getFloat("tone_map_d", 0.59f)
            pipeline?.toneMapE = it.getFloat("tone_map_e", 0.14f)
            pipeline?.exposureComp = it.getFloat("exposure_comp", 0f)
            // 新版本只存一个「暗部提亮」值；老配置仍按原值恢复，等用户拖动后再迁移
            if (it.contains("shadow_lift")) {
                val (bp, sc) = shadowLiftToParams(it.getFloat("shadow_lift", SHADOW_LIFT_DEFAULT))
                pipeline?.blackPoint = bp
                pipeline?.shadowComp = sc
            } else {
                pipeline?.blackPoint = it.getFloat("black_point", 0f)
                pipeline?.shadowComp = it.getFloat("shadow_comp", 50f)
            }
            pipeline?.saturation = 1f + it.getFloat("saturation", 50f) / 100f
            pipeline?.autoUnderexposeEnabled = it.getBoolean("auto_underexpose", true)
            pipeline?.autoUnderexposeStrength = it.getFloat("auto_underexpose_strength", 0f) / 100f
            colorTempKelvin = it.getInt("color_temp_kelvin", 6500)
            colorTint = it.getInt("color_tint", 0)
            leftSliderParam = MainSliderParam.fromId(
                it.getString("slider_left_param", null), MainSliderParam.SHUTTER)
            rightSliderParam = MainSliderParam.fromId(
                it.getString("slider_right_param", null), MainSliderParam.ISO)
            if (leftSliderParam == rightSliderParam) {
                rightSliderParam = MainSliderParam.values().first { it != leftSliderParam }
            }
        }
        updateColorTempGains()
        // 加载色调曲线
        val savedCurve = ToneCurve.load(prefs)
        val toneCurveNativeArray = savedCurve.toNativeArray()
        pipeline?.toneCurvePoints = toneCurveNativeArray
        StartupTrace.mark("pipeline + prefs restored")

        // 恢复上次选择的滤镜（P3：后台解析，主线程不再同步读约 1MB 的 .cube 文本）
        currentFilterPath = prefs.getString("current_filter_path", "") ?: ""
        if (currentFilterPath.isNotEmpty() && !java.io.File(currentFilterPath).exists()) {
            currentFilterPath = ""
            prefs.edit().remove("current_filter_path").apply()
        }
        tvStatusFilter?.text = if (currentFilterPath.isNotEmpty())
            java.io.File(currentFilterPath).nameWithoutExtension else ""
        if (currentFilterPath.isNotEmpty()) {
            val savedFile = java.io.File(currentFilterPath)
            val expectedPath = currentFilterPath
            pipeline?.lutRestorePending = true   // 拉起首帧门控：滤镜就位前预览保持黑屏
            lutRestoreApplied = false
            // 看门狗：解析抛异常 / 存储卡死等病态场景下强制解除门控，避免预览永久黑屏
            glSurfaceView.postDelayed({
                if (pipeline?.lutRestorePending == true) {
                    Log.w(LOG_TAG, "LUT restore watchdog: force release first-frame gate")
                    pipeline?.lutRestorePending = false
                    lutRestoreApplied = true
                    glSurfaceView.requestRender()
                }
            }, 1500L)
            lutExecutor.execute {
                // runCatching：解析异常也必须走完回调，否则门控无法解除
                val savedLut = runCatching { LutUtils.loadCubeFile(savedFile) }.getOrNull()
                StartupTrace.mark("saved LUT parsed (async, ${savedLut?.size ?: 0} floats)")
                runOnUiThread {
                    if (isFinishing || isDestroyed) {
                        pipeline?.lutRestorePending = false
                        return@runOnUiThread
                    }
                    // 令牌守卫：恢复期间用户已手动切换滤镜则放弃应用（仍解除门控）
                    val apply = savedLut != null && currentFilterPath == expectedPath
                    if (savedLut == null && currentFilterPath == expectedPath) {
                        // 与旧逻辑一致的降级：文件损坏 / 不可解析则清空选择
                        currentFilterPath = ""
                        tvStatusFilter?.text = ""
                        lutAdapter.selectedPath = ""
                        prefs.edit().remove("current_filter_path").apply()
                    }
                    // ★ 必须经主线程中转再 queueEvent：setRenderer 在本 onCreate 后半段
                    // 才调用，后台线程提前 queueEvent 会因 mGLThread 为 null 直接 NPE；
                    // runOnUiThread 投递的 Runnable 必然晚于整个 onCreate，天然安全
                    glSurfaceView.queueEvent {
                        if (apply) pipeline?.setLut(savedLut)
                        pipeline?.lutRestorePending = false
                        // 结算标志：无论是否应用都要置位。若用户抢先选择了其它滤镜而保留
                        // false，下次 GL 重建时 onGluReady 会重新拉起门控，且已无回调解除，
                        // 预览将永久黑屏。
                        lutRestoreApplied = true
                        glSurfaceView.requestRender()
                    }
                }
            }
        }
        StartupTrace.mark("restore saved filter dispatched (async, path='$currentFilterPath')")

        // ---- LUT 选择器初始化 ----
        lutRecyclerView = findViewById(R.id.lutRecyclerView)
        lutRecyclerView.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        lutAdapter = LutSelectorAdapter(context = this,
            onItemClick = { entry ->
                val path = entry.file?.absolutePath ?: ""
                currentFilterPath = path
                tvStatusFilter.text = if (path.isNotEmpty())
                    java.io.File(path).nameWithoutExtension else ""
                val lut = entry.lutData
                glSurfaceView.queueEvent {
                    pipeline?.setLut(lut)
                    glSurfaceView.requestRender()
                }
            },
            onPhase1Complete = {
                val idx = lutAdapter.currentSelectedIndex()
                if (idx >= 0) lutRecyclerView.post {
                    val lm = lutRecyclerView.layoutManager as LinearLayoutManager
                    val halfW = lutRecyclerView.width / 2
                    val itemHalfW = resources.getDimensionPixelSize(R.dimen.lut_thumb_container) / 2
                    lm.scrollToPositionWithOffset(idx, (halfW - itemHalfW).coerceAtLeast(0))
                }
            }
        )
        lutAdapter.selectedPath = currentFilterPath
        lutRecyclerView.adapter = lutAdapter

        findViewById<android.widget.ImageButton>(R.id.btnManageFilters).setOnClickListener {
            val intent = Intent(this, FilterActivity::class.java).apply {
                putExtra("current_filter", currentFilterPath)
            }
            filterLauncher.launch(intent)
        }
        StartupTrace.mark("LUT selector init done")

        LutUtils.seedPresetFilters(this)
        StartupTrace.mark("seedPresetFilters done")
        // P4/P2：loadLutList 与 refreshLatestPhoto 仅在 onResume 执行（onResume 必然
        // 紧跟 onCreate），这里不再预跑一遍。seedPresetFilters 保持在最前，保证二次
        // 启动授权状态下 filters 目录先就绪、onResume 的 loadLutList 加载即有内容。

        glSurfaceView.setRenderer(pipeline)
        StartupTrace.mark("setRenderer done")
        glSurfaceView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        val focusIndicator = findViewById<View>(R.id.focusIndicator)
        // OPPO 系 HAL 收到 AF/AE regions 或 trigger 请求后会切换 RAW_SENSOR 输出路径，
        // 提前对 RAW 应用镜头阴影与通道校正；本应用自己从 Bayer 跑完整 ISP，会重复校正，
        // 表现为四周过亮、超广角偏绿，且状态持续到会话重建。这些机型禁用点按测光区域，
        // 改由 HAL 自带的连续 AF 自动对焦；其它机型保留完整的点按对焦功能。
        val tapFocusDisabled = Build.BRAND.equals("OPPO", ignoreCase = true) ||
            Build.MANUFACTURER.equals("OPPO", ignoreCase = true) ||
            Build.BRAND.equals("realme", ignoreCase = true) ||
            Build.BRAND.equals("OnePlus", ignoreCase = true)
        glSurfaceView.setOnTouchListener { _, event ->
            if (tapFocusDisabled) return@setOnTouchListener true
            if (event.action == android.view.MotionEvent.ACTION_UP) {
                val vw = glSurfaceView.width
                val vh = glSurfaceView.height
                viewToSensorNorm(event.x / vw, event.y / vh, vw, vh)?.let { (sx, sy) ->
                    cameraController?.focusOnPoint(sx, sy)
                }

                // 对焦框：缩小弹入后常亮，直到下次点击
                val size = (80 * resources.displayMetrics.density + 0.5f).toInt()
                focusIndicator.apply {
                    translationX = event.x - size / 2f
                    translationY = event.y - size / 2f
                    layoutParams = layoutParams.also {
                        it.width = size
                        it.height = size
                    }
                    alpha = 1f
                    scaleX = 1.3f
                    scaleY = 1.3f
                    visibility = View.VISIBLE
                }
                focusIndicator.animate().cancel()
                focusIndicator.animate()
                    .scaleX(1f).scaleY(1f)
                    .setDuration(200)
                    .start()
            }
            true
        }

        // GPU 多帧融合管线（在 GL context 就绪后的 onSurfaceCreated 中初始化）
        val gpuAligner = GpuAlignMerge()
        gpuAlignMerge = gpuAligner
        pipeline?.onGluReady = {
            // GL 上下文（重新）就绪：多帧管线改为首次提多帧时惰性初始化，缩短启动时间
            alignerInitDone = false
            // P3 保险：GL 上下文重建时若 LUT 恢复仍未结算（如启动后立刻切后台再回来），
            // 重新拉起首帧门控，防止重建后的 onSurfaceCreated 只上传空的 lutFloatArray
            // 而露出无滤镜帧；恢复回调到达后会统一解除门控。
            if (!lutRestoreApplied && currentFilterPath.isNotEmpty()) {
                pipeline?.lutRestorePending = true
            }
            // 初始化色调曲线纹理（预览必需）
            pipeline?.toneCurvePoints?.let {
                pipeline?.setToneCurve(it)
            }
        }

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager

        // 加速度传感器：检测手机朝向（不依赖系统自动旋转开关）
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        accelerometerSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        // 初始化手动曝光控制器
        manualController = ManualController()
        setupManualControls()

        // 启动流程：有缓存直接进拍照界面，无缓存走探测
        val cached = LensStore.load(this)
        if (cached != null) {
            StartupTrace.mark("enterCameraUI (cached) begin")
            // onCreate 会同步打开相机，标记以便首次 onResume 跳过重复打开
            if (checkCameraPermission()) cameraOpenedOnCreate = true
            enterCameraUI(cached)
        } else {
            StartupTrace.mark("startDetection begin (no cache)")
            ensurePermission { startDetection() }
        }

        // P2：首次 MediaStore 查询回帖前禁用照片按钮，避免启动窗口内点开空弹窗
        btnLastPhoto.isEnabled = false
        btnLastPhoto.alpha = 0.35f
        btnLastPhoto.setOnClickListener {
            // P2 守卫：后台列表尚未就绪时用最新一张兜底，避免启动瞬间点开空弹窗
            val useFallback = allPhotoUris.isEmpty() && lastPhotoUri.isNotEmpty()
            val uris = if (useFallback) listOf(lastPhotoUri) else allPhotoUris
            val index = if (useFallback) 0 else currentPhotoIndex
            val dialog = PhotoPopupDialog.newInstance(uris, index)
            dialog.onPhotoDeleted = {
                refreshLatestPhoto()
            }
            dialog.show(supportFragmentManager, "photo_popup")
        }

        // 设置按钮
        btnSettings.setOnClickListener { showSettingsDialog() }

        // 快门（任何阶段无权限即请求）
        btnShutter.setOnClickListener {
            ensurePermission {
                if (cameraController == null || selectedLens == null || pipeline == null) {
                    Toast.makeText(this, "相机未就绪", Toast.LENGTH_SHORT).show()
                } else {
                    startCaptureVibration()
                    val useMulti = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean("multi_frame", false)
                    cameraController?.deviceOrientation = deviceOrientation
                    cameraController?.digitalZoom2x = zoom2xEnabled

                    // 回调必须保留非空：CameraController 用它作为出片门控（为 null 会跳过保存）。
                    // 拍摄成功不再弹 Toast，反馈交给底部「最后一张照片」缩略图按钮。
                    if (useMulti) {
                        cameraController?.startMultiCapture { _, _ -> }
                    } else {
                        cameraController?.capture { _, _, _ -> }
                    }
                }
            }
        }
        StartupTrace.mark("MainActivity.onCreate end")
    }

    // ================= 手动曝光控制 =================

    /** 初始化主界面两个参数滑块（监听器只绑定一次，具体参数可随时切换）。 */
    private fun setupManualControls() {
        setupMainSlider(sbShutterSpeed, isLeft = true)
        setupMainSlider(sbIso, isLeft = false)
        refreshBoundSliders()
    }

    private fun setupMainSlider(slider: Slider, isLeft: Boolean) {
        slider.valueFrom = 0f
        slider.stepSize = 1f
        slider.setTickVisible(false)
        slider.setLabelBehavior(2)
        slider.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            onMainSliderLive(isLeft, value)
        }
        slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(s: Slider) {
                val param = if (isLeft) leftSliderParam else rightSliderParam
                if (param == MainSliderParam.SHUTTER) lastShutterTick = s.value.toInt()
                else if (param == MainSliderParam.ISO) lastIsoTick = s.value.toInt()
            }

            override fun onStopTrackingTouch(s: Slider) {
                onMainSliderCommit(isLeft, s.value)
            }
        })
    }

    private fun prefs(): SharedPreferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun mainSliderMax(param: MainSliderParam): Int = when (param) {
        MainSliderParam.SHUTTER -> ManualController.SHUTTER_RESOLUTION
        MainSliderParam.ISO -> ManualController.ISO_RESOLUTION
        MainSliderParam.EXPOSURE -> 80
        MainSliderParam.SHADOW_LIFT -> 100
        MainSliderParam.SATURATION -> 300
        MainSliderParam.LUT_INTENSITY -> 100
        MainSliderParam.COLOR_TEMP -> 130
        MainSliderParam.COLOR_TINT -> 200
        MainSliderParam.AUTO_UNDEREXPOSE -> 100
    }

    private fun mainSliderPosition(param: MainSliderParam): Int {
        val p = prefs()
        val pos = when (param) {
            MainSliderParam.SHUTTER -> shutterProgress
            MainSliderParam.ISO -> isoProgress
            MainSliderParam.EXPOSURE -> ((p.getFloat("exposure_comp", 0f) + 2f) * 20f).roundToInt()
            MainSliderParam.SHADOW_LIFT -> (loadShadowLift(p) - 100f).roundToInt()
            MainSliderParam.SATURATION -> (p.getFloat("saturation", 50f) + 100f).roundToInt()
            MainSliderParam.LUT_INTENSITY -> (p.getFloat("lut_intensity", 1f) * 100f).roundToInt()
            MainSliderParam.COLOR_TEMP -> ((colorTempKelvin - 2000) / 100)
            MainSliderParam.COLOR_TINT -> colorTint + 100
            MainSliderParam.AUTO_UNDEREXPOSE ->
                p.getFloat("auto_underexpose_strength", 0f).roundToInt()
        }
        return pos.coerceIn(0, mainSliderMax(param))
    }

    private fun mainSliderLabel(param: MainSliderParam, pos: Int): String = when (param) {
        MainSliderParam.SHUTTER -> manualController?.shutterProgressToLabel(pos) ?: "?"
        MainSliderParam.ISO -> manualController?.isoProgressToLabel(pos) ?: "?"
        MainSliderParam.EXPOSURE -> "%+.2f EV".format(pos / 20f - 2f)
        MainSliderParam.SHADOW_LIFT -> (pos + 100).toString()
        MainSliderParam.SATURATION -> {
            val o = pos - 100
            if (o >= 0) "+$o" else "$o"
        }
        MainSliderParam.LUT_INTENSITY -> "$pos%"
        MainSliderParam.COLOR_TEMP -> "${pos * 100 + 2000}K"
        MainSliderParam.COLOR_TINT -> {
            val o = pos - 100
            if (o >= 0) "+$o" else "$o"
        }
        MainSliderParam.AUTO_UNDEREXPOSE -> "$pos%"
    }

    /** 把一个主滑块绑定到指定参数：刷新标题、量程与当前位置。 */
    private fun bindMainSlider(slider: Slider, param: MainSliderParam, isLeft: Boolean) {
        val maxPos = mainSliderMax(param).toFloat()
        val pos = mainSliderPosition(param)
        // 所有参数量程都从 0 开始：先归零避免切换量程时旧值越界
        slider.value = 0f
        slider.valueFrom = 0f
        slider.valueTo = maxPos
        slider.stepSize = 1f
        slider.value = pos.toFloat()
        (if (isLeft) tvSliderLeftName else tvSliderRightName).text = "${param.shortTitle} "
        (if (isLeft) tvShutterSpeed else tvIso).text = mainSliderLabel(param, pos)
    }

    private fun refreshBoundSliders() {
        bindMainSlider(sbShutterSpeed, leftSliderParam, isLeft = true)
        bindMainSlider(sbIso, rightSliderParam, isLeft = false)
    }

    private fun onMainSliderLive(isLeft: Boolean, value: Float) {
        val param = if (isLeft) leftSliderParam else rightSliderParam
        val pos = value.roundToInt()
        when (param) {
            MainSliderParam.SHUTTER -> {
                shutterProgress = pos
                val isManual = pos > 0
                if (isManual != wasShutterManual) triggerHaptic(HEAVY)
                wasShutterManual = isManual
                if (isManual && kotlin.math.abs(pos - lastShutterTick) >= TICK_THROTTLE) {
                    triggerHaptic(TICK)
                    lastShutterTick = pos
                }
                updateLabelForShutter(pos)
                pushExposureParams()
            }
            MainSliderParam.ISO -> {
                isoProgress = pos
                val isManual = pos > 0
                if (isManual != wasIsoManual) triggerHaptic(HEAVY)
                wasIsoManual = isManual
                if (isManual && kotlin.math.abs(pos - lastIsoTick) >= TICK_THROTTLE) {
                    triggerHaptic(TICK)
                    lastIsoTick = pos
                }
                updateLabelForIso(pos)
                pushExposureParams()
            }
            else -> {
                (if (isLeft) tvShutterSpeed else tvIso).text = mainSliderLabel(param, pos)
                applyMainSliderLive(param, pos)
            }
        }
    }

    private fun applyMainSliderLive(param: MainSliderParam, pos: Int) {
        when (param) {
            MainSliderParam.EXPOSURE -> {
                val ev = pos / 20f - 2f
                glSurfaceView.queueEvent { pipeline?.exposureComp = ev }
            }
            MainSliderParam.SHADOW_LIFT -> {
                val (bp, sc) = shadowLiftToParams((pos + 100).toFloat())
                glSurfaceView.queueEvent {
                    pipeline?.blackPoint = bp
                    pipeline?.shadowComp = sc
                }
            }
            MainSliderParam.SATURATION ->
                glSurfaceView.queueEvent { pipeline?.saturation = pos / 100f }
            MainSliderParam.LUT_INTENSITY ->
                glSurfaceView.queueEvent { pipeline?.lutIntensity = pos / 100f }
            MainSliderParam.COLOR_TEMP -> {
                colorTempKelvin = pos * 100 + 2000
                updateColorTempGains()
            }
            MainSliderParam.COLOR_TINT -> {
                colorTint = pos - 100
                updateColorTempGains()
            }
            MainSliderParam.AUTO_UNDEREXPOSE ->
                glSurfaceView.queueEvent { pipeline?.autoUnderexposeStrength = pos / 100f }
            else -> Unit
        }
    }

    private fun onMainSliderCommit(isLeft: Boolean, value: Float) {
        val param = if (isLeft) leftSliderParam else rightSliderParam
        val pos = value.roundToInt()
        val p = prefs()
        when (param) {
            MainSliderParam.SHUTTER, MainSliderParam.ISO ->
                LensStore.saveSliderProgress(this, shutterProgress, isoProgress,
                    manualController?.iso ?: 100,
                    manualController?.exposureTimeNs ?: ManualController.DEFAULT_EXPOSURE_NS)
            MainSliderParam.EXPOSURE ->
                p.edit().putFloat("exposure_comp", pos / 20f - 2f).apply()
            MainSliderParam.SHADOW_LIFT -> {
                val lift = (pos + 100).toFloat()
                val (bp, sc) = shadowLiftToParams(lift)
                p.edit().putFloat("shadow_lift", lift)
                    .putFloat("black_point", bp).putFloat("shadow_comp", sc).apply()
            }
            MainSliderParam.SATURATION ->
                p.edit().putFloat("saturation", (pos - 100).toFloat()).apply()
            MainSliderParam.LUT_INTENSITY ->
                p.edit().putFloat("lut_intensity", pos / 100f).apply()
            MainSliderParam.COLOR_TEMP ->
                p.edit().putInt("color_temp_kelvin", pos * 100 + 2000).apply()
            MainSliderParam.COLOR_TINT ->
                p.edit().putInt("color_tint", pos - 100).apply()
            MainSliderParam.AUTO_UNDEREXPOSE ->
                p.edit().putFloat("auto_underexpose_strength", pos.toFloat()).apply()
        }
    }

    /** 把当前滑块值应用到 ManualController → 通知 CameraController 更新预览。 */
    private fun pushExposureParams() {
        manualController?.updateFromSliders(shutterProgress, isoProgress)
        cameraController?.updateCaptureParams()
    }

    /** 更新快门速度显示标签。 */
    private fun updateLabelForShutter(progress: Int) {
        val label = manualController?.shutterProgressToLabel(progress) ?: "?"
        tvStatusShutter.text = "快门 $label"
        if (leftSliderParam == MainSliderParam.SHUTTER) {
            tvSliderLeftName.text = "${MainSliderParam.SHUTTER.shortTitle} "
            tvShutterSpeed.text = label
        }
        if (rightSliderParam == MainSliderParam.SHUTTER) {
            tvSliderRightName.text = "${MainSliderParam.SHUTTER.shortTitle} "
            tvIso.text = label
        }
    }

    /** 更新 ISO 显示标签。 */
    private fun updateLabelForIso(progress: Int) {
        val label = manualController?.isoProgressToLabel(progress) ?: "?"
        tvStatusIso.text = "ISO $label"
        if (leftSliderParam == MainSliderParam.ISO) {
            tvSliderLeftName.text = "${MainSliderParam.ISO.shortTitle} "
            tvShutterSpeed.text = label
        }
        if (rightSliderParam == MainSliderParam.ISO) {
            tvSliderRightName.text = "${MainSliderParam.ISO.shortTitle} "
            tvIso.text = label
        }
    }

    /** 跨越段落线时震动反馈。 */
    @Suppress("DEPRECATION")
    private fun triggerHaptic(mode: Int) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as android.os.VibratorManager
                vm.defaultVibrator
            } else {
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (!vibrator.hasVibrator()) return
            val effect = if (mode == HEAVY) {
                VibrationEffect.createOneShot(50, VibrationEffect.DEFAULT_AMPLITUDE)
            } else {
                VibrationEffect.createOneShot(6, VibrationEffect.DEFAULT_AMPLITUDE)
            }
            vibrator.vibrate(effect)
        } catch (_: Exception) { }
    }

    /** 按快门时：大震一次，之后每 150ms 小震直到 JPG 生成。 */
    private fun startCaptureVibration() {
        triggerHaptic(HEAVY)
        captureVibRunning = true
        captureVibHandler.postDelayed({ captureVibTick() }, 200)
    }

    private fun captureVibTick() {
        if (!captureVibRunning) return
        triggerHaptic(TICK)
        captureVibHandler.postDelayed({ captureVibTick() }, 150)
    }

    private fun stopCaptureVibration() {
        captureVibRunning = false
        captureVibHandler.removeCallbacksAndMessages(null)
    }

    // ================= 设置 =================

    /** SharedPreferences 文件名 */
    private val PREFS_NAME = "camera_settings"

    /** 多帧合成帧数的默认值与合法范围（与 SettingsAdapter 的滑块 2..8 保持一致） */
    private val DEFAULT_MULTI_FRAME_COUNT = 4
    private val MULTI_FRAME_MIN = 2
    private val MULTI_FRAME_MAX = 8

    /** 暗部提亮滑块范围：100..200，默认 100（最左）对应旧的黑点 0 / 阴影压缩 50。 */
    private val SHADOW_LIFT_MIN = 100f
    private val SHADOW_LIFT_DEFAULT = 100f
    private val SHADOW_LIFT_MAX = 200f

    /**
     * 暗部提亮 → 旧的（黑点, 阴影压缩），以默认位置为界分段线性：
     *   0   → (+200, 0)    最暗（旧黑点最右 + 阴影压缩最左）
     *   100 → (0, 50)      旧默认
     *   200 → (-200, 200)  最亮（旧黑点最左 + 阴影压缩最右）
     * 黑点全程一条直线，阴影压缩在默认处换斜率，两段均无非法值。
     */
    private fun shadowLiftToParams(lift: Float): Pair<Float, Float> {
        val s = lift.coerceIn(SHADOW_LIFT_MIN, SHADOW_LIFT_MAX)
        val blackPoint = 200f - 2f * s
        val shadowComp = if (s <= SHADOW_LIFT_DEFAULT) 0.5f * s else 1.5f * s - 100f
        return blackPoint to shadowComp
    }

    /** 旧偏好值 → 新滑块位置（仅在新 key 不存在时用于迁移），两路反推取平均。 */
    private fun loadShadowLift(prefs: SharedPreferences): Float {
        val saved = prefs.getFloat("shadow_lift", -1f)
        if (saved >= 0f) return saved.coerceIn(SHADOW_LIFT_MIN, SHADOW_LIFT_MAX)
        val bp = prefs.getFloat("black_point", 0f)
        val sc = prefs.getFloat("shadow_comp", 50f)
        val fromBp = (200f - bp) / 2f
        val fromSc = if (sc <= 50f) 2f * sc else (sc + 100f) / 1.5f
        return ((fromBp + fromSc) / 2f).coerceIn(SHADOW_LIFT_MIN, SHADOW_LIFT_MAX)
    }

    /**
     * 读取已持久化的多帧帧数。
     * 历史版本在关闭开关时会把 1 写进 "multi_frame_count"，此处对非法值回退到默认值 4，
     * 而不是用 coerceIn 静默抬成最小值 2（那会让用户原设置永久丢失）。
     */
    private fun loadMultiFrameCount(prefs: SharedPreferences): Int {
        val stored = prefs.getInt("multi_frame_count", DEFAULT_MULTI_FRAME_COUNT)
        return if (stored in MULTI_FRAME_MIN..MULTI_FRAME_MAX) stored else DEFAULT_MULTI_FRAME_COUNT
    }

    private fun updateColorTempGains() {
        colorTempGains = kelvinToWbGains(colorTempKelvin, colorTint)
    }

    /** 显示设置弹窗。 */
    private fun showSettingsDialog() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val order = SettingsOrderStore.load(this)
        val items = buildSettingsItems(prefs, order)

        val adapter = SettingsAdapter(items, object : SettingsAdapter.Listener {
            override fun getSelectedTheme(): String =
                prefs.getString("theme", "classic") ?: "classic"

            override fun onSwitchChanged(item: SettingsItem, checked: Boolean) {
                when (item.id) {
                    "save_dng" -> {
                        prefs.edit().putBoolean("save_dng", checked).apply()
                        cameraController?.saveDng = checked
                    }
                    "auto_underexpose" -> {
                        prefs.edit().putBoolean("auto_underexpose", checked).apply()
                        glSurfaceView.queueEvent { pipeline?.autoUnderexposeEnabled = checked }
                    }
                    "multi_frame" ->
                        // 开启：从 prefs 取最近一次持久化的帧数并做范围校验；
                        // 关闭：仅关闭开关，绝不回写帧数，避免用户已存设置被 1 覆盖后丢失。
                        if (checked) {
                            val n = loadMultiFrameCount(prefs)
                            item.value = n.toFloat()
                            prefs.edit().putBoolean("multi_frame", true).putInt("multi_frame_count", n).apply()
                            cameraController?.multiFrameCount = n
                        } else {
                            prefs.edit().putBoolean("multi_frame", false).apply()
                            cameraController?.multiFrameCount = 1
                        }
                }
            }

            override fun onSliderLive(item: SettingsItem, value: Float) {
                when (item.id) {
                    "white_level_offset" ->
                        glSurfaceView.queueEvent { pipeline?.whiteLevelOffset = value }
                    "tone_map_d" ->
                        glSurfaceView.queueEvent { pipeline?.toneMapD = value }
                    "exposure_comp" ->
                        glSurfaceView.queueEvent { pipeline?.exposureComp = value }
                    "shadow_lift" -> {
                        val (bp, sc) = shadowLiftToParams(value)
                        glSurfaceView.queueEvent {
                            pipeline?.blackPoint = bp
                            pipeline?.shadowComp = sc
                        }
                    }
                    "saturation" ->
                        glSurfaceView.queueEvent { pipeline?.saturation = 1f + value / 100f }
                    "lut_intensity" ->
                        glSurfaceView.queueEvent { pipeline?.lutIntensity = value }
                    "auto_underexpose_strength" ->
                        glSurfaceView.queueEvent { pipeline?.autoUnderexposeStrength = value / 100f }
                    "color_temp" -> { colorTempKelvin = value.toInt(); updateColorTempGains() }
                    "color_tint" -> { colorTint = value.toInt(); updateColorTempGains() }
                    // 拖动过程中即时同步控制器帧数，使下一次拍摄立刻生效（不落盘，松手时再持久化）
                    "multi_frame" ->
                        cameraController?.multiFrameCount =
                            value.toInt().coerceIn(MULTI_FRAME_MIN, MULTI_FRAME_MAX)
                }
            }

            override fun onSliderCommit(item: SettingsItem, value: Float) {
                when (item.id) {
                    "white_level_offset" ->
                        prefs.edit().putInt("white_level_offset", value.toInt()).apply()
                    "tone_map_d" ->
                        prefs.edit().putFloat("tone_map_d", value).apply()
                    "exposure_comp" ->
                        prefs.edit().putFloat("exposure_comp", value).apply()
                    "shadow_lift" -> {
                        val (bp, sc) = shadowLiftToParams(value)
                        // 同时保留旧键，便于其它路径/旧版本读取
                        prefs.edit()
                            .putFloat("shadow_lift", value)
                            .putFloat("black_point", bp)
                            .putFloat("shadow_comp", sc)
                            .apply()
                    }
                    "saturation" ->
                        prefs.edit().putFloat("saturation", value).apply()
                    "lut_intensity" ->
                        prefs.edit().putFloat("lut_intensity", value).apply()
                    "auto_underexpose_strength" ->
                        prefs.edit().putFloat("auto_underexpose_strength", value).apply()
                    "color_temp" -> {
                        colorTempKelvin = value.toInt(); updateColorTempGains()
                        prefs.edit().putInt("color_temp_kelvin", value.toInt()).apply()
                    }
                    "color_tint" -> {
                        colorTint = value.toInt(); updateColorTempGains()
                        prefs.edit().putInt("color_tint", value.toInt()).apply()
                    }
                    "multi_frame" -> {
                        val n = value.toInt().coerceIn(MULTI_FRAME_MIN, MULTI_FRAME_MAX)
                        prefs.edit().putInt("multi_frame_count", n).apply()
                        // 关键：拍摄走控制器字段，必须同步，否则只有重启/重切开关才生效
                        cameraController?.multiFrameCount = n
                    }
                }
            }

            override fun onThemeSelected(themeId: String) {
                prefs.edit().putString("theme", themeId).apply()
                recreate()
            }

            override fun onCurveChanged(curve: ToneCurve) {
                ToneCurve.save(prefs, curve)
                val nativeArr = curve.toNativeArray()
                glSurfaceView.queueEvent {
                    pipeline?.setToneCurve(nativeArr)
                    glSurfaceView.requestRender()
                }
            }

            override fun onChoiceSelected(item: SettingsItem, optionId: String) {
                val chosen = MainSliderParam.fromId(optionId, MainSliderParam.SHUTTER)
                when (item.id) {
                    "slider_left_param" -> {
                        // 两个滑块不能放同一参数：重复时与另一侧交换
                        if (rightSliderParam == chosen) {
                            rightSliderParam = leftSliderParam
                            prefs.edit().putString("slider_right_param", rightSliderParam.id).apply()
                            items.firstOrNull { it.id == "slider_right_param" }
                                ?.selectedOption = rightSliderParam.id
                        }
                        leftSliderParam = chosen
                        prefs.edit().putString("slider_left_param", chosen.id).apply()
                    }
                    "slider_right_param" -> {
                        if (leftSliderParam == chosen) {
                            leftSliderParam = rightSliderParam
                            prefs.edit().putString("slider_left_param", leftSliderParam.id).apply()
                            items.firstOrNull { it.id == "slider_left_param" }
                                ?.selectedOption = leftSliderParam.id
                        }
                        rightSliderParam = chosen
                        prefs.edit().putString("slider_right_param", chosen.id).apply()
                    }
                }
                item.selectedOption = chosen.id
                refreshBoundSliders()
            }
        })

        val binding = DialogSettingsBinding.inflate(layoutInflater)
        binding.settingsRecycler.layoutManager = LinearLayoutManager(this)
        binding.settingsRecycler.adapter = adapter
        adapter.attach(binding.settingsRecycler)

        settingsDialog = AlertDialog.Builder(this)
            .setView(binding.root)
            .show()

        adapter.dialog = settingsDialog
        settingsDialog?.setOnDismissListener { refreshBoundSliders() }
        settingsDialog?.window?.setBackgroundDrawableResource(R.drawable.dialog_settings_bg)
        adapter.dialogBg = settingsDialog?.window?.decorView?.background
        settingsDialog?.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.9).toInt(),
            (resources.displayMetrics.heightPixels * 0.85).toInt()
        )

        // 底部按钮栏：统一 MD 风格，水平均分
        binding.btnDone.setOnClickListener { settingsDialog?.dismiss() }
        binding.btnSort.setOnClickListener {
            adapter.sortMode = !adapter.sortMode
            binding.btnSort.text = if (adapter.sortMode) "完成排序" else "排序"
            if (!adapter.sortMode) {
                SettingsOrderStore.save(this, items.map { it.id })
            }
        }
        binding.btnReset.setOnClickListener { resetAllSettings(items, adapter, prefs) }
    }

    /** 组装设置项列表：按保存顺序展示，并载入当前 prefs 值。 */
    private fun buildSettingsItems(prefs: SharedPreferences, order: List<String>): MutableList<SettingsItem> {
        val all = mutableListOf<SettingsItem>().apply {
            // 主题
            add(SettingsItem("theme", SettingsViewType.THEME, "主题"))
            // 主界面滑块栏参数
            add(SettingsItem("slider_left_param", SettingsViewType.CHOICE, "左滑块参数",
                options = MainSliderParam.OPTIONS,
                selectedOption = prefs.getString("slider_left_param", MainSliderParam.SHUTTER.id)
                    ?: MainSliderParam.SHUTTER.id))
            add(SettingsItem("slider_right_param", SettingsViewType.CHOICE, "右滑块参数",
                options = MainSliderParam.OPTIONS,
                selectedOption = prefs.getString("slider_right_param", MainSliderParam.ISO.id)
                    ?: MainSliderParam.ISO.id))
            // 开关
            add(SettingsItem("save_dng", SettingsViewType.SWITCH, "保存 DNG",
                prefsKey = "save_dng", switchDefault = false,
                boolValue = prefs.getBoolean("save_dng", false)))
            add(SettingsItem("multi_frame", SettingsViewType.MULTIFRAME, "多帧降噪",
                boolValue = prefs.getBoolean("multi_frame", false),
                value = loadMultiFrameCount(prefs).toFloat()))
            // 滑块
            add(SettingsItem("white_level_offset", SettingsViewType.SLIDER, "白电平补偿",
                sliderMin = 0f, sliderMax = 512f, sliderStep = 1f,
                valueToSlider = { it + 256f }, sliderToValue = { it - 256f },
                formatValue = { v -> val o = v.toInt(); if (o >= 0) "+$o" else "$o" },
                value = prefs.getInt("white_level_offset", 0).toFloat()))
            add(SettingsItem("tone_map_d", SettingsViewType.SLIDER, "色调 D",
                sliderMin = 0f, sliderMax = 300f, sliderStep = 1f,
                valueToSlider = { (it + 1f) * 100f }, sliderToValue = { it / 100f - 1f },
                formatValue = { "%.2f".format(it) },
                value = prefs.getFloat("tone_map_d", 0.59f)))
            add(SettingsItem("exposure_comp", SettingsViewType.SLIDER, "曝光补偿 EV",
                sliderMin = 0f, sliderMax = 80f, sliderStep = 1f,
                valueToSlider = { (it + 2f) * 20f }, sliderToValue = { it / 20f - 2f },
                formatValue = { "%.2f".format(it) },
                value = prefs.getFloat("exposure_comp", 0f)))
            add(SettingsItem("shadow_lift", SettingsViewType.SLIDER, "暗部提亮",
                sliderMin = SHADOW_LIFT_MIN, sliderMax = SHADOW_LIFT_MAX, sliderStep = 1f,
                formatValue = { it.toInt().toString() },
                value = loadShadowLift(prefs)))
            add(SettingsItem("saturation", SettingsViewType.SLIDER, "饱和度",
                sliderMax = 300f, sliderStep = 1f,
                valueToSlider = { it + 100f }, sliderToValue = { it - 100f },
                formatValue = { v -> val o = v.toInt(); if (o >= 0) "+$o" else "$o" },
                value = prefs.getFloat("saturation", 50f)))
            add(SettingsItem("auto_underexpose", SettingsViewType.SWITCH, "欠曝校正",
                prefsKey = "auto_underexpose", switchDefault = true,
                boolValue = prefs.getBoolean("auto_underexpose", true)))
            add(SettingsItem("auto_underexpose_strength", SettingsViewType.SLIDER, "欠曝校正强度",
                sliderMax = 100f, sliderStep = 1f,
                formatValue = { "${it.toInt()}%" },
                value = prefs.getFloat("auto_underexpose_strength", 0f)))
            // 色调曲线
            add(SettingsItem("curve", SettingsViewType.CURVE, "色调曲线",
                curve = ToneCurve.load(prefs)))
            // 滤镜强度
            add(SettingsItem("lut_intensity", SettingsViewType.SLIDER, "滤镜强度",
                sliderMax = 100f, sliderStep = 1f,
                valueToSlider = { it * 100f }, sliderToValue = { it / 100f },
                formatValue = { "${(it * 100f).roundToInt()}%" },
                value = prefs.getFloat("lut_intensity", 1f)))
            // 色温 / 色调
            add(SettingsItem("color_temp", SettingsViewType.SLIDER, "色温",
                sliderMax = 130f, sliderStep = 1f,
                valueToSlider = { (it - 2000f) / 100f }, sliderToValue = { it * 100f + 2000f },
                formatValue = { "${it.toInt()}K" },
                value = prefs.getInt("color_temp_kelvin", 6500).toFloat()))
            add(SettingsItem("color_tint", SettingsViewType.SLIDER, "色调",
                sliderMax = 200f, sliderStep = 1f,
                valueToSlider = { it + 100f }, sliderToValue = { it - 100f },
                formatValue = { v -> val o = v.toInt(); if (o >= 0) "+$o" else "$o" },
                value = prefs.getInt("color_tint", 0).toFloat()))
        }
        val byId = all.associateBy { it.id }
        // 按保存顺序重排，缺省项追加到末尾
        val result = mutableListOf<SettingsItem>()
        for (id in order) byId[id]?.let { result.add(it) }
        for (item in all) if (result.none { it.id == item.id }) result.add(item)
        return result
    }

    /** 把所有设置恢复为出厂默认，就地刷新弹窗（不重开）。 */
    private fun resetAllSettings(
        items: MutableList<SettingsItem>,
        adapter: SettingsAdapter,
        prefs: SharedPreferences
    ) {
        // 更新 item 运行时值
        val defaults = mapOf(
            "save_dng" to SettingsItem("save_dng", SettingsViewType.SWITCH, "", boolValue = false),
            "multi_frame" to SettingsItem("multi_frame", SettingsViewType.MULTIFRAME, "", boolValue = false, value = 4f),
            "white_level_offset" to SettingsItem("white_level_offset", SettingsViewType.SLIDER, "", value = 0f),
            "tone_map_d" to SettingsItem("tone_map_d", SettingsViewType.SLIDER, "", value = 0.59f),
            "exposure_comp" to SettingsItem("exposure_comp", SettingsViewType.SLIDER, "", value = 0f),
            "shadow_lift" to SettingsItem("shadow_lift", SettingsViewType.SLIDER, "", value = SHADOW_LIFT_DEFAULT),
            "saturation" to SettingsItem("saturation", SettingsViewType.SLIDER, "", value = 50f),
            "auto_underexpose" to SettingsItem("auto_underexpose", SettingsViewType.SWITCH, "", boolValue = true),
            "auto_underexpose_strength" to SettingsItem("auto_underexpose_strength", SettingsViewType.SLIDER, "", value = 0f),
            "lut_intensity" to SettingsItem("lut_intensity", SettingsViewType.SLIDER, "", value = 1f),
            "color_temp" to SettingsItem("color_temp", SettingsViewType.SLIDER, "", value = 6500f),
            "color_tint" to SettingsItem("color_tint", SettingsViewType.SLIDER, "", value = 0f),
        )
        for (item in items) {
            defaults[item.id]?.let { d ->
                item.boolValue = d.boolValue
                item.value = d.value
                if (item.type == SettingsViewType.CHOICE) item.selectedOption = d.selectedOption
            }
            if (item.type == SettingsViewType.CURVE) item.curve = ToneCurve()
        }

        // 写回 prefs（主界面滑块栏的两项参数选择保持不变）
        prefs.edit().putBoolean("save_dng", false)
            .putBoolean("multi_frame", false)
            .putInt("multi_frame_count", 4)
            .putBoolean("auto_underexpose", true)
            .putFloat("auto_underexpose_strength", 0f)
            .putInt("white_level_offset", 0)
            .putFloat("tone_map_d", 0.59f)
            .putFloat("exposure_comp", 0f)
            .putFloat("shadow_lift", SHADOW_LIFT_DEFAULT)
            .putFloat("black_point", 0f)
            .putFloat("shadow_comp", 50f)
            .putFloat("saturation", 50f)
            .putFloat("lut_intensity", 1f)
            .putInt("color_temp_kelvin", 6500)
            .putInt("color_tint", 0)
            .apply()
        ToneCurve.save(prefs, ToneCurve())

        cameraController?.saveDng = false
        cameraController?.multiFrameCount = 1
        colorTempKelvin = 6500
        colorTint = 0
        updateColorTempGains()
        refreshBoundSliders()

        glSurfaceView.queueEvent {
            pipeline?.whiteLevelOffset = 0f
            pipeline?.toneMapD = 0.59f
            pipeline?.exposureComp = 0f
            pipeline?.blackPoint = 0f
            pipeline?.shadowComp = 50f
            pipeline?.saturation = 1.5f
            pipeline?.autoUnderexposeEnabled = true
            pipeline?.autoUnderexposeStrength = 0f
            pipeline?.lutIntensity = 1f
            pipeline?.setToneCurve(ToneCurve().toNativeArray())
            glSurfaceView.requestRender()
        }
        adapter.notifyDataSetChanged()
    }

    // ================= LUT 列表加载 =================

    private fun loadLutList() {
        if (!LutUtils.isStorageAuthorized(this)) {
            if (LutUtils.shouldRequestStorage(this)) LutUtils.requestStorageAccess(this)
            return
        }
        lutAdapter.loadFromDirectory(LutUtils.filtersDir())
    }

    // ================= 最后照片按钮 =================

    /** 从 MediaStore 查询所有照片并更新按钮（P2：查询整体移到后台线程）。 */
    private fun refreshLatestPhoto() {
        try {
            photoExecutor.execute {
                val baseUri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                val sortOrder = "${MediaStore.Images.Media.DATE_TAKEN} DESC"
                val ids = mutableListOf<Long>()
                try {
                    contentResolver.query(baseUri, arrayOf(MediaStore.Images.Media._ID), null, null, sortOrder)?.use { cur ->
                        while (cur.moveToNext()) {
                            ids.add(cur.getLong(0))
                        }
                    }
                } catch (e: Exception) {
                    Log.e(LOG_TAG, "Failed to query photos", e)
                    // 中途异常时 ids 可能是部分结果，显式清空以对齐旧实现的异常路径
                    ids.clear()
                }
                val uris = ids.map { Uri.withAppendedPath(baseUri, it.toString()).toString() }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    allPhotoUris = uris
                    currentPhotoIndex = 0
                    lastPhotoUri = allPhotoUris.firstOrNull() ?: ""
                    refreshLastPhotoButton()
                    val hasPhotos = allPhotoUris.isNotEmpty()
                    btnLastPhoto.isEnabled = hasPhotos
                    btnLastPhoto.alpha = if (hasPhotos) 1f else 0.35f
                }
            }
        } catch (_: RejectedExecutionException) {
            // Activity 已销毁、执行器已关闭
        }
    }

    /** 根据 lastPhotoUri 更新按钮图标（P2：解码移到后台线程，主线程只设置 drawable）。 */
    private fun refreshLastPhotoButton() {
        if (lastPhotoUri.isEmpty()) {
            setLastPhotoPlaceholder()
            return
        }
        val uri = Uri.parse(lastPhotoUri)
        val targetSize = (44 * resources.displayMetrics.density + 0.5f).toInt()
        val density = resources.displayMetrics.density
        try {
            photoExecutor.execute {
                var bmp: Bitmap? = null
                try {
                    var sampleSize = 1
                    contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        val opts = BitmapFactory.Options().apply {
                            inJustDecodeBounds = true
                        }
                        BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, opts)
                        while (opts.outWidth / (sampleSize * 2) > targetSize && opts.outHeight / (sampleSize * 2) > targetSize) {
                            sampleSize *= 2
                        }
                    }
                    contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        val opts = BitmapFactory.Options().apply {
                            inSampleSize = sampleSize
                        }
                        bmp = BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, opts)
                    }
                } catch (e: Exception) {
                    Log.e(LOG_TAG, "Failed to load photo thumbnail", e)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (bmp != null) {
                        val rounded = androidx.core.graphics.drawable.RoundedBitmapDrawableFactory.create(resources, bmp)
                        rounded.cornerRadius = (8 * density + 0.5f)
                        btnLastPhoto.setImageDrawable(rounded)
                        btnLastPhoto.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                        btnLastPhoto.background = null
                    } else {
                        setLastPhotoPlaceholder()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            // Activity 已销毁、执行器已关闭
        }
    }

    /** 左下角照片按钮的占位样式（无照片 / 加载失败共用）。 */
    private fun setLastPhotoPlaceholder() {
        btnLastPhoto.setImageResource(R.drawable.ic_photo)
        btnLastPhoto.scaleType = android.widget.ImageView.ScaleType.CENTER
        btnLastPhoto.background = ContextCompat.getDrawable(this, R.drawable.btn_icon_md_bg)
    }

    companion object {
        private const val HEAVY = 1           // 边界大震 50ms
        private const val TICK = 2             // 调节小震 6ms
        private const val TICK_THROTTLE = 20   // 每差 20 进度震一次（分辨率10000时共~500次）
        private const val PREVIEW_SCALE = 0.95f  // 预览画面缩放系数
    }

    // ================= 启动 / 探测 =================

    /** 首次启动：探测所有支持 RAW 的物理镜头（只静态），存本地后进拍照界面。 */
    private fun startDetection() {
        startBackgroundThread()
        backgroundHandler?.post {
            val lenses = discoverLenses()
            StartupTrace.mark("discoverLenses done (${lenses.size} lenses)")
            LensStore.save(this@MainActivity, lenses)
            runOnUiThread {
                stopBackgroundThread()
                enterCameraUI(lenses)
            }
        }
    }

    /** 进入拍照界面：按焦距升序生成镜头按钮。 */
    private fun enterCameraUI(lenses: List<LensInfo>) {
        lensList = lenses.sortedWith(compareBy({ it.lensFacing == CameraMetadata.LENS_FACING_FRONT }, { it.focalLength }))
        lensButtonBar.removeAllViews()
        val btnHeight = resources.getDimensionPixelSize(R.dimen.lens_btn_height)
        val btnMarginH = resources.getDimensionPixelSize(R.dimen.spacing_xs)
        val cornerRadius = resources.getDimension(R.dimen.corner_medium)
        for (lens in lensList) {
            val btn = MaterialButton(this).apply {
                text = if (lens.lensFacing == CameraMetadata.LENS_FACING_FRONT) "自拍"
                       else formatFocalLength(lens.focalLength, lens)
                isAllCaps = false
                minimumHeight = 0
                shapeAppearanceModel = shapeAppearanceModel.toBuilder()
                    .setAllCornerSizes(cornerRadius)
                    .build()
                setTag(lens)
                setOnClickListener { onLensButtonClick(lens) }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, btnHeight
                ).apply { setMargins(btnMarginH, 0, btnMarginH, 0) }
            }
            lensButtonBar.addView(btn)
        }
        // 默认选上次使用的镜头，无记录则选焦距中位数
        if (lensList.isNotEmpty()) {
            val lastId = LensStore.loadLastLensId(this)
            val lastLens = lastId?.let { id -> lensList.find { LensStore.lensId(it) == id } }
            selectLens(lastLens ?: lensList[lensList.size / 2])
        }
    }

    /** 镜头按钮：点其它镜头 = 切换（并重置 1×）；点当前镜头 = 切换 2× 数码变焦。 */
    private fun onLensButtonClick(lens: LensInfo) {
        if (selectedLens !== lens) {
            val wasZoomed = zoom2xEnabled
            zoom2xEnabled = false
            if (wasZoomed) applyZoomToPipeline()
            selectLens(lens)
        } else {
            toggleDigitalZoom()
        }
    }

    private fun currentZoomFactor(): Float = if (zoom2xEnabled) 2f else 1f

    private fun toggleDigitalZoom() {
        zoom2xEnabled = !zoom2xEnabled
        applyZoomToPipeline()
        refreshLensButtonStyles()
        triggerHaptic(TICK)
    }

    private fun applyZoomToPipeline() {
        val zoom = currentZoomFactor()
        glSurfaceView.queueEvent {
            pipeline?.setDigitalZoom(zoom)
            glSurfaceView.requestRender()
        }
    }

    private fun selectLens(lens: LensInfo) {
        StartupTrace.mark("selectLens(${lens.logicalCameraId}:${lens.physicalCameraId ?: ""}) called")
        ensurePermission {
            // 切换镜头时先保存上一支镜头的位置及半自动 AE 收敛值；首次加载（selectedLens==null）不覆盖已存值
            if (selectedLens != null) {
                LensStore.saveSliderProgress(this, shutterProgress, isoProgress,
                    manualController?.iso ?: 100,
                    manualController?.exposureTimeNs ?: ManualController.DEFAULT_EXPOSURE_NS)
            }

            selectedLens = lens
            LensStore.saveLastLensId(this, LensStore.lensId(lens))
            refreshLensButtonStyles()

            // 根据镜头实际能力初始化手动曝光档位
            manualController?.initFromLens(lens)
            // 恢复全局滑块位置（所有镜头共用）
            val saved = LensStore.loadSliderProgress(this)
            shutterProgress = (saved?.shutterProgress ?: 0).coerceIn(0, ManualController.SHUTTER_RESOLUTION)
            isoProgress = (saved?.isoProgress ?: 0).coerceIn(0, ManualController.ISO_RESOLUTION)
            // 代码设置滑块值（fromUser=false）不会触发监听器，需手动刷新绑定与标签
            refreshBoundSliders()
            updateLabelForShutter(shutterProgress)
            updateLabelForIso(isoProgress)
            // ★ 同步 ManualController 状态（isManualExposure / 实际值），
            // 否则相机打开后 startRawRepeating 的 applyTo 不会切 AE_MODE_OFF
            manualController?.updateFromSliders(shutterProgress, isoProgress)

            // 恢复半自动 AE 的自动轴收敛值，防止 app 重启后从过低的默认值起步导致画面偏暗
            if (saved != null) {
                val mc = manualController
                if (mc != null) {
                    if (!mc.isShutterManual && saved.autoExposureNs > 0) {
                        mc.exposureTimeNs = saved.autoExposureNs.coerceIn(mc.exposureMinNs, mc.exposureMaxNs)
                    }
                    if (!mc.isIsoManual && saved.autoIso > 0) {
                        mc.iso = saved.autoIso.coerceIn(mc.sensitivityMin, mc.sensitivityMax)
                    }
                }
            }

            // 切换镜头：暂存新镜头参数并丢弃旧镜头残留帧。
            // 参数不立即应用——等到新会话 onConfigured（新镜头首帧前）才真正写到 pipeline，
            // 否则 GL 线程可能用新参数重绘旧帧，导致偏色/颠倒/CFA 错乱。
            pendingLensParams = lens
            previewDropFrames = true
            firstPreviewFrameLogged = false
            openSelectedLensPreview()
        }
    }

    /** 遍历镜头按钮，选中项高亮，其余恢复默认；选中项在 2× 时追加标记。 */
    private fun refreshLensButtonStyles() {
        for (i in 0 until lensButtonBar.childCount) {
            val child = lensButtonBar.getChildAt(i)
            if (child is MaterialButton) {
                val isSelected = child.tag === selectedLens
                val lens = child.tag as? LensInfo
                if (lens != null) {
                    val base = if (lens.lensFacing == CameraMetadata.LENS_FACING_FRONT) "自拍"
                               else formatFocalLength(lens.focalLength, lens)
                    child.text = if (isSelected && zoom2xEnabled) "$base 2×" else base
                }
                if (isSelected) {
                    child.backgroundTintList = android.content.res.ColorStateList.valueOf(
                        getAttrColor(R.attr.accentColor))
                    child.setTextColor(getAttrColor(R.attr.onAccentColor))
                } else {
                    child.backgroundTintList = android.content.res.ColorStateList.valueOf(
                        getAttrColor(R.attr.surfaceLight))
                    child.setTextColor(getAttrColor(R.attr.iconPrimary))
                }
            }
        }
    }

    /** 把镜头静态参数（黑电平/白电平/CCM/CFA/forwardMatrix/orientation）设置到 pipeline。 */
    private fun applyLensParamsToPipeline(lens: LensInfo) {
        val p = pipeline ?: return
        // 新镜头会话就绪、即将接收新帧：作废旧的残留帧（防御），随后新帧会立即填充
        p.rawBuffer = null
        p.rawShorts = null
        // 黑电平：LensInfo 存的是 BlackLevelPattern.toString()，如 "[64, 64], [64, 64]"
        val bl = parseBlackLevel(lens.blackLevelPattern)
        p.blackLevelR = bl[0]; p.blackLevelG = bl[1]; p.blackLevelB = bl[2]
        p.whiteLevel = lens.whiteLevel.toFloat().coerceAtLeast(1f)
        // CFA 排列类型：0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR
        p.cfaType = lens.colorFilterArrangement
        // CCM：本版用 forwardMatrix1（D65 参考）。LensInfo 存了 toString 文本，解析成 9 个 float
        val mat = parseColorMatrix(lens.forwardMatrix1)
        p.setCCM(mat)
        // 传感器安装角度 + 自拍镜像
        p.orientation = lens.sensorOrientation
        p.mirror = (lens.lensFacing == CameraMetadata.LENS_FACING_FRONT)
        // 新会话就绪后恢复当前数码变焦状态（GL 上下文重建 / onResume 重开也走这里）
        p.setDigitalZoom(currentZoomFactor())
        // 切换镜头时清空旧的 LSC 数据，等待新帧的增益图
        p.lscGainMap = null
        p.lscGridCols = 0
        p.lscGridRows = 0
        // 诊断
        val sb = StringBuilder("lensParams bl=[${bl[0]},${bl[1]},${bl[2]}] wl=${lens.whiteLevel} " +
            "cfa=${cfaName(lens.colorFilterArrangement)}(${lens.colorFilterArrangement}) " +
            "orient=${lens.sensorOrientation} mirror=${p.mirror} ccm=")
        for (i in mat.indices) sb.append("%.3f ".format(mat[i]))
        sb.append("\n  fwdMat1=${lens.forwardMatrix1}")
        android.util.Log.d("ClassicCamera", sb.toString())
    }

    private fun applyPreviewAspect(imageAspect: Float) {
        val p = pipeline ?: return
        if (p.rawW <= 0 || p.rawH <= 0) return
        val container = glSurfaceView.parent as? View ?: return
        val parentW = (container.parent as? View)?.width ?: container.width
        if (parentW <= 0) return
        val lp = container.layoutParams as ViewGroup.MarginLayoutParams
        val scaledW = (parentW * PREVIEW_SCALE).toInt().coerceAtLeast(1)
        val marginH = (parentW - scaledW) / 2
        val targetHeight = (scaledW / imageAspect).toInt().coerceAtLeast(1)
        if (lp.height != targetHeight || lp.width != scaledW || lp.leftMargin != marginH) {
            lp.width = scaledW
            lp.height = targetHeight
            lp.leftMargin = marginH
            lp.rightMargin = marginH
            container.layoutParams = lp
        }
    }

    /** 用当前选中镜头打开 RAW 预览。 */
    private fun openSelectedLensPreview() {
        val lens = selectedLens ?: return
        StartupTrace.mark("openSelectedLensPreview begin")
        startBackgroundThread()
        val controller = cameraController ?: CameraController(this, cameraManager, backgroundHandler!!).also {
            cameraController = it
            it.manualController = manualController  // 注入手动曝光控制器
            // 新镜头会话配置完成（新镜头首帧前）：应用暂存的静态参数并放行渲染
            it.onPreviewReady = {
                StartupTrace.mark("Camera onPreviewReady (session configured)")
                val pl = pendingLensParams
                if (pl != null) {
                    applyLensParamsToPipeline(pl)
                    pendingLensParams = null
                }
                previewDropFrames = false
            }
            it.onExposureComplete = { stopCaptureVibration() }
            it.onPhotoSaved = { uri ->
                if (uri != null) {
                    lastPhotoUri = uri.toString()
                    runOnUiThread { refreshLastPhotoButton() }
                }
                runOnUiThread { ensureMediaPermission { refreshLatestPhoto() } }
            }
            it.saveDng = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean("save_dng", true)
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            it.multiFrameCount = if (prefs.getBoolean("multi_frame", false)) loadMultiFrameCount(prefs) else 1
            // GPU JPEG 处理器：通过 queueEvent 在 GL 线程渲染，CountDownLatch 同步等待
            // 返回 null 则跳过 JPEG 保存
            it.gpuJpegProcessor = { rawShorts, w, h, blR, blG, blB, wl, wbR, wbG, wbB, ccm, cfa, zoom ->
                val latch = CountDownLatch(1)
                var bitmap: Bitmap? = null
                val gains = colorTempGains
                it.pendingCaptureLatch = latch
                glSurfaceView.queueEvent {
                    try {
                        bitmap = pipeline?.renderCaptureToBitmap(
                            rawShorts, w, h, blR, blG, blB, wl,
                            wbR * gains[0], wbG * gains[1], wbB * gains[2], ccm, cfa, zoom
                        )
                        if (bitmap == null) {
                            Log.w(LOG_TAG, "GPU JPEG: pipeline returned null")
                        }
                    } catch (e: Exception) {
                        Log.e(LOG_TAG, "GPU JPEG render failed: ${e.message}", e)
                    }
                    latch.countDown()
                }
                latch.await()
                it.pendingCaptureLatch = null
                // 根据快门时快照的手机朝向旋转 JPEG 像素（不依赖 EXIF Orientation）
                val captureOrientation = cameraController?.deviceOrientation ?: deviceOrientation
                bitmap?.let { bmp -> rotateBitmap(bmp, captureOrientation) } ?: bitmap
            }
            // GPU 多帧融合处理器（在 GL 线程运行，CountDownLatch 同步）
            val aligner = gpuAlignMerge
            if (aligner != null) {
                it.gpuMultiFrameProcessor = { frames, w, h, numTx, numTy, wl ->
                    val latch = CountDownLatch(1)
                    var result: ShortArray? = null
                    var error: Exception? = null
                    it.pendingCaptureLatch = latch
                    glSurfaceView.queueEvent {
                        try {
                            if (!alignerInitDone) {
                                aligner.init()
                                alignerInitDone = true
                                Log.d(LOG_TAG, "GPU multi-frame pipeline ready = ${aligner.isSupported()}")
                            }
                            result = aligner.process(frames, w, h, numTx, numTy, wl)
                        } catch (e: Exception) {
                            Log.e(LOG_TAG, "GPU multi-frame failed", e)
                            error = e
                        }
                        latch.countDown()
                    }
                    latch.await()
                    it.pendingCaptureLatch = null
                    if (error != null) throw RuntimeException("GPU multi-frame failed", error)
                    result!!
                }
            }
        }
        controller.onFocusReset = { runOnUiThread { findViewById<View>(R.id.focusIndicator).visibility = View.GONE } }
        // 实时曝光参数回调：自动模式时从 CaptureResult 读取实际值
        controller.onExposureInfo = { iso, exposureNs ->
            runOnUiThread {
                if (iso != null && exposureNs != null) {
                    tvStatusShutter.text = "快门 ${ManualController.formatExposureNs(exposureNs)}"
                    tvStatusIso.text = "ISO $iso"
                }
            }
        }
        // 每帧 RAW 数据回调：更新 pipeline 参数并请求 GL 重绘
        controller.onRawFrame = rawFrame@ { buf, w, h, wbR, wbG, wbB, blR, blG, blB, wl ->
            // 切换镜头期间丢弃残留帧：避免旧帧被新参数重绘（偏色/颠倒/CFA 错乱）
            if (previewDropFrames) return@rawFrame
            if (!firstPreviewFrameLogged) {
                firstPreviewFrameLogged = true
                StartupTrace.mark("first RAW preview frame (${w}x$h)")
            }
            val p = pipeline
            if (p != null) {
                p.rawBuffer = buf
                p.rawW = w; p.rawH = h
                val rotated = (p.orientation == 90 || p.orientation == 270)
                val imageAspect = if (rotated) h.toFloat() / w.toFloat()
                                  else w.toFloat() / h.toFloat()
                if (imageAspect > 0f && imageAspect != lastAppliedPreviewAspect) {
                    lastAppliedPreviewAspect = imageAspect
                    runOnUiThread { applyPreviewAspect(imageAspect) }
                }
                val gains = colorTempGains
                p.wbR = wbR * gains[0]; p.wbG = wbG * gains[1]; p.wbB = wbB * gains[2]
                // 动态黑/白电平（null = 帧级数据尚未到达，保持 applyLensParams 设置的静态值）
                if (blR != null && blG != null && blB != null) {
                    p.blackLevelR = blR; p.blackLevelG = blG; p.blackLevelB = blB
                }
                if (wl != null) p.whiteLevel = wl
                // 桥接 LSC gain map 数据
                controller.lscGainMap?.let { lsc ->
                    p.lscGainMap = lsc
                    p.lscGridCols = controller.lscGridCols
                    p.lscGridRows = controller.lscGridRows
                }
                glSurfaceView.requestRender()
            }
        }
        controller.open(lens)
        // 确保手动控制器始终注入（不论是新创建还是复用的 CameraController）
        controller.manualController = manualController
    }

    /**
     * 遍历所有支持 RAW_SENSOR 的物理镜头，收集静态数据为 LensInfo。不打开相机。
     */
    private fun discoverLenses(): List<LensInfo> {
        val lenses = mutableListOf<LensInfo>()
        val claimedPhysical = mutableSetOf<String>()

        for (id in cameraManager.cameraIdList) {
            val characteristics = cameraManager.getCameraCharacteristics(id)
            val physicalIds: Set<String> = if (Build.VERSION.SDK_INT >= 28) {
                characteristics.physicalCameraIds
            } else emptySet()

            if (physicalIds.isNotEmpty()) {
                // 逻辑相机与它的物理子镜头是两条都可能提供 RAW 的路径。
                // 先收集各物理子镜头。
                var childRawCount = 0
                for (physId in physicalIds) {
                    claimedPhysical.add(physId)
                    val physChar = cameraManager.getCameraCharacteristics(physId)
                    if (supportsRaw(physChar)) {
                        childRawCount++
                        lenses.add(buildLensInfo(id, physId, physChar,
                            "Physical[$physId] (under Logical[$id])"))
                    }
                }
                // 若子镜头都不支持 RAW，但逻辑镜头自身支持（部分 OEM/老设备只在
                // 逻辑流上报 CAPABILITY_RAW），补上逻辑镜头本身，避免整支主摄被漏掉。
                if (childRawCount == 0 && supportsRaw(characteristics)) {
                    lenses.add(buildLensInfo(id, null, characteristics, "Logical[$id]"))
                }
            } else {
                if (id !in claimedPhysical && supportsRaw(characteristics)) {
                    lenses.add(buildLensInfo(id, null, characteristics, "Camera[$id]"))
                }
            }
        }

        // 兜底去重：同一传感器可能既以独立镜头身份出现、又被其逻辑父镜头收集，
        // 以 lensId（logical:physical）为键去重，保证与遍历顺序无关。
        val seen = mutableSetOf<String>()
        return lenses.filter { seen.add(LensStore.lensId(it)) }
    }

    private fun buildLensInfo(
        logicalCameraId: String,
        physicalCameraId: String?,
        characteristics: CameraCharacteristics,
        label: String
    ): LensInfo {
        val focalLengths = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val apertures = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
        val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
        val pixelArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val cfa = characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
        val whiteLevel = characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
        val ill1 = characteristics.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)
        val ill2 = if (Build.VERSION.SDK_INT >= 28)
            characteristics.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2) else null
        val configMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawMaxSize = configMap?.getOutputSizes(android.graphics.ImageFormat.RAW_SENSOR)
            ?.maxByOrNull { it.width * it.height }
        val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0

        // 读取动态范围支持的曝光/ISO 边界，供手动模式使用
        val expRangeObj = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val expMinNs = expRangeObj?.lower ?: 100_000L
        val expMaxNs = expRangeObj?.upper ?: 1_000_000_000L
        val sensRangeObj = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val sensMin = sensRangeObj?.lower ?: 100
        val sensMax = sensRangeObj?.upper ?: 12_800

        // 传感器物理尺寸 → 35mm 等效焦距换算
        val physSize = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val sensorW = physSize?.width ?: 0f
        val sensorH = physSize?.height ?: 0f

        Log.d(LOG_TAG, "buildLensInfo ${label}: exposure=[${expMinNs}ns, ${expMaxNs}ns] (${formatExpRange(expMinNs, expMaxNs)}) sensitivity=[$sensMin, $sensMax] sensor=[${sensorW}x${sensorH}mm]")

        // 打印等效焦距以便验证
        val diag = sqrt((sensorW * sensorW + sensorH * sensorH).toDouble())
        val cropFactor = if (diag > 0) 43.27 / diag else 0.0
        if (cropFactor > 0) {
            val focalLength = focalLengths?.firstOrNull() ?: 0f
            Log.d(LOG_TAG, "  → cropFactor=${"%.1f".format(cropFactor)} actualFocal=${"%.1f".format(focalLength)}mm equiv=${(focalLength * cropFactor).roundToInt()}mm")
        }

        return LensInfo(
            logicalCameraId = logicalCameraId,
            physicalCameraId = physicalCameraId,
            label = label,
            focalLength = focalLengths?.firstOrNull() ?: 0f,
            aperture = apertures?.firstOrNull() ?: 0f,
            lensFacing = facing ?: -1,
            pixelArraySize = pixelArray?.let { "${it.width}x${it.height}" } ?: "",
            activeArraySize = activeArray?.toString() ?: "",
            colorFilterArrangement = cfa ?: -1,
            rawMaxSize = rawMaxSize?.let { "${it.width}x${it.height}" } ?: "",
            whiteLevel = whiteLevel ?: 0,
            referenceIlluminant1 = (ill1?.toInt() ?: -1),
            referenceIlluminant2 = (ill2?.toInt() ?: -1),
            blackLevelPattern = characteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.toString() ?: "",
            calibrationTransform1 = characteristics.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)?.toString() ?: "",
            calibrationTransform2 = characteristics.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)?.toString() ?: "",
            colorTransform1 = characteristics.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)?.toString() ?: "",
            colorTransform2 = characteristics.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)?.toString() ?: "",
            forwardMatrix1 = characteristics.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)?.toString() ?: "",
            forwardMatrix2 = characteristics.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)?.toString() ?: "",
            sensorOrientation = sensorOrientation,
            exposureTimeMinNs = expMinNs,
            exposureTimeMaxNs = expMaxNs,
            sensitivityMin = sensMin,
            sensitivityMax = sensMax,
            sensorWidthMm = sensorW,
            sensorHeightMm = sensorH
        )
    }

    private fun supportsRaw(characteristics: CameraCharacteristics): Boolean {
        val caps = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return false
        return caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
    }

    // ================= 辅助 =================

    /**
     * 将屏幕触摸坐标（归一化 [0,1]）映射到传感器归一化坐标，供 focusOnPoint 使用。
     * 逆运算 OpenGL 顶点着色器的 transform：aspectScale → 镜像 → 旋转
     */
    private fun viewToSensorNorm(normX: Float, normY: Float, viewW: Int, viewH: Int): Pair<Float, Float>? {
        val lens = selectedLens ?: return null
        val p = pipeline ?: return null
        if (p.rawW <= 0 || p.rawH <= 0) return null

        val orientation = lens.sensorOrientation
        val rotated = orientation == 90 || orientation == 270
        val imageAspect = if (rotated) p.rawH.toFloat() / p.rawW.toFloat()
                          else p.rawW.toFloat() / p.rawH.toFloat()
        val viewAspect = viewW.toFloat() / viewH.toFloat()

        // 逆 letterbox（aspectScale 缩放）
        val ax = if (imageAspect > viewAspect) 1f else imageAspect / viewAspect
        val ay = if (imageAspect > viewAspect) viewAspect / imageAspect else 1f
        var u = (normX - (1f - ax) / 2f) / ax
        var v = (normY - (1f - ay) / 2f) / ay
        u = u.coerceIn(0f, 1f)
        v = v.coerceIn(0f, 1f)

        // 数码变焦：屏幕 UV → 全画幅显示 UV（裁切前的坐标），再交给 mirror/rotate 逆变换
        val (displayU, displayV) = ZoomCrop.viewToDisplay(u, v, ZoomCrop.centered(currentZoomFactor()))
        u = displayU
        v = displayV

        // 直接应用顶点着色器的 forward 变换：screen → [mirror] → [rotate] → sensor
        // 着色器：uv = aTexCoord; if(mirror) uv.x = 1-uv.x; vUV = f(uv)
        val mx = if (lens.lensFacing == CameraMetadata.LENS_FACING_FRONT) 1f - u else u
        val my = v
        val (sx, sy) = when (orientation) {
            0    -> Pair(mx, 1f - my)
            90   -> Pair(my, 1f - mx)
            180  -> Pair(1f - mx, my)
            270  -> Pair(1f - my, mx)
            else -> Pair(mx, 1f - my)
        }
        return Pair(sx, sy)
    }

    private fun formatFocalLength(f: Float, lens: LensInfo): String {
        val equiv = if (lens.sensorWidthMm > 0f && lens.sensorHeightMm > 0f) {
            val diag = sqrt((lens.sensorWidthMm * lens.sensorWidthMm + lens.sensorHeightMm * lens.sensorHeightMm).toDouble())
            val cropFactor = 43.27 / diag  // 35mm 全画幅对角线 43.27mm
            (f * cropFactor).roundToInt()
        } else null
        return if (equiv != null && equiv > 0) "${equiv}mm" else "${f}mm"
    }

    private fun cfaName(cfa: Int): String = when (cfa) {
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
        else -> "CFA?$cfa"
    }

    /** 曝光时间纳秒 → 可读范围文本，如 "1/8000~30s"。 */
    private fun formatExpRange(minNs: Long, maxNs: Long): String {
        fun fmt(ns: Long): String {
            val s = ns / 1_000_000_000.0
            return if (s >= 1.0) "%.0fs".format(s)
            else "1/%.0f".format(1.0 / s)
        }
        return "${fmt(minNs)}~${fmt(maxNs)}"
    }

    private fun startBackgroundThread() {
        if (backgroundThread != null) return
        backgroundThread = HandlerThread("CameraBackground").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try { backgroundThread?.join(); backgroundThread = null; backgroundHandler = null }
        catch (e: Exception) { Log.e(LOG_TAG, "Stop Thread Err", e) }
    }

    // ================= 权限管理 =================

    /** 检查权限：有则立即执行 action，无则请求权限并暂存，授予后自动重试。 */
    private fun ensurePermission(action: () -> Unit) {
        if (checkCameraPermission()) {
            action()
        } else {
            pendingPermissionAction = action
            requestCameraPermission()
        }
    }

    private fun checkCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun requestCameraPermission() {
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 101)
    }

    private fun ensureMediaPermission(action: () -> Unit) {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            Manifest.permission.READ_MEDIA_IMAGES
        else
            Manifest.permission.READ_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingMediaPermissionAction = action
            ActivityCompat.requestPermissions(this, arrayOf(perm), 102)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            // 优先执行权限授予前被中断的操作
            val pending = pendingPermissionAction
            pendingPermissionAction = null
            if (pending != null) {
                pending()
            } else if (lensList.isEmpty()) {
                // 无 pending 且无镜头（首次启动），走探测
                startDetection()
            }
        } else if (requestCode == 102 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            val pending = pendingMediaPermissionAction
            pendingMediaPermissionAction = null
            pending?.invoke()
        } else {
            if (requestCode == 101) {
                pendingPermissionAction = null
                Toast.makeText(this, "相机权限是必需的", Toast.LENGTH_SHORT).show()
            } else if (requestCode == 102) {
                pendingMediaPermissionAction = null
                Toast.makeText(this, "需要存储权限才能访问照片", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ---- 加速度传感器：设备朝向检测 ----
    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val x = event.values[0]  // 重力 X 分量
            val y = event.values[1]  // 重力 Y 分量
            deviceOrientation = when {
                kotlin.math.abs(x) > kotlin.math.abs(y) -> if (x > 0) 270 else 90
                else -> if (y > 0) 0 else 180
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    override fun onPause() {
        super.onPause()
        accelerometerSensor?.let { sensorManager?.unregisterListener(sensorListener) }
        cameraController?.close()
        cameraController = null
        glSurfaceView.onPause()
        captureVibHandler.removeCallbacksAndMessages(null)
        captureVibRunning = false
    }

    override fun onResume() {
        super.onResume()
        StartupTrace.mark("onResume begin")
        accelerometerSensor?.let { sensorManager?.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_UI) }
        glSurfaceView.onResume()
        if (cameraOpenedOnCreate) {
            // onCreate 已打开相机，这次 resume 不再重开（否则会 teardown 后重开）
            cameraOpenedOnCreate = false
            StartupTrace.mark("onResume skip reopen (already opened in onCreate)")
        } else {
            selectedLens?.let { selectLens(it) }
        }
        StartupTrace.mark("onResume selectLens done")
        loadLutList()
        refreshLatestPhoto()
        StartupTrace.mark("onResume end")
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraController?.close()
        stopBackgroundThread()
        gpuAlignMerge?.let { aligner ->
            glSurfaceView.queueEvent { aligner.release() }
        }
        // P2/P3：丢弃排队中的 IO 任务；在途任务的 UI 回帖已被 isDestroyed 守卫拦下
        photoExecutor.shutdownNow()
        lutExecutor.shutdownNow()
    }

    // ---- ColorSpaceTransform / BlackLevelPattern 文本解析（LensInfo 存的 toString） ----
}
