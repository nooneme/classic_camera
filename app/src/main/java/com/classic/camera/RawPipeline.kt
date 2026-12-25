package com.classic.camera

import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLES31
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class RawPipeline : GLSurfaceView.Renderer {

    companion object {
        private const val GL_R16 = 0x822A
        private const val GL_R16F = 0x822D
        private const val GL_R16UI = 0x8234
        private const val GL_RGBA16F = 0x881A
        private const val GL_HALF_FLOAT = 0x140B
        private const val GL_R8 = 0x8229
        private const val RCD_WG = 16
        private const val SHADER_STORAGE_BARRIER = 0x00000002

        /** 静态图套滤镜时的分块边长：限制单次回读的直连内存，避免大图 OOM。 */
        private const val LUT_TILE_SIZE = 1024
    }



    // ---- 供外部更新参数 ----
    var rawWidth: Int = 0
        private set
    var rawHeight: Int = 0
        private set

    @Volatile var rawShorts: ShortArray? = null
    /** ByteBuffer 路径（预览用，跳过 ShortArray 中间分配）。position=0, limit=w*h*2。 */
    @Volatile var rawBuffer: java.nio.ByteBuffer? = null
    @Volatile var rawW: Int = 0
    @Volatile var rawH: Int = 0
    var blackLevelR = 0.0f
    var blackLevelG = 0.0f
    var blackLevelB = 0.0f
    var whiteLevel = 1023f
    @Volatile var blackLevelOffset = 0f
    @Volatile var whiteLevelOffset = 0f
    var wbR = 1f; var wbG = 1f; var wbB = 1f
    var ccm = FloatArray(9) { if (it % 4 == 0) 1f else 0f }
    var orientation: Int = 90
    var mirror: Boolean = false
    var cfaType = 2

    // ---- 数码变焦（仅预览/JPEG 裁切，DNG 仍保留全画幅）----
    @Volatile var digitalZoomFactor: Float = 1f
        private set

    fun setDigitalZoom(factor: Float) {
        digitalZoomFactor = factor.coerceIn(1f, 2f)
    }

    // ---- 黑电平扣除中间 Pass ----
    private var progBlSub = 0
    private var blFbo = 0
    private var blTexId = 0
    private var blTexW = 0
    private var blTexH = 0

    // ---- LSC 增益中间 Pass ----
    private var progLsc = 0
    private var progLscRgb = 0
    private var lscBufFbo = 0
    private var lscBufTexId = 0
    private var lscBufW = 0
    private var lscBufH = 0

    // ---- CFA 重排中间 Pass ----
    private var progCfaReorder = 0
    private var cfaBufFbo = 0
    private var cfaBufTexId = 0
    private var cfaBufW = 0
    private var cfaBufH = 0

    // ---- WB 归一化中间 Pass ----
    private var progWb = 0
    private var wbBufFbo = 0
    private var wbBufTexId = 0
    private var wbBufW = 0
    private var wbBufH = 0

    // ---- MHC 去马赛克中间 Pass ----
    private var progMhcDemosaic = 0
    private var mhcBufFbo = 0
    private var mhcBufTexId = 0
    private var mhcBufW = 0
    private var mhcBufH = 0

    // ---- 后处理（CCM/色调映射/曲线/Gamma/LUT）----
    private var progPostProcess = 0
    private var progCcm = 0
    private var ccmBufFbo = 0
    private var ccmBufTexId = 0
    private var ccmBufW = 0
    private var ccmBufH = 0
    private var progToneMap = 0
    private var toneMapBufFbo = 0
    private var toneMapBufTexId = 0
    private var toneMapBufW = 0
    private var toneMapBufH = 0
    private var progToneCurve = 0
    private var curveBufFbo = 0
    private var curveBufTexId = 0
    private var curveBufW = 0
    private var curveBufH = 0
    private var progGamma = 0
    private var gammaBufFbo = 0
    private var gammaBufTexId = 0
    private var gammaBufW = 0
    private var gammaBufH = 0

    @Volatile var toneMapD = 0.59f
    @Volatile var toneMapE = 0.14f

    // ---- 线性域色调映射（RawTherapee 风格 ①②③）----
    @Volatile var exposureComp = 0f        // EV，expScale = 2^EV
    @Volatile var blackPoint = 0f          // 黑点 -100..100（映射 b = ±0.2）
    @Volatile var shadowComp = 50f         // 阴影压缩 0..100

    private var rawDirectBuf: java.nio.ByteBuffer? = null
    private var texAllocated = false
    private var texW = 0
    private var texH = 0

    // ---- 着色器程序 ----
    private var progBlit = 0

    private var texId = 0

    // ---- LUT 滤镜 ----
    @Volatile var lutFloatArray: FloatArray? = null
    @Volatile var lutSize: Int = LutUtils.LUT_SIZE
    private var lutTextureId = 0
    private var lutEnabled = false
    @Volatile var lutIntensity: Float = 1f
    /**
     * 显示域饱和度增益（在 Gamma + LUT 之后按亮度保真混合）：1.0 = 不变。
     * 仅对拍摄管线生效；静态图套滤镜路径固定为 1.0。
     */
    @Volatile var saturation: Float = 1f
    /** P3 首帧门控：true 时 onDrawFrame 提前返回（保持黑屏），等待启动期 LUT 异步恢复完成。 */
    @Volatile var lutRestorePending = false

    // ---- 色调曲线 ----
    @Volatile var toneCurvePoints: FloatArray? = null
    private var toneCurveTexId = 0
    @Volatile var toneCurveDirty = false

    // ---- 阴影/黑点曲线 LUT（②，亮度→增益）----
    private var shCurveTexId = 0
    private var lastBlackPoint = 0f
    private var lastShadowComp = 50f
    private var shCurveDirty = true

    // ---- 自动欠曝校正（小图直方图全局曲线 + 1/8 分辨率局部增益图） ----
    @Volatile var autoUnderexposeEnabled = false
        set(value) {
            field = value
            autoForceMeter = true
        }
    @Volatile var autoUnderexposeStrength: Float = 0.55f
        set(value) {
            field = value.coerceIn(0f, 1f)
            autoCurveDirty = true
        }
    @Volatile private var autoForceMeter = true
    @Volatile private var autoCurveDirty = true
    private var autoMeterInit = false
    private var autoMeterFrame = 0
    private var autoPMid = 0.18f
    private var autoPLow = 0f
    private var autoPHigh = 1f

    private var progAutoMeter = 0
    private var progAutoLuma = 0
    private var progAutoBilateral = 0
    private var progAutoGain = 0
    private lateinit var uniAutoMeter: AutoMeterUniforms
    private lateinit var uniAutoLuma: AutoLumaUniforms
    private lateinit var uniAutoBilateral: AutoBilateralUniforms
    private lateinit var uniAutoGain: AutoGainUniforms

    private var autoCurveTexId = 0
    private var autoMeterFbo = 0
    private var autoMeterTexId = 0
    private var autoLumaFbo = 0
    private var autoLumaTexId = 0
    private var autoLumaW = 0
    private var autoLumaH = 0
    private var autoSmoothFbo = 0
    private var autoSmoothTexId = 0
    private var autoSmoothW = 0
    private var autoSmoothH = 0
    private var autoGainFbo = 0
    private var autoGainTexId = 0
    private var autoGainW = 0
    private var autoGainH = 0
    private var autoReadBuf: ByteBuffer? = null
    private var autoMeterPbo = 0
    private var autoMeterSync = 0L
    private var autoMeterPending = false

    // ---- LSC 镜头阴影校正 ----
    @Volatile var lscGainMap: FloatArray? = null
    @Volatile var lscGridCols: Int = 0
    @Volatile var lscGridRows: Int = 0
    private var lscTexId = 0
    private var lastGainMapRef: FloatArray? = null

    // ---- Bayer 降采样预览 Pass ----
    @Volatile var bayerDsScale = 2
    private var progBayerDs = 0
    private var bayerDsBufFbo = 0
    private var bayerDsBufTexId = 0
    private var bayerDsBufW = 0
    private var bayerDsBufH = 0

    // ---- RCD 计算管线 ----
    private var rcdInitialized = false
    private var rcdEnabled = false
    private var rcdPopulateProg = 0
    private var rcdStep1Prog = 0
    private var rcdStep2Prog = 0
    private var rcdStep3Prog = 0
    private var rcdStep40Prog = 0
    private var rcdStep41Prog = 0
    private var rcdStep42Prog = 0
    private var rcdStep43Prog = 0
    private var rcdWriteProg = 0
    private val rcdSsbo = IntArray(9)
    private var rcdRawTexId = 0
    private var rcdOutTexId = 0
    private var rcdBufW = 0
    private var rcdBufH = 0

    // ---- 黑电平扣除 Pass Uniforms ----
    private class BlSubUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uRawTex = 0
        var uBlackLevel = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0

        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uRawTex = GLES30.glGetUniformLocation(id, "uRawTex")
            uBlackLevel = GLES30.glGetUniformLocation(id, "uBlackLevel")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
        }
    }

    private lateinit var uniBlSub: BlSubUniforms

    // ---- Bayer 降采样 Pass Uniforms ----
    private class BayerDsUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uRawTex = 0; var uCfaPattern = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0

        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uRawTex = GLES30.glGetUniformLocation(id, "uRawTex")
            uCfaPattern = GLES30.glGetUniformLocation(id, "uCfaPattern")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
        }
    }

    private lateinit var uniBayerDs: BayerDsUniforms

    // ---- LSC 增益 Pass Uniforms ----
    private class LscUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uInputTex = 0
        var uLscGainTex = 0; var uLscGridSize = 0; var uEnableLsc = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0

        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uInputTex = GLES30.glGetUniformLocation(id, "uInputTex")
            uLscGainTex = GLES30.glGetUniformLocation(id, "uLscGainTex")
            uLscGridSize = GLES30.glGetUniformLocation(id, "uLscGridSize")
            uEnableLsc = GLES30.glGetUniformLocation(id, "uEnableLsc")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
        }
    }

    private lateinit var uniLsc: LscUniforms

    // ---- LSC 增益 Pass Uniforms（RGB 版本，RCD 路径）----
    private class LscRgbUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uInputTex = 0
        var uLscGainTex = 0; var uLscGridSize = 0; var uEnableLsc = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0

        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uInputTex = GLES30.glGetUniformLocation(id, "uInputTex")
            uLscGainTex = GLES30.glGetUniformLocation(id, "uLscGainTex")
            uLscGridSize = GLES30.glGetUniformLocation(id, "uLscGridSize")
            uEnableLsc = GLES30.glGetUniformLocation(id, "uEnableLsc")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
        }
    }

    private lateinit var uniLscRgb: LscRgbUniforms

    // ---- CFA 重排 Pass Uniforms ----
    private class CfaUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uInputTex = 0; var uCfaPattern = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0

        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uInputTex = GLES30.glGetUniformLocation(id, "uInputTex")
            uCfaPattern = GLES30.glGetUniformLocation(id, "uCfaPattern")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
        }
    }

    private lateinit var uniCfa: CfaUniforms

    // ---- WB 归一化 Pass Uniforms ----
    private class WbUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uInputTex = 0
        var uBlackLevel = 0; var uWhiteLevel = 0; var uWBGain = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0

        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uInputTex = GLES30.glGetUniformLocation(id, "uInputTex")
            uBlackLevel = GLES30.glGetUniformLocation(id, "uBlackLevel")
            uWhiteLevel = GLES30.glGetUniformLocation(id, "uWhiteLevel")
            uWBGain = GLES30.glGetUniformLocation(id, "uWBGain")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
        }
    }

    private lateinit var uniWb: WbUniforms

    // ---- MHC 去马赛克 Pass Uniforms ----
    private class MhcDemosaicUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uInputTex = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0

        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uInputTex = GLES30.glGetUniformLocation(id, "uInputTex")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
        }
    }

    private lateinit var uniMhc: MhcDemosaicUniforms

    // ---- CCM 色彩校正 Pass Uniforms ----
    private class CcmUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uInputTex = 0; var uCCM = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0

        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uInputTex = GLES30.glGetUniformLocation(id, "uInputTex")
            uCCM = GLES30.glGetUniformLocation(id, "uCCM")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
        }
    }

    private lateinit var uniCcm: CcmUniforms

    // ---- 色调曲线 Pass Uniforms ----
    private class ToneCurveUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uInputTex = 0; var uToneCurveLUT = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0

        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uInputTex = GLES30.glGetUniformLocation(id, "uInputTex")
            uToneCurveLUT = GLES30.glGetUniformLocation(id, "uToneCurveLUT")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
        }
    }

    private lateinit var uniCurve: ToneCurveUniforms

    // ---- sRGB Gamma Pass Uniforms ----
    private class GammaUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uInputTex = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0

        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uInputTex = GLES30.glGetUniformLocation(id, "uInputTex")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
        }
    }

    private lateinit var uniGamma: GammaUniforms

    // ---- 后处理 Pass Uniforms ----
    private class PostProcessUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uInputTex = 0
        var uLutTex = 0; var uLutSizeLoc = 0; var uEnableLut = 0; var uLutIntensity = 0
        var uSaturation = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0
        var uCropOrigin = 0; var uCropSize = 0

        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uInputTex = GLES30.glGetUniformLocation(id, "uInputTex")
            uLutTex = GLES30.glGetUniformLocation(id, "uLutTexture")
            uLutSizeLoc = GLES30.glGetUniformLocation(id, "uLutSize")
            uEnableLut = GLES30.glGetUniformLocation(id, "uEnableLut")
            uLutIntensity = GLES30.glGetUniformLocation(id, "uLutIntensity")
            uSaturation = GLES30.glGetUniformLocation(id, "uSaturation")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
            uCropOrigin = GLES30.glGetUniformLocation(id, "uCropOrigin")
            uCropSize = GLES30.glGetUniformLocation(id, "uCropSize")
        }
    }

    private lateinit var uniPost: PostProcessUniforms

    // ---- 色调映射 Pass Uniforms ----
    private class ToneMapUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uInputTex = 0; var uToneMapD = 0; var uToneMapE = 0
        var uExpScale = 0
        var uBlack = 0; var uShadowComp = 0
        var uShCurve = 0
        var uAutoEnable = 0; var uAutoCurve = 0; var uAutoGain = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0

        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uInputTex = GLES30.glGetUniformLocation(id, "uInputTex")
            uToneMapD = GLES30.glGetUniformLocation(id, "uToneMapD")
            uToneMapE = GLES30.glGetUniformLocation(id, "uToneMapE")
            uExpScale = GLES30.glGetUniformLocation(id, "uExpScale")
            uBlack = GLES30.glGetUniformLocation(id, "uBlack")
            uShadowComp = GLES30.glGetUniformLocation(id, "uShadowComp")
            uShCurve = GLES30.glGetUniformLocation(id, "uShCurve")
            uAutoEnable = GLES30.glGetUniformLocation(id, "uAutoEnable")
            uAutoCurve = GLES30.glGetUniformLocation(id, "uAutoCurve")
            uAutoGain = GLES30.glGetUniformLocation(id, "uAutoGain")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
        }
    }

    private lateinit var uniToneMap: ToneMapUniforms

    // ---- 自动欠曝校正 Pass Uniforms ----
    private class AutoMeterUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uInputTex = 0; var uOutSize = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0
        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uInputTex = GLES30.glGetUniformLocation(id, "uInputTex")
            uOutSize = GLES30.glGetUniformLocation(id, "uOutSize")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
        }
    }

    private class AutoLumaUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uInputTex = 0; var uOutSize = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0
        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uInputTex = GLES30.glGetUniformLocation(id, "uInputTex")
            uOutSize = GLES30.glGetUniformLocation(id, "uOutSize")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
        }
    }

    private class AutoBilateralUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uInputTex = 0; var uTexel = 0; var uSigmaR = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0
        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uInputTex = GLES30.glGetUniformLocation(id, "uInputTex")
            uTexel = GLES30.glGetUniformLocation(id, "uTexel")
            uSigmaR = GLES30.glGetUniformLocation(id, "uSigmaR")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
        }
    }

    private class AutoGainUniforms(val id: Int) {
        var aPos = 0; var aTexCoord = 0
        var uIllumTex = 0; var uMid = 0; var uStrength = 0; var uMaxLocalEV = 0
        var uAspectScale = 0; var uOrientation = 0; var uMirror = 0
        fun lookup() {
            aPos = GLES30.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES30.glGetAttribLocation(id, "aTexCoord")
            uIllumTex = GLES30.glGetUniformLocation(id, "uIllumTex")
            uMid = GLES30.glGetUniformLocation(id, "uMid")
            uStrength = GLES30.glGetUniformLocation(id, "uStrength")
            uMaxLocalEV = GLES30.glGetUniformLocation(id, "uMaxLocalEV")
            uAspectScale = GLES30.glGetUniformLocation(id, "uAspectScale")
            uOrientation = GLES30.glGetUniformLocation(id, "uOrientation")
            uMirror = GLES30.glGetUniformLocation(id, "uMirror")
        }
    }

    // ---- GL 初始化回调（GPU 多帧融合等需 context 就绪后初始化） ----
    var onGluReady: (() -> Unit)? = null

    // ---- 离屏渲染 ----
    private var captureFbo = 0
    private var captureTex = 0
    private var captureTexW = 0
    private var captureTexH = 0
    private var lastViewportW = 0
    private var lastViewportH = 0

    private val quadVerts = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val quadUVs = floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)

    fun setCCM(m: FloatArray) {
        if (m.size < 9) return
        var allZero = true
        for (i in 0 until 9) { if (m[i] != 0f) { allZero = false; break } }
        if (allZero) {
            android.util.Log.w("ClassicCamera", "CCM all zeros, keeping identity")
            return
        }
        ccm = mergeForwardMatrixToSRGB(m)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        StartupTrace.mark("GL onSurfaceCreated begin")
        captureFbo = 0; captureTex = 0; captureTexW = 0; captureTexH = 0
        texAllocated = false; texW = 0; texH = 0
        rcdInitialized = false; rcdEnabled = false
        rcdSsbo.fill(0); rcdBufW = 0; rcdBufH = 0
        blFbo = 0; blTexId = 0; blTexW = 0; blTexH = 0
        lscBufFbo = 0; lscBufTexId = 0; lscBufW = 0; lscBufH = 0
        wbBufFbo = 0; wbBufTexId = 0; wbBufW = 0; wbBufH = 0
        cfaBufFbo = 0; cfaBufTexId = 0; cfaBufW = 0; cfaBufH = 0
        mhcBufFbo = 0; mhcBufTexId = 0; mhcBufW = 0; mhcBufH = 0
        ccmBufFbo = 0; ccmBufTexId = 0; ccmBufW = 0; ccmBufH = 0
        toneMapBufFbo = 0; toneMapBufTexId = 0; toneMapBufW = 0; toneMapBufH = 0
        curveBufFbo = 0; curveBufTexId = 0; curveBufW = 0; curveBufH = 0
        gammaBufFbo = 0; gammaBufTexId = 0; gammaBufW = 0; gammaBufH = 0
        bayerDsBufFbo = 0; bayerDsBufTexId = 0; bayerDsBufW = 0; bayerDsBufH = 0

        shCurveTexId = 0; shCurveDirty = true

        autoForceMeter = true; autoCurveDirty = true
        autoMeterInit = false; autoMeterFrame = 0
        autoPMid = 0.18f; autoPLow = 0f; autoPHigh = 1f
        autoMeterPbo = 0; autoMeterSync = 0L; autoMeterPending = false
        autoCurveTexId = 0; autoMeterFbo = 0; autoMeterTexId = 0
        autoLumaFbo = 0; autoLumaTexId = 0; autoLumaW = 0; autoLumaH = 0
        autoSmoothFbo = 0; autoSmoothTexId = 0; autoSmoothW = 0; autoSmoothH = 0
        autoGainFbo = 0; autoGainTexId = 0; autoGainW = 0; autoGainH = 0

        progBlit = createProgram(BLIT_VS, BLIT_FS)

        progBlSub = createProgram(VS, BLACK_LEVEL_FS)
        uniBlSub = BlSubUniforms(progBlSub).also { it.lookup() }

        progLsc = createProgram(VS, LSC_FS)
        uniLsc = LscUniforms(progLsc).also { it.lookup() }

        progLscRgb = createProgram(VS, LSC_RGB_FS)
        uniLscRgb = LscRgbUniforms(progLscRgb).also { it.lookup() }

        progBayerDs = createProgram(VS, BAYER_DS_FS)
        uniBayerDs = BayerDsUniforms(progBayerDs).also { it.lookup() }

        progCfaReorder = createProgram(VS, CFA_REORDER_FS)
        uniCfa = CfaUniforms(progCfaReorder).also { it.lookup() }

        progWb = createProgram(VS, WB_NORM_FS)
        uniWb = WbUniforms(progWb).also { it.lookup() }

        progMhcDemosaic = createProgram(VS, MHC_DEMOSAIC_FS)
        uniMhc = MhcDemosaicUniforms(progMhcDemosaic).also { it.lookup() }

        progCcm = createProgram(VS, CCM_FS)
        uniCcm = CcmUniforms(progCcm).also { it.lookup() }

        progPostProcess = createProgram(POST_VS, POST_PROCESS_FS)
        uniPost = PostProcessUniforms(progPostProcess).also { it.lookup() }

        progToneMap = createProgram(VS, TONE_MAP_FS)
        uniToneMap = ToneMapUniforms(progToneMap).also { it.lookup() }

        progToneCurve = createProgram(VS, TONE_CURVE_FS)
        uniCurve = ToneCurveUniforms(progToneCurve).also { it.lookup() }

        progGamma = createProgram(VS, GAMMA_FS)
        uniGamma = GammaUniforms(progGamma).also { it.lookup() }

        progAutoMeter = createProgram(VS, AUTO_METER_FS)
        uniAutoMeter = AutoMeterUniforms(progAutoMeter).also { it.lookup() }
        progAutoLuma = createProgram(VS, AUTO_LUMA_DS_FS)
        uniAutoLuma = AutoLumaUniforms(progAutoLuma).also { it.lookup() }
        progAutoBilateral = createProgram(VS, AUTO_BILATERAL_FS)
        uniAutoBilateral = AutoBilateralUniforms(progAutoBilateral).also { it.lookup() }
        progAutoGain = createProgram(VS, AUTO_GAIN_FS)
        uniAutoGain = AutoGainUniforms(progAutoGain).also { it.lookup() }

        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        texId = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        // LUT 3D 纹理
        val lutTexs = IntArray(1)
        GLES30.glGenTextures(1, lutTexs, 0)
        lutTextureId = lutTexs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        lutEnabled = false
        if (lutFloatArray != null) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
            GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, lutSize, lutSize, lutSize, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, lutToBuffer3D(lutFloatArray!!))
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {}
            lutEnabled = true
        }

        // LSC gain map 纹理
        val lscTexs = IntArray(1)
        GLES30.glGenTextures(1, lscTexs, 0)
        lscTexId = lscTexs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lscTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        lastGainMapRef = null

        // 色调曲线 LUT 纹理 (256x1, R8)
        val tcTexs = IntArray(1)
        GLES30.glGenTextures(1, tcTexs, 0)
        toneCurveTexId = tcTexs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, toneCurveTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        uploadIdentityToneCurve()

        // 自动欠曝校正曲线 LUT (1024x1, R16F, LINEAR)
        val autoTexs = IntArray(1)
        GLES30.glGenTextures(1, autoTexs, 0)
        autoCurveTexId = autoTexs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, autoCurveTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        val identityLut = FloatArray(AutoExposure.LUT_SIZE) { it.toFloat() / (AutoExposure.LUT_SIZE - 1) }
        uploadAutoCurveLUT(identityLut)
        autoCurveDirty = false

        // 注意：RCD / GPU 多帧管线仅拍照时使用，不在预览首帧路径上编译，
        // 改为首次使用时惰性初始化（见 renderCaptureToBitmap / gpuAlignMerge），以缩短启动到首帧的时间。

        // 色调曲线纹理等预览必需项（onGluReady 回调内完成），GPU 多帧初始化已移出
        onGluReady?.invoke()
        StartupTrace.mark("GL onSurfaceCreated end (preview shaders compiled)")
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        lastViewportW = width
        lastViewportH = height
        GLES30.glViewport(0, 0, width, height)
    }

    /** 上传 DirectByteBuffer 到 GL_R16 纹理（预览路径，ByteBuffer 已是 Direct 且 position=0）。 */
    private fun uploadRawBuffer(buf: java.nio.ByteBuffer): Boolean {
        if (rawW <= 0 || rawH <= 0) return false
        if (buf.remaining() < rawW * rawH * 2) return false
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        if (texAllocated && texW == rawW && texH == rawH) {
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, rawW, rawH, GLES30.GL_RED, GLES30.GL_UNSIGNED_SHORT, buf)
        } else {
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_R16, rawW, rawH, 0, GLES30.GL_RED, GLES30.GL_UNSIGNED_SHORT, buf)
            texAllocated = true; texW = rawW; texH = rawH
        }
        return true
    }

    /** 上传 ShortArray 到 GL_R16 纹理（拍照路径，内部通过 rawDirectBuf 中转）。 */
    private fun uploadRaw(data: ShortArray): Boolean {
        if (rawW <= 0 || rawH <= 0) return false
        val shortCount = rawW * rawH
        if (data.size != shortCount) {
            android.util.Log.w("ClassicCamera", "uploadRaw size mismatch: data=${data.size} expected=$shortCount")
            return false
        }
        val needed = shortCount * 2
        val bb = if (rawDirectBuf == null || rawDirectBuf!!.capacity() < needed)
            ByteBuffer.allocateDirect(needed).order(ByteOrder.nativeOrder()).also { rawDirectBuf = it }
        else { rawDirectBuf!!.clear(); rawDirectBuf!!.limit(needed); rawDirectBuf!! }
        bb.asShortBuffer().put(data)
        bb.position(0)
        return uploadRawBuffer(bb)
    }

    // ====================== RCD 计算管线 ======================

    private fun initRcd() {
        if (rcdInitialized) return
        try {
            rcdPopulateProg = compileCompute(RcdShaders.POPULATE)
            rcdStep1Prog = compileCompute(RcdShaders.STEP_1)
            rcdStep2Prog = compileCompute(RcdShaders.STEP_2)
            rcdStep3Prog = compileCompute(RcdShaders.STEP_3)
            rcdStep40Prog = compileCompute(RcdShaders.STEP_4_0)
            rcdStep41Prog = compileCompute(RcdShaders.STEP_4_1)
            rcdStep42Prog = compileCompute(RcdShaders.STEP_4_2)
            rcdStep43Prog = compileCompute(RcdShaders.STEP_4_3)
            rcdWriteProg = compileCompute(RcdShaders.WRITE_OUTPUT)

            GLES31.glGenBuffers(9, rcdSsbo, 0)

            // RCD RAW 输入纹理 (R16UI)
            val rcdTexs = IntArray(1)
            GLES31.glGenTextures(1, rcdTexs, 0)
            rcdRawTexId = rcdTexs[0]

            // RCD 输出纹理 (RGBA16F)
            val outTexs = IntArray(1)
            GLES31.glGenTextures(1, outTexs, 0)
            rcdOutTexId = outTexs[0]

            rcdEnabled = true
        } catch (e: Exception) {
            android.util.Log.w("ClassicCamera", "RCD init failed, falling back to MHC", e)
            rcdEnabled = false
        }
        rcdInitialized = true
    }

    private fun ensureRcdBuffers(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (rcdSsbo[0] == 0) GLES31.glGenBuffers(9, rcdSsbo, 0)
        val fullBytes = w * h * 4
        val halfBytes = w * h * 2
        val sizes = intArrayOf(fullBytes, fullBytes, fullBytes, fullBytes, fullBytes, halfBytes, halfBytes, halfBytes, halfBytes)
        for (i in 0..8) {
            GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, rcdSsbo[i])
            GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, sizes[i], null, GLES31.GL_DYNAMIC_DRAW)
        }
        if (rcdBufW != w || rcdBufH != h) {
            if (rcdRawTexId != 0) { GLES31.glDeleteTextures(1, intArrayOf(rcdRawTexId), 0) }
            if (rcdOutTexId != 0) { GLES31.glDeleteTextures(1, intArrayOf(rcdOutTexId), 0) }
            val rawTex = IntArray(1); GLES31.glGenTextures(1, rawTex, 0); rcdRawTexId = rawTex[0]
            val outTex = IntArray(1); GLES31.glGenTextures(1, outTex, 0); rcdOutTexId = outTex[0]
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, rcdRawTexId)
            GLES31.glTexStorage2D(GLES31.GL_TEXTURE_2D, 1, GL_R16UI, w, h)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MIN_FILTER, GLES31.GL_NEAREST)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MAG_FILTER, GLES31.GL_NEAREST)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_S, GLES31.GL_CLAMP_TO_EDGE)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_T, GLES31.GL_CLAMP_TO_EDGE)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, rcdOutTexId)
            GLES31.glTexStorage2D(GLES31.GL_TEXTURE_2D, 1, GL_RGBA16F, w, h)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MIN_FILTER, GLES31.GL_LINEAR)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MAG_FILTER, GLES31.GL_LINEAR)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_S, GLES31.GL_CLAMP_TO_EDGE)
            GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_T, GLES31.GL_CLAMP_TO_EDGE)
            rcdBufW = w; rcdBufH = h
        }
    }

    private fun uploadRcdRaw(buf: java.nio.Buffer, w: Int, h: Int) {
        if (rcdRawTexId == 0) return
        buf.position(0)
        val shortCount = buf.remaining() / 2
        if (shortCount < w * h) return
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, rcdRawTexId)
        GLES31.glTexSubImage2D(GLES31.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES31.GL_RED_INTEGER, GLES31.GL_UNSIGNED_SHORT, buf)
    }

    private fun uploadRcdRawShort(data: ShortArray, w: Int, h: Int) {
        if (rcdRawTexId == 0 || data.size < w * h) return
        val bb = ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.nativeOrder())
        bb.asShortBuffer().put(data)
        bb.position(0)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, rcdRawTexId)
        GLES31.glTexSubImage2D(GLES31.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES31.GL_RED_INTEGER, GLES31.GL_UNSIGNED_SHORT, bb)
    }

    private fun dispatchRcd(w: Int, h: Int, cfa: Int, black: FloatArray, white: Float, wbGains: FloatArray) {
        if (!rcdEnabled) return
        ensureRcdBuffers(w, h)

        val gx = (w + RCD_WG - 1) / RCD_WG
        val gy = (h + RCD_WG - 1) / RCD_WG
        val gx2 = ((w / 2) + RCD_WG - 1) / RCD_WG

        val black4 = if (black.size >= 4) floatArrayOf(black[0], black[1], black[2], black[3])
            else floatArrayOf(black[0], black[0], black[0], black[0])
        val wb4 = if (wbGains.size >= 4) floatArrayOf(wbGains[0], wbGains[1], wbGains[2], wbGains[3])
            else floatArrayOf(wbGains[0], 1f, 1f, wbGains[0])

        // POPULATE
        GLES31.glUseProgram(rcdPopulateProg)
        GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, rcdRawTexId)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(rcdPopulateProg, "uRawTexture"), 0)
        for (i in 0..3) GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, i, rcdSsbo[i])
        GLES31.glUniform2i(GLES31.glGetUniformLocation(rcdPopulateProg, "uImageSize"), w, h)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(rcdPopulateProg, "uCfaPattern"), cfa)
        GLES31.glUniform4f(GLES31.glGetUniformLocation(rcdPopulateProg, "uBlackLevel"), black4[0], black4[1], black4[2], black4[3])
        GLES31.glUniform1f(GLES31.glGetUniformLocation(rcdPopulateProg, "uWhiteLevel"), white)
        GLES31.glUniform4f(GLES31.glGetUniformLocation(rcdPopulateProg, "uWhiteBalanceGains"), wb4[0], wb4[1], wb4[2], wb4[3])
        GLES31.glDispatchCompute(gx, gy, 1)
        GLES31.glMemoryBarrier(SHADER_STORAGE_BARRIER)

        // STEP 1
        GLES31.glUseProgram(rcdStep1Prog)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, rcdSsbo[0])
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 4, rcdSsbo[4])
        GLES31.glUniform2i(GLES31.glGetUniformLocation(rcdStep1Prog, "uImageSize"), w, h)
        GLES31.glDispatchCompute(gx, gy, 1)
        GLES31.glMemoryBarrier(SHADER_STORAGE_BARRIER)

        // STEP 2
        GLES31.glUseProgram(rcdStep2Prog)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, rcdSsbo[0])
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 5, rcdSsbo[5])
        GLES31.glUniform2i(GLES31.glGetUniformLocation(rcdStep2Prog, "uImageSize"), w, h)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(rcdStep2Prog, "uCfaPattern"), cfa)
        GLES31.glDispatchCompute(gx2, gy, 1)
        GLES31.glMemoryBarrier(SHADER_STORAGE_BARRIER)

        // STEP 3
        GLES31.glUseProgram(rcdStep3Prog)
        for (i in intArrayOf(0, 2, 4, 5)) GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, i, rcdSsbo[i])
        GLES31.glUniform2i(GLES31.glGetUniformLocation(rcdStep3Prog, "uImageSize"), w, h)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(rcdStep3Prog, "uCfaPattern"), cfa)
        GLES31.glDispatchCompute(gx2, gy, 1)
        GLES31.glMemoryBarrier(SHADER_STORAGE_BARRIER)

        // STEP 4_0
        GLES31.glUseProgram(rcdStep40Prog)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, rcdSsbo[0])
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 6, rcdSsbo[6])
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 7, rcdSsbo[7])
        GLES31.glUniform2i(GLES31.glGetUniformLocation(rcdStep40Prog, "uImageSize"), w, h)
        GLES31.glDispatchCompute(gx2, gy, 1)
        GLES31.glMemoryBarrier(SHADER_STORAGE_BARRIER)

        // STEP 4_1
        GLES31.glUseProgram(rcdStep41Prog)
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 6, rcdSsbo[6])
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 7, rcdSsbo[7])
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 5, rcdSsbo[5])
        GLES31.glUniform2i(GLES31.glGetUniformLocation(rcdStep41Prog, "uImageSize"), w, h)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(rcdStep41Prog, "uCfaPattern"), cfa)
        GLES31.glDispatchCompute(gx2, gy, 1)
        GLES31.glMemoryBarrier(SHADER_STORAGE_BARRIER)

        // STEP 4_2
        GLES31.glUseProgram(rcdStep42Prog)
        for (i in 0..3) GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, i, rcdSsbo[i])
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 4, rcdSsbo[5])
        GLES31.glUniform2i(GLES31.glGetUniformLocation(rcdStep42Prog, "uImageSize"), w, h)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(rcdStep42Prog, "uCfaPattern"), cfa)
        GLES31.glDispatchCompute(gx2, gy, 1)
        GLES31.glMemoryBarrier(SHADER_STORAGE_BARRIER)

        // STEP 4_3
        GLES31.glUseProgram(rcdStep43Prog)
        for (i in 0..3) GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, i, rcdSsbo[i])
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 4, rcdSsbo[4])
        GLES31.glUniform2i(GLES31.glGetUniformLocation(rcdStep43Prog, "uImageSize"), w, h)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(rcdStep43Prog, "uCfaPattern"), cfa)
        GLES31.glDispatchCompute(gx2, gy, 1)
        GLES31.glMemoryBarrier(SHADER_STORAGE_BARRIER)

        // WRITE_OUTPUT
        GLES31.glUseProgram(rcdWriteProg)
        for (i in 0..3) GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, i, rcdSsbo[i])
        GLES31.glBindImageTexture(0, rcdOutTexId, 0, false, 0, GLES31.GL_WRITE_ONLY, GL_RGBA16F)
        GLES31.glUniform2i(GLES31.glGetUniformLocation(rcdWriteProg, "uImageSize"), w, h)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(rcdWriteProg, "uCfaPattern"), cfa)
        GLES31.glUniform3f(GLES31.glGetUniformLocation(rcdWriteProg, "uCalculationGains"), 1f, 1f, 1f)
        GLES31.glDispatchCompute(gx, gy, 1)
        GLES31.glMemoryBarrier(SHADER_STORAGE_BARRIER or GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
    }

    /** 用 RCD 输出纹理绘制。 */
    private fun drawQuadRaw(aPos: Int, aTex: Int) {
        GLES31.glEnableVertexAttribArray(aPos)
        GLES31.glVertexAttribPointer(aPos, 2, GLES31.GL_FLOAT, false, 0, floatBuf(quadVerts))
        GLES31.glEnableVertexAttribArray(aTex)
        GLES31.glVertexAttribPointer(aTex, 2, GLES31.GL_FLOAT, false, 0, floatBuf(quadUVs))
        GLES31.glDrawArrays(GLES31.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** 绘制 quad，但垂直翻转 V 坐标（窗口 surface 渲染时 Y 方向与 FBO 相反）。 */
    private fun drawQuadRawFlipped(aPos: Int, aTex: Int) {
        val flippedUVs = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        GLES31.glEnableVertexAttribArray(aPos)
        GLES31.glVertexAttribPointer(aPos, 2, GLES31.GL_FLOAT, false, 0, floatBuf(quadVerts))
        GLES31.glEnableVertexAttribArray(aTex)
        GLES31.glVertexAttribPointer(aTex, 2, GLES31.GL_FLOAT, false, 0, floatBuf(flippedUVs))
        GLES31.glDrawArrays(GLES31.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun drawQuadBlit() {
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, floatBuf(quadVerts))
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 0, floatBuf(quadUVs))
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** 计算宽高比缩放值。 */
    private fun aspectScale(): Pair<Float, Float> {
        val rotated = (orientation == 90 || orientation == 270)
        val imageAspect = if (rotated) rawH.toFloat() / rawW.toFloat() else rawW.toFloat() / rawH.toFloat()
        val viewAspect = lastViewportW.toFloat() / lastViewportH.toFloat()
        return if (imageAspect > viewAspect) Pair(1f, viewAspect / imageAspect)
        else Pair(imageAspect / viewAspect, 1f)
    }

    /** 数码变焦：2× 为居中的 1/2×1/2 裁切；正方形裁切不改变宽高比。 */
    private fun setCropUniforms(u: PostProcessUniforms, zoom: Float) {
        val crop = ZoomCrop.centered(zoom)
        GLES30.glUniform2f(u.uCropOrigin, crop.originU, crop.originV)
        GLES30.glUniform2f(u.uCropSize, crop.sizeU, crop.sizeV)
    }

    /** 复用 PostProcess 程序的其他功能（静态图套滤镜等）必须显式恢复全画幅。 */
    private fun resetCropUniforms(u: PostProcessUniforms) {
        GLES30.glUniform2f(u.uCropOrigin, 0f, 0f)
        GLES30.glUniform2f(u.uCropSize, 1f, 1f)
    }

    // ====================== ② 阴影/黑点曲线 LUT ======================

    // 移植自 RawTherapee curves.h：baseu(x,m1,m2) = 1 - basel(1-x,m1,m2)
    private fun rtBasel(x: Double, m1: Double, m2: Double): Double {
        if (x <= 0.0) return 0.0
        val k = Math.sqrt((m1 - 1.0) * (m1 - m2) * 0.5) / (1.0 - m2)
        val l = (m1 - m2) / (1.0 - m2) + k
        val lx = Math.log(x)
        return m2 * x + (1.0 - m2) * (2.0 - Math.exp(k * lx)) * Math.exp(l * lx)
    }

    private fun rtBaseu(x: Double, m1: Double, m2: Double): Double =
        1.0 - rtBasel(1.0 - x, m1, m2)

    private fun rtCupper(x: Double, m: Double, hr: Double): Double {
        if (hr > 1.0) return rtBaseu(x, m, 2.0 * (hr - 1.0) / m)
        val x1 = (1.0 - hr) / m
        val x2 = x1 + hr
        return when {
            x >= x2 -> 1.0
            x < x1 -> x * m
            else -> 1.0 - hr + hr * rtBaseu((x - x1) / hr, m, 0.0)
        }
    }

    private fun rtClower(x: Double, m: Double, sr: Double): Double =
        1.0 - rtCupper(1.0 - x, m, sr)

    private fun rtClower2(x: Double, m: Double, sr: Double): Double {
        val x1 = sr / 1.5 + 0.00001
        if (x > x1 || sr < 0.001) return 1.0 - (1.0 - x) * m
        val y1 = 1.0 - (1.0 - x1) * m
        val q = 1.0 - x / x1
        return y1 + m * (x - x1) - (1.0 - m) * q * q * q * q
    }

    private fun rtSimpleBaseCurve(x: Double, b: Double, sr: Double): Double {
        if (b == 0.0) return x
        if (b < 0) {
            val m = 0.5
            val slope = 1.0 + b
            val y = -b + m * slope
            return if (x > m) y + (x - m) * slope
            else y * rtClower2(x / m, slope * m / y, 2.0 - sr)
        } else {
            val slope = 1.0 / (1.0 - b)
            val m = b + (1.0 - b) * 0.25
            val y = (m - b) * slope
            return if (x <= m) rtClower(x / m, slope * m / y, sr) * y
            else y + (x - m) * slope
        }
    }

    /** 重建黑点/阴影曲线 LUT（亮度→增益），上传为 R16F 1D 纹理。 */
    private fun rebuildShadowCurveLUT() {
        if (shCurveTexId == 0) {
            val t = IntArray(1)
            GLES30.glGenTextures(1, t, 0)
            shCurveTexId = t[0]
        }
        val b = (blackPoint / 100f).coerceIn(-2f, 2f) * 0.2f
        // 阴影压缩：滑块范围已扩至 0..200（行程翻倍），但底层曲线安全域为 sr<=1.5，
        // 故分段映射：0→0、默认 50→0.75、满格 200→1.5，保证 0/默认观感与效果上限不变，
        // 高段获得更细的调节粒度。
        val sr = if (shadowComp <= 50f) 0.015f * shadowComp
                 else 0.75f + 0.005f * (shadowComp - 50f)
        val n = 256
        val vals = DoubleArray(n)
        for (i in 0 until n) {
            val x = i.toDouble() / (n - 1)
            val c = rtSimpleBaseCurve(x, b.toDouble(), sr.toDouble())
            vals[i] = if (x > 1e-9) c / x else 1.0   // 存增益 = 输出/输入
        }
        val half = ByteBuffer.allocateDirect(n * 2).order(ByteOrder.nativeOrder())
        val hb = half.asShortBuffer()
        for (i in 0 until n) hb.put(floatToHalf(vals[i].toFloat()).toShort())
        hb.rewind()
        half.rewind()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shCurveTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_R16F, n, 1, 0, GLES30.GL_RED, GL_HALF_FLOAT, half)
        lastBlackPoint = blackPoint
        lastShadowComp = shadowComp
        shCurveDirty = false
    }

    // ====================== 预览渲染 ======================

    override fun onDrawFrame(gl: GL10?) {
        if (lastViewportW > 0 && lastViewportH > 0) {
            GLES30.glViewport(0, 0, lastViewportW, lastViewportH)
        }

        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {}

        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        // P3 首帧门控：启动期 LUT 异步恢复未完成前不渲染，避免先出无滤镜帧造成色彩跳变
        if (lutRestorePending) return

        if (rawW <= 0 || rawH <= 0) return

        val buf = rawBuffer
        if (buf != null) {
            buf.position(0)
            if (!uploadRawBuffer(buf)) return
        } else {
            val data = rawShorts ?: return
            if (!uploadRaw(data)) return
        }

        // ---- Bayer 降采样预览 Pass ----
        val dsW = (rawW / bayerDsScale).coerceAtLeast(2)
        val dsH = (rawH / bayerDsScale).coerceAtLeast(2)
        val inv65535 = 1.0f / 65535.0f

        ensureBayerDsFbo(dsW, dsH)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, bayerDsBufFbo)
        GLES30.glViewport(0, 0, dsW, dsH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(progBayerDs)
        GLES30.glUniform2f(uniBayerDs.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniBayerDs.uOrientation, 0)
        GLES30.glUniform1i(uniBayerDs.uMirror, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glUniform1i(uniBayerDs.uRawTex, 0)
        GLES30.glUniform1i(uniBayerDs.uCfaPattern, cfaType)
        drawQuadRaw(uniBayerDs.aPos, uniBayerDs.aTexCoord)

        // 后续 Pass 全部用降采样尺寸
        val w = dsW; val h = dsH

        // ---- Pass 0: CFA 重排（降采样→降采样）----
        val pipelineInputTexId: Int
        if (cfaType != 0) {
            ensureCfaBufFbo(w, h)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, cfaBufFbo)
            GLES30.glViewport(0, 0, w, h)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

            GLES30.glUseProgram(progCfaReorder)
            GLES30.glUniform2f(uniCfa.uAspectScale, 1f, 1f)
            GLES30.glUniform1i(uniCfa.uOrientation, 0)
            GLES30.glUniform1i(uniCfa.uMirror, 0)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, bayerDsBufTexId)
            GLES30.glUniform1i(uniCfa.uInputTex, 0)
            GLES30.glUniform1i(uniCfa.uCfaPattern, cfaType)

            drawQuadRaw(uniCfa.aPos, uniCfa.aTexCoord)
            pipelineInputTexId = cfaBufTexId
        } else {
            pipelineInputTexId = bayerDsBufTexId
        }

        // ---- Pass 1: 黑电平扣除（全分辨率 1:1，无旋转/镜像）----
        ensureBlFbo(w, h)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, blFbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(progBlSub)
        GLES30.glUniform2f(uniBlSub.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniBlSub.uOrientation, 0)
        GLES30.glUniform1i(uniBlSub.uMirror, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, pipelineInputTexId)
        GLES30.glUniform1i(uniBlSub.uRawTex, 0)

        GLES30.glUniform3f(uniBlSub.uBlackLevel,
            (blackLevelR + blackLevelOffset) * inv65535,
            (blackLevelG + blackLevelOffset) * inv65535,
            (blackLevelB + blackLevelOffset) * inv65535)

        drawQuadRaw(uniBlSub.aPos, uniBlSub.aTexCoord)

        // ---- Pass 2: LSC 增益（全分辨率 1:1，无旋转/镜像）----
        ensureLscBufFbo(w, h)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, lscBufFbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(progLsc)
        GLES30.glUniform2f(uniLsc.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniLsc.uOrientation, 0)
        GLES30.glUniform1i(uniLsc.uMirror, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blTexId)
        GLES30.glUniform1i(uniLsc.uInputTex, 0)

        val gains = lscGainMap
        val cols = lscGridCols
        val rows = lscGridRows
        if (gains != null && cols > 0 && rows > 0 && this.lscTexId != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            if (lastGainMapRef !== gains) {
                val pixelCount = cols * rows * 4
                val halfData = java.nio.ByteBuffer.allocateDirect(pixelCount * 2).order(java.nio.ByteOrder.nativeOrder())
                val halfBuf = halfData.asShortBuffer()
                for (i in 0 until pixelCount) {
                    halfBuf.put(floatToHalf(gains[i]).toShort())
                }
                halfBuf.rewind()
                halfData.rewind()
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, this.lscTexId)
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_RGBA16F, cols, rows, 0, GLES30.GL_RGBA, GL_HALF_FLOAT, halfData)
                lastGainMapRef = gains
            } else {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, this.lscTexId)
            }
            GLES30.glUniform1i(uniLsc.uLscGainTex, 2)
            GLES30.glUniform2f(uniLsc.uLscGridSize, cols.toFloat(), rows.toFloat())
            GLES30.glUniform1i(uniLsc.uEnableLsc, 1)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        } else {
            GLES30.glUniform1i(uniLsc.uEnableLsc, 0)
        }

        drawQuadRaw(uniLsc.aPos, uniLsc.aTexCoord)

        // ---- Pass 3: WB 归一化（全分辨率 1:1，无旋转/镜像）----
        ensureWbBufFbo(w, h)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, wbBufFbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(progWb)
        GLES30.glUniform2f(uniWb.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniWb.uOrientation, 0)
        GLES30.glUniform1i(uniWb.uMirror, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lscBufTexId)
        GLES30.glUniform1i(uniWb.uInputTex, 0)

        GLES30.glUniform3f(uniWb.uBlackLevel,
            (blackLevelR + blackLevelOffset) * inv65535,
            (blackLevelG + blackLevelOffset) * inv65535,
            (blackLevelB + blackLevelOffset) * inv65535)
        GLES30.glUniform1f(uniWb.uWhiteLevel, (whiteLevel + whiteLevelOffset) * inv65535)
        GLES30.glUniform3f(uniWb.uWBGain, wbR, wbG, wbB)

        drawQuadRaw(uniWb.aPos, uniWb.aTexCoord)

        // ---- Pass 4: MHC 5×5 去马赛克（全分辨率 → RGBA8）----
        ensureMhcBufFbo(w, h)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, mhcBufFbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(progMhcDemosaic)
        GLES30.glUniform2f(uniMhc.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniMhc.uOrientation, 0)
        GLES30.glUniform1i(uniMhc.uMirror, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, wbBufTexId)
        GLES30.glUniform1i(uniMhc.uInputTex, 0)

        drawQuadRaw(uniMhc.aPos, uniMhc.aTexCoord)

        // ---- Pass 5: CCM 色彩校正（全分辨率 → RGBA8）----
        ensureCcmBufFbo(w, h)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ccmBufFbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(progCcm)
        GLES30.glUniform2f(uniCcm.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniCcm.uOrientation, 0)
        GLES30.glUniform1i(uniCcm.uMirror, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, mhcBufTexId)
        GLES30.glUniform1i(uniCcm.uInputTex, 0)
        GLES30.glUniformMatrix3fv(uniCcm.uCCM, 1, false, ccm, 0)

        drawQuadRaw(uniCcm.aPos, uniCcm.aTexCoord)

        val toneMapInputTexId = ccmBufTexId

        // ---- ② 黑点/阴影曲线 LUT 重建（参数变化时）----
        if (shCurveDirty || lastBlackPoint != blackPoint || lastShadowComp != shadowComp) {
            rebuildShadowCurveLUT()
        }

        // 自动欠曝校正：生成全局曲线 + 局部增益图（在色调映射前应用）
        runAutoStages(toneMapInputTexId, w, h, forceMeter = false)

        // ---- Pass 6: 线性域复合色调映射（①②③）----
        ensureToneMapBufFbo(w, h)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, toneMapBufFbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(progToneMap)
        GLES30.glUniform2f(uniToneMap.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniToneMap.uOrientation, 0)
        GLES30.glUniform1i(uniToneMap.uMirror, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, toneMapInputTexId)
        GLES30.glUniform1i(uniToneMap.uInputTex, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        if (shCurveTexId != 0) GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shCurveTexId)
        GLES30.glUniform1i(uniToneMap.uShCurve, 2)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)

        GLES30.glUniform1f(uniToneMap.uToneMapD, toneMapD)
        GLES30.glUniform1f(uniToneMap.uToneMapE, toneMapE)
        GLES30.glUniform1f(uniToneMap.uExpScale, Math.pow(2.0, exposureComp.toDouble()).toFloat())
        GLES30.glUniform1f(uniToneMap.uBlack, (blackPoint / 100f).coerceIn(-2f, 2f) * 0.2f)
        GLES30.glUniform1f(uniToneMap.uShadowComp, shadowComp)
        bindAutoToneMapTextures()

        drawQuadRaw(uniToneMap.aPos, uniToneMap.aTexCoord)

        // ---- Pass 7: 色调曲线（全分辨率 → RGBA8）----
        ensureCurveBufFbo(w, h)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, curveBufFbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(progToneCurve)
        GLES30.glUniform2f(uniCurve.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniCurve.uOrientation, 0)
        GLES30.glUniform1i(uniCurve.uMirror, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, toneMapBufTexId)
        GLES30.glUniform1i(uniCurve.uInputTex, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, toneCurveTexId)
        GLES30.glUniform1i(uniCurve.uToneCurveLUT, 3)

        drawQuadRaw(uniCurve.aPos, uniCurve.aTexCoord)

        // ---- Pass 8: sRGB Gamma（全分辨率 → RGBA8）----
        ensureGammaBufFbo(w, h)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, gammaBufFbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(progGamma)
        GLES30.glUniform2f(uniGamma.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniGamma.uOrientation, 0)
        GLES30.glUniform1i(uniGamma.uMirror, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveBufTexId)
        GLES30.glUniform1i(uniGamma.uInputTex, 0)

        drawQuadRaw(uniGamma.aPos, uniGamma.aTexCoord)

        // ---- Pass 9: LUT 滤镜 → 屏幕 ----
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        if (lastViewportW > 0 && lastViewportH > 0) {
            GLES30.glViewport(0, 0, lastViewportW, lastViewportH)
        }

        GLES30.glUseProgram(progPostProcess)
        val (ppAx, ppAy) = aspectScale()
        GLES30.glUniform2f(uniPost.uAspectScale, ppAx, ppAy)
        GLES30.glUniform1i(uniPost.uOrientation, orientation)
        GLES30.glUniform1i(uniPost.uMirror, if (mirror) 1 else 0)
        setCropUniforms(uniPost, digitalZoomFactor)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, gammaBufTexId)
        GLES30.glUniform1i(uniPost.uInputTex, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
        GLES30.glUniform1i(uniPost.uLutTex, 1)
        GLES30.glUniform1f(uniPost.uLutSizeLoc, lutSize.toFloat())
        GLES30.glUniform1i(uniPost.uEnableLut, if (lutEnabled && lutFloatArray != null) 1 else 0)
        GLES30.glUniform1f(uniPost.uLutIntensity, lutIntensity)
        GLES30.glUniform1f(uniPost.uSaturation, saturation)

        drawQuadRaw(uniPost.aPos, uniPost.aTexCoord)

        if (!firstPreviewRenderedLogged) {
            firstPreviewRenderedLogged = true
            StartupTrace.mark("GL first preview frame rendered")
        }
    }

    @Volatile private var firstPreviewRenderedLogged = false

    // ====================== 黑电平扣除中间 FBO ======================

    private fun ensureBlFbo(w: Int, h: Int) {
        if (blTexId != 0 && blTexW == w && blTexH == h) return
        if (blTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(blTexId), 0); blTexId = 0 }
        if (blFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(blFbo), 0); blFbo = 0 }
        blTexW = 0; blTexH = 0

        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        blTexId = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blTexId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_R16F, w, h, 0, GLES30.GL_RED, GLES30.GL_HALF_FLOAT, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        blFbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, blFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, blTexId, 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("BL FBO incomplete")
        }
        blTexW = w; blTexH = h
    }

    // ====================== Bayer 降采样中间 FBO ======================

    private fun ensureBayerDsFbo(w: Int, h: Int) {
        if (bayerDsBufTexId != 0 && bayerDsBufW == w && bayerDsBufH == h) return
        if (bayerDsBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(bayerDsBufTexId), 0); bayerDsBufTexId = 0 }
        if (bayerDsBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(bayerDsBufFbo), 0); bayerDsBufFbo = 0 }
        bayerDsBufW = 0; bayerDsBufH = 0

        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        bayerDsBufTexId = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, bayerDsBufTexId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_R16F, w, h, 0, GLES30.GL_RED, GLES30.GL_HALF_FLOAT, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        bayerDsBufFbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, bayerDsBufFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, bayerDsBufTexId, 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("Bayer DS FBO incomplete")
        }
        bayerDsBufW = w; bayerDsBufH = h
    }

    // ====================== LSC 增益中间 FBO ======================

    private fun ensureLscBufFbo(w: Int, h: Int) {
        if (lscBufTexId != 0 && lscBufW == w && lscBufH == h) return
        if (lscBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(lscBufTexId), 0); lscBufTexId = 0 }
        if (lscBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(lscBufFbo), 0); lscBufFbo = 0 }
        lscBufW = 0; lscBufH = 0

        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        lscBufTexId = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lscBufTexId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_R16F, w, h, 0, GLES30.GL_RED, GLES30.GL_HALF_FLOAT, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        lscBufFbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, lscBufFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, lscBufTexId, 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("LSC FBO incomplete")
        }
        lscBufW = w; lscBufH = h
    }

    // ====================== CFA 重排中间 FBO ======================

    private fun ensureCfaBufFbo(w: Int, h: Int) {
        if (cfaBufTexId != 0 && cfaBufW == w && cfaBufH == h) return
        if (cfaBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(cfaBufTexId), 0); cfaBufTexId = 0 }
        if (cfaBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(cfaBufFbo), 0); cfaBufFbo = 0 }
        cfaBufW = 0; cfaBufH = 0

        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        cfaBufTexId = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cfaBufTexId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_R16F, w, h, 0, GLES30.GL_RED, GLES30.GL_HALF_FLOAT, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        cfaBufFbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, cfaBufFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, cfaBufTexId, 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("CFA FBO incomplete")
        }
        cfaBufW = w; cfaBufH = h
    }

    // ====================== WB 归一化中间 FBO ======================

    private fun ensureWbBufFbo(w: Int, h: Int) {
        if (wbBufTexId != 0 && wbBufW == w && wbBufH == h) return
        if (wbBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(wbBufTexId), 0); wbBufTexId = 0 }
        if (wbBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(wbBufFbo), 0); wbBufFbo = 0 }
        wbBufW = 0; wbBufH = 0

        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        wbBufTexId = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, wbBufTexId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_R16F, w, h, 0, GLES30.GL_RED, GLES30.GL_HALF_FLOAT, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        wbBufFbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, wbBufFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, wbBufTexId, 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("WB FBO incomplete")
        }
        wbBufW = w; wbBufH = h
    }

    // ====================== MHC 去马赛克中间 FBO ======================

    private fun ensureMhcBufFbo(w: Int, h: Int) {
        if (mhcBufTexId != 0 && mhcBufW == w && mhcBufH == h) return
        if (mhcBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(mhcBufTexId), 0); mhcBufTexId = 0 }
        if (mhcBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(mhcBufFbo), 0); mhcBufFbo = 0 }
        mhcBufW = 0; mhcBufH = 0

        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        mhcBufTexId = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, mhcBufTexId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        mhcBufFbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, mhcBufFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, mhcBufTexId, 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("MHC FBO incomplete")
        }
        mhcBufW = w; mhcBufH = h
    }

    // ====================== CCM 中间 FBO ======================

    private fun ensureCcmBufFbo(w: Int, h: Int) {
        if (ccmBufTexId != 0 && ccmBufW == w && ccmBufH == h) return
        if (ccmBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(ccmBufTexId), 0); ccmBufTexId = 0 }
        if (ccmBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(ccmBufFbo), 0); ccmBufFbo = 0 }
        ccmBufW = 0; ccmBufH = 0

        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        ccmBufTexId = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ccmBufTexId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        ccmBufFbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ccmBufFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, ccmBufTexId, 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("CCM FBO incomplete")
        }
        ccmBufW = w; ccmBufH = h
    }

    // ====================== 色调映射中间 FBO ======================

    // ====================== 自动欠曝校正 ======================

    private fun uploadAutoCurveLUT(lut: FloatArray) {
        if (autoCurveTexId == 0) return
        val n = lut.size
        val half = ByteBuffer.allocateDirect(n * 2).order(ByteOrder.nativeOrder())
        val hb = half.asShortBuffer()
        for (i in 0 until n) hb.put(floatToHalf(lut[i]).toShort())
        hb.rewind(); half.rewind()
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, autoCurveTexId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_R16F, n, 1, 0, GLES30.GL_RED, GL_HALF_FLOAT, half)
    }

    private fun rebuildAutoCurveLUT() {
        val lut = AutoExposure.buildCurveLut(autoPMid, autoUnderexposeStrength, AutoExposure.LUT_SIZE)
        uploadAutoCurveLUT(lut)
        autoCurveDirty = false
    }

    private fun ensureAutoMeterFbo() {
        if (autoMeterTexId != 0 && autoMeterFbo != 0) return
        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        autoMeterTexId = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, autoMeterTexId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            AutoExposure.METER_W, AutoExposure.METER_H, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        autoMeterFbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, autoMeterFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, autoMeterTexId, 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("AutoMeter FBO incomplete")
        }
        if (autoMeterPbo == 0) {
            val bufs = IntArray(1)
            GLES30.glGenBuffers(1, bufs, 0)
            autoMeterPbo = bufs[0]
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, autoMeterPbo)
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER,
                AutoExposure.METER_W * AutoExposure.METER_H * 4, null, GLES30.GL_STREAM_READ)
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        }
    }

    private fun createAutoR16Fbo(w: Int, h: Int): Pair<Int, Int> {
        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        val texId = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_R16F, w, h, 0,
            GLES30.GL_RED, GL_HALF_FLOAT, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        val fboId = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, texId, 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("Auto FBO incomplete")
        }
        return Pair(fboId, texId)
    }

    private fun ensureAutoAuxFbos(w: Int, h: Int) {
        if (autoLumaTexId != 0 && autoLumaW == w && autoLumaH == h) return
        if (autoLumaTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(autoLumaTexId), 0)
        if (autoLumaFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(autoLumaFbo), 0)
        if (autoSmoothTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(autoSmoothTexId), 0)
        if (autoSmoothFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(autoSmoothFbo), 0)
        if (autoGainTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(autoGainTexId), 0)
        if (autoGainFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(autoGainFbo), 0)

        val luma = createAutoR16Fbo(w, h)
        autoLumaFbo = luma.first; autoLumaTexId = luma.second
        autoLumaW = w; autoLumaH = h
        val smooth = createAutoR16Fbo(w, h)
        autoSmoothFbo = smooth.first; autoSmoothTexId = smooth.second
        autoSmoothW = w; autoSmoothH = h
        val gain = createAutoR16Fbo(w, h)
        autoGainFbo = gain.first; autoGainTexId = gain.second
        autoGainW = w; autoGainH = h
    }

    /** 渲染 64x64 亮度统计图到 autoMeterFbo（不读回）。 */
    private fun renderAutoMeter(inputTexId: Int) {
        ensureAutoMeterFbo()
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, autoMeterFbo)
        GLES30.glViewport(0, 0, AutoExposure.METER_W, AutoExposure.METER_H)
        GLES30.glUseProgram(progAutoMeter)
        GLES30.glUniform2f(uniAutoMeter.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniAutoMeter.uOrientation, 0)
        GLES30.glUniform1i(uniAutoMeter.uMirror, 0)
        GLES30.glUniform2f(uniAutoMeter.uOutSize,
            AutoExposure.METER_W.toFloat(), AutoExposure.METER_H.toFloat())
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTexId)
        GLES30.glUniform1i(uniAutoMeter.uInputTex, 0)
        drawQuadRaw(uniAutoMeter.aPos, uniAutoMeter.aTexCoord)
    }

    /** 处理读回的亮度样本，计算分位数并更新全局曲线（快速响应 + 时间平滑）。 */
    private fun applyAutoHistogram(buf: ByteBuffer) {
        val count = AutoExposure.METER_W * AutoExposure.METER_H
        val hist = IntArray(256)
        var off = 0
        for (i in 0 until count) {
            val enc = (buf.get(off).toInt() and 0xFF) / 255f
            val luma = enc * enc
            val bin = (luma * 255f + 0.5f).toInt().coerceIn(0, 255)
            hist[bin]++
            off += 4
        }
        val pLow = AutoExposure.percentile(hist, count, 0.005f)
        val pMid = AutoExposure.percentile(hist, count, 0.50f)
        val pHigh = AutoExposure.percentile(hist, count, 0.995f)
        if (autoMeterInit) {
            // 场景大幅变化时快速跟随，小幅变化时平滑抑制抖动
            val diff = kotlin.math.abs(pMid - autoPMid)
            val alpha = if (diff > 0.03f || diff > autoPMid * 0.35f) 0.6f else 0.3f
            autoPMid = autoPMid * (1f - alpha) + pMid * alpha
            autoPLow = autoPLow * (1f - alpha) + pLow * alpha
            autoPHigh = autoPHigh * (1f - alpha) + pHigh * alpha
        } else {
            autoPMid = pMid; autoPLow = pLow; autoPHigh = pHigh
            autoMeterInit = true
        }
        autoPMid = autoPMid.coerceIn(0.0005f, 1f)
        autoPLow = autoPLow.coerceIn(0f, 1f)
        autoPHigh = autoPHigh.coerceIn(0f, 1f)
        rebuildAutoCurveLUT()
    }

    /** 同步测光（首次启用 / 拍照路径兜底），立即得到结果。 */
    private fun updateAutoMeteringSync(inputTexId: Int) {
        renderAutoMeter(inputTexId)
        val count = AutoExposure.METER_W * AutoExposure.METER_H
        val buf = autoReadBuf ?: ByteBuffer.allocateDirect(count * 4)
            .order(ByteOrder.nativeOrder()).also { autoReadBuf = it }
        buf.position(0)
        GLES30.glReadPixels(0, 0, AutoExposure.METER_W, AutoExposure.METER_H,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        applyAutoHistogram(buf)
    }

    /** 异步测光：渲染到 FBO 后用 PBO + fence 在后续帧非阻塞取回，避免 glReadPixels 卡住渲染线程。 */
    private fun issueAutoMetering(inputTexId: Int) {
        if (autoMeterPending) return
        renderAutoMeter(inputTexId)
        ensureAutoMeterFbo()
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, autoMeterPbo)
        GLES30.glReadPixels(0, 0, AutoExposure.METER_W, AutoExposure.METER_H,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        autoMeterSync = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        autoMeterPending = true
    }

    /** 每帧轮询异步测光结果，已就绪才映射 PBO 读取。 */
    private fun pollAutoMetering() {
        if (!autoMeterPending) return
        val sync = autoMeterSync
        if (sync == 0L) { autoMeterPending = false; return }
        val status = GLES30.glClientWaitSync(sync, 0, 0L)
        if (status == GLES30.GL_ALREADY_SIGNALED || status == GLES30.GL_CONDITION_SATISFIED) {
            GLES30.glDeleteSync(sync)
            autoMeterSync = 0L
            autoMeterPending = false
            val size = AutoExposure.METER_W * AutoExposure.METER_H * 4
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, autoMeterPbo)
            val mapped = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, size, GLES30.GL_MAP_READ_BIT)
            if (mapped is ByteBuffer) {
                mapped.position(0)
                applyAutoHistogram(mapped)
            }
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        } else if (status == GLES30.GL_WAIT_FAILED) {
            GLES30.glDeleteSync(sync)
            autoMeterSync = 0L
            autoMeterPending = false
        }
    }

    /**
     * 生成局部增益图：线性 RGB → 1/8 亮度 → 双边平滑 → log 域增益。
     * 每帧在预览和拍照路径各调用一次，输入为 CCM 之后的线性 RGB。
     */
    private fun runAutoStages(inputTexId: Int, w: Int, h: Int, forceMeter: Boolean) {
        if (!autoUnderexposeEnabled) return
        pollAutoMetering()
        if (forceMeter) {
            // 拍照路径：同步测光一次，保证成片使用当前场景参数
            autoForceMeter = false
            autoMeterFrame = 0
            updateAutoMeteringSync(inputTexId)
        } else if (autoForceMeter && !autoMeterPending) {
            autoForceMeter = false
            autoMeterFrame = 0
            if (!autoMeterInit) updateAutoMeteringSync(inputTexId) else issueAutoMetering(inputTexId)
        } else {
            autoMeterFrame++
            if (autoMeterFrame >= 2 && !autoMeterPending) {
                autoMeterFrame = 0
                issueAutoMetering(inputTexId)
            }
        }
        if (autoCurveDirty && autoMeterInit) rebuildAutoCurveLUT()
        if (!autoMeterInit) return

        val w8 = (w / 8).coerceAtLeast(2)
        val h8 = (h / 8).coerceAtLeast(2)
        ensureAutoAuxFbos(w8, h8)

        // 1/8 亮度下采样
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, autoLumaFbo)
        GLES30.glViewport(0, 0, w8, h8)
        GLES30.glUseProgram(progAutoLuma)
        GLES30.glUniform2f(uniAutoLuma.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniAutoLuma.uOrientation, 0)
        GLES30.glUniform1i(uniAutoLuma.uMirror, 0)
        GLES30.glUniform2f(uniAutoLuma.uOutSize, w8.toFloat(), h8.toFloat())
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTexId)
        GLES30.glUniform1i(uniAutoLuma.uInputTex, 0)
        drawQuadRaw(uniAutoLuma.aPos, uniAutoLuma.aTexCoord)

        // log 域双边平滑（5x5，固定半径）
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, autoSmoothFbo)
        GLES30.glViewport(0, 0, w8, h8)
        GLES30.glUseProgram(progAutoBilateral)
        GLES30.glUniform2f(uniAutoBilateral.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniAutoBilateral.uOrientation, 0)
        GLES30.glUniform1i(uniAutoBilateral.uMirror, 0)
        GLES30.glUniform2f(uniAutoBilateral.uTexel, 1f / w8, 1f / h8)
        GLES30.glUniform1f(uniAutoBilateral.uSigmaR, 0.35f)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, autoLumaTexId)
        GLES30.glUniform1i(uniAutoBilateral.uInputTex, 0)
        drawQuadRaw(uniAutoBilateral.aPos, uniAutoBilateral.aTexCoord)

        // 局部增益图（相对场景中位亮度，只提亮暗部，带高光/噪声门限）
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, autoGainFbo)
        GLES30.glViewport(0, 0, w8, h8)
        GLES30.glUseProgram(progAutoGain)
        GLES30.glUniform2f(uniAutoGain.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniAutoGain.uOrientation, 0)
        GLES30.glUniform1i(uniAutoGain.uMirror, 0)
        GLES30.glUniform1f(uniAutoGain.uMid, autoPMid)
        GLES30.glUniform1f(uniAutoGain.uStrength, autoUnderexposeStrength)
        GLES30.glUniform1f(uniAutoGain.uMaxLocalEV, AutoExposure.MAX_LOCAL_EV)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, autoSmoothTexId)
        GLES30.glUniform1i(uniAutoGain.uIllumTex, 0)
        drawQuadRaw(uniAutoGain.aPos, uniAutoGain.aTexCoord)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    private fun bindAutoToneMapTextures() {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, autoCurveTexId)
        GLES30.glUniform1i(uniToneMap.uAutoCurve, 4)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, autoGainTexId)
        GLES30.glUniform1i(uniToneMap.uAutoGain, 5)
        val on = autoUnderexposeEnabled && autoMeterInit && autoGainTexId != 0
        GLES30.glUniform1f(uniToneMap.uAutoEnable, if (on) 1f else 0f)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    private fun ensureToneMapBufFbo(w: Int, h: Int) {
        if (toneMapBufTexId != 0 && toneMapBufW == w && toneMapBufH == h) return
        if (toneMapBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(toneMapBufTexId), 0); toneMapBufTexId = 0 }
        if (toneMapBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(toneMapBufFbo), 0); toneMapBufFbo = 0 }
        toneMapBufW = 0; toneMapBufH = 0

        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        toneMapBufTexId = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, toneMapBufTexId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        toneMapBufFbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, toneMapBufFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, toneMapBufTexId, 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("ToneMap FBO incomplete")
        }
        toneMapBufW = w; toneMapBufH = h
    }

    // ====================== 色调曲线中间 FBO ======================

    private fun ensureCurveBufFbo(w: Int, h: Int) {
        if (curveBufTexId != 0 && curveBufW == w && curveBufH == h) return
        if (curveBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(curveBufTexId), 0); curveBufTexId = 0 }
        if (curveBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(curveBufFbo), 0); curveBufFbo = 0 }
        curveBufW = 0; curveBufH = 0

        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        curveBufTexId = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveBufTexId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        curveBufFbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, curveBufFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, curveBufTexId, 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("Curve FBO incomplete")
        }
        curveBufW = w; curveBufH = h
    }

    // ====================== sRGB Gamma 中间 FBO ======================

    private fun ensureGammaBufFbo(w: Int, h: Int) {
        if (gammaBufTexId != 0 && gammaBufW == w && gammaBufH == h) return
        if (gammaBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(gammaBufTexId), 0); gammaBufTexId = 0 }
        if (gammaBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(gammaBufFbo), 0); gammaBufFbo = 0 }
        gammaBufW = 0; gammaBufH = 0

        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        gammaBufTexId = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, gammaBufTexId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        gammaBufFbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, gammaBufFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, gammaBufTexId, 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("Gamma FBO incomplete")
        }
        gammaBufW = w; gammaBufH = h
    }

    // ====================== 拍照离屏渲染 ======================

    fun renderCaptureToBitmap(
        bayer: ShortArray, w: Int, h: Int,
        blackLevelR: Float, blackLevelG: Float, blackLevelB: Float,
        whiteLevel: Float,
        wbR: Float, wbG: Float, wbB: Float,
        ccmColumnMajor: FloatArray,
        cfaType: Int = 2,
        zoom: Float = digitalZoomFactor
    ): Bitmap? {
        if (w <= 0 || h <= 0 || bayer.size < w * h) return null

        this.blackLevelR = blackLevelR; this.blackLevelG = blackLevelG; this.blackLevelB = blackLevelB
        this.whiteLevel = whiteLevel
        this.wbR = wbR; this.wbG = wbG; this.wbB = wbB
        this.ccm = ccmColumnMajor
        this.cfaType = cfaType
        rawW = w; rawH = h

        // 惰性初始化拍照专用管线：从预览首帧路径移出，缩短启动时间
        if (!rcdInitialized) initRcd()

        val rotated = (orientation == 90 || orientation == 270)
        val fullOutW = if (rotated) h else w
        val fullOutH = if (rotated) w else h
        val crop = ZoomCrop.centered(zoom)
        val (outW, outH) = ZoomCrop.captureSize(fullOutW, fullOutH, crop)

        try { ensureCaptureFbo(outW, outH) } catch (e: Exception) { return null }

        // 上传 RAW
        val shortBuf = ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.nativeOrder())
        shortBuf.asShortBuffer().put(bayer)
        shortBuf.position(0)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, captureFbo)
        GLES30.glViewport(0, 0, captureTexW, captureTexH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        if (!(rcdEnabled && rcdOutTexId != 0)) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            if (lastViewportW > 0 && lastViewportH > 0) {
                GLES30.glViewport(0, 0, lastViewportW, lastViewportH)
            }
            return null
        }

        ensureRcdBuffers(w, h)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, rcdRawTexId)
        GLES31.glTexSubImage2D(GLES31.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES31.GL_RED_INTEGER, GLES31.GL_UNSIGNED_SHORT, shortBuf)
        dispatchRcd(w, h, cfaType, floatArrayOf(blackLevelR, blackLevelG, blackLevelG, blackLevelB),
            whiteLevel, floatArrayOf(wbR, wbG, wbG, wbB))

        // ---- 模块化后处理链（复用预览的各 Pass）----

        // 确保所有中间 FBO 尺寸正确
        ensureCcmBufFbo(w, h)
        ensureToneMapBufFbo(w, h)
        ensureCurveBufFbo(w, h)
        ensureGammaBufFbo(w, h)

        // LSC_RGB: rcdOutTexId (RGBA16F) → ccmBufTexId
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ccmBufFbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(progLscRgb)
        GLES30.glUniform2f(uniLscRgb.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniLscRgb.uOrientation, 0)
        GLES30.glUniform1i(uniLscRgb.uMirror, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rcdOutTexId)
        GLES30.glUniform1i(uniLscRgb.uInputTex, 0)
        val gains = lscGainMap
        if (gains != null && lscGridCols > 0 && lscGridRows > 0 && this.lscTexId != 0) {
            if (lastGainMapRef !== gains) {
                val pixelCount = lscGridCols * lscGridRows * 4
                val halfData = java.nio.ByteBuffer.allocateDirect(pixelCount * 2).order(java.nio.ByteOrder.nativeOrder())
                val halfBuf = halfData.asShortBuffer()
                for (i in 0 until pixelCount) halfBuf.put(floatToHalf(gains[i]).toShort())
                halfBuf.rewind(); halfData.rewind()
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, this.lscTexId)
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_RGBA16F, lscGridCols, lscGridRows, 0, GLES30.GL_RGBA, GL_HALF_FLOAT, halfData)
                lastGainMapRef = gains
            }
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, this.lscTexId)
            GLES30.glUniform1i(uniLscRgb.uLscGainTex, 2)
            GLES30.glUniform2f(uniLscRgb.uLscGridSize, lscGridCols.toFloat(), lscGridRows.toFloat())
            GLES30.glUniform1i(uniLscRgb.uEnableLsc, 1)
        } else {
            GLES30.glUniform1i(uniLscRgb.uEnableLsc, 0)
        }
        drawQuadRaw(uniLscRgb.aPos, uniLscRgb.aTexCoord)

        // CCM: ccmBufTexId → toneMapBufTexId
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, toneMapBufFbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(progCcm)
        GLES30.glUniform2f(uniCcm.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniCcm.uOrientation, 0)
        GLES30.glUniform1i(uniCcm.uMirror, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ccmBufTexId)
        GLES30.glUniform1i(uniCcm.uInputTex, 0)
        GLES30.glUniformMatrix3fv(uniCcm.uCCM, 1, false, ccm, 0)
        drawQuadRaw(uniCcm.aPos, uniCcm.aTexCoord)

        // 自动欠曝校正：拍照路径从同一线性 RGB 输入重新生成局部增益图
        runAutoStages(toneMapBufTexId, w, h, forceMeter = true)

        // 色调映射: toneMapBufTexId → curveBufTexId
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, curveBufFbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(progToneMap)
        GLES30.glUniform2f(uniToneMap.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniToneMap.uOrientation, 0)
        GLES30.glUniform1i(uniToneMap.uMirror, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, toneMapBufTexId)
        GLES30.glUniform1i(uniToneMap.uInputTex, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        if (shCurveTexId != 0) GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shCurveTexId)
        GLES30.glUniform1i(uniToneMap.uShCurve, 2)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glUniform1f(uniToneMap.uToneMapD, toneMapD)
        GLES30.glUniform1f(uniToneMap.uToneMapE, toneMapE)
        GLES30.glUniform1f(uniToneMap.uExpScale, Math.pow(2.0, exposureComp.toDouble()).toFloat())
        GLES30.glUniform1f(uniToneMap.uBlack, (blackPoint / 100f).coerceIn(-2f, 2f) * 0.2f)
        GLES30.glUniform1f(uniToneMap.uShadowComp, shadowComp)
        bindAutoToneMapTextures()
        drawQuadRaw(uniToneMap.aPos, uniToneMap.aTexCoord)

        // 色调曲线: curveBufTexId → gammaBufTexId
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, gammaBufFbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(progToneCurve)
        GLES30.glUniform2f(uniCurve.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniCurve.uOrientation, 0)
        GLES30.glUniform1i(uniCurve.uMirror, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveBufTexId)
        GLES30.glUniform1i(uniCurve.uInputTex, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, toneCurveTexId)
        GLES30.glUniform1i(uniCurve.uToneCurveLUT, 3)
        drawQuadRaw(uniCurve.aPos, uniCurve.aTexCoord)

        // Gamma: gammaBufTexId → ccmBufTexId (复用)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ccmBufFbo)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(progGamma)
        GLES30.glUniform2f(uniGamma.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniGamma.uOrientation, 0)
        GLES30.glUniform1i(uniGamma.uMirror, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, gammaBufTexId)
        GLES30.glUniform1i(uniGamma.uInputTex, 0)
        drawQuadRaw(uniGamma.aPos, uniGamma.aTexCoord)

        // LUT: ccmBufTexId → captureFbo (带旋转)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, captureFbo)
        GLES30.glViewport(0, 0, captureTexW, captureTexH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(progPostProcess)
        GLES30.glUniform2f(uniPost.uAspectScale, 1f, 1f)
        GLES30.glUniform1i(uniPost.uOrientation, orientation)
        GLES30.glUniform1i(uniPost.uMirror, if (mirror) 1 else 0)
        setCropUniforms(uniPost, zoom)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ccmBufTexId)
        GLES30.glUniform1i(uniPost.uInputTex, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
        GLES30.glUniform1i(uniPost.uLutTex, 1)
        GLES30.glUniform1f(uniPost.uLutSizeLoc, lutSize.toFloat())
        GLES30.glUniform1i(uniPost.uEnableLut, if (lutEnabled && lutFloatArray != null) 1 else 0)
        GLES30.glUniform1f(uniPost.uLutIntensity, lutIntensity)
        GLES30.glUniform1f(uniPost.uSaturation, saturation)
        drawQuadRaw(uniPost.aPos, uniPost.aTexCoord)

        return readCaptureBitmap(outW, outH)
    }

    private fun readCaptureBitmap(outW: Int, outH: Int): Bitmap? {
        try {
            val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val stripHeight = 512
            val stripBytes = ByteBuffer.allocateDirect(outW * stripHeight * 4).order(ByteOrder.nativeOrder())
            val tReadStart = System.nanoTime()
            var totalReadTime = 0L
            var totalConvertTime = 0L
            for (y in 0 until outH step stripHeight) {
                val curH = minOf(stripHeight, outH - y)
                stripBytes.clear()
                stripBytes.limit(outW * curH * 4)
                val tGlRead = System.nanoTime()
                GLES30.glReadPixels(0, y, outW, curH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, stripBytes)
                totalReadTime += System.nanoTime() - tGlRead
                stripBytes.position(0)
                val tConvert = System.nanoTime()
                val argbStrip = IntArray(outW * curH)
                for (sy in 0 until curH) {
                    for (sx in 0 until outW) {
                        val r = stripBytes.get().toInt() and 0xFF
                        val g = stripBytes.get().toInt() and 0xFF
                        val b = stripBytes.get().toInt() and 0xFF
                        val a = stripBytes.get().toInt() and 0xFF
                        val destY = curH - 1 - sy
                        argbStrip[destY * outW + sx] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
                totalConvertTime += System.nanoTime() - tConvert
                bitmap.setPixels(argbStrip, 0, outW, 0, outH - y - curH, outW, curH)
            }
            android.util.Log.d("ClassicCamera", String.format("readCaptureBitmap: glReadPixels=%.1fms convert+setPixels=%.1fms total=%.1fms (strips=%d, stripH=%d)",
                totalReadTime / 1_000_000.0,
                totalConvertTime / 1_000_000.0,
                (System.nanoTime() - tReadStart) / 1_000_000.0,
                (outH + stripHeight - 1) / stripHeight,
                stripHeight))
            return bitmap
        } catch (e: Exception) {
            android.util.Log.e("ClassicCamera", "readCaptureBitmap error: ${e.message}", e)
            return null
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            if (lastViewportW > 0 && lastViewportH > 0) {
                GLES30.glViewport(0, 0, lastViewportW, lastViewportH)
            }
        }
    }

    /**
     * 对一张已解码的 RGB 图做 GPU LUT 滤镜（GL 线程中调用）。
     * 只复用 LUT pass（progPostProcess + lutTextureId），逐像素点运算，可安全分块，结果与整图一致。
     * [maxTexOverride] >0 时强制 tile 尺寸（便于测试）。
     */
    fun applyLutToBitmap(input: Bitmap, lut: FloatArray?, intensity: Float, maxTexOverride: Int = 0): Bitmap? {
        val w = input.width; val h = input.height
        if (w <= 0 || h <= 0) return null

        setLut(lut)
        lutIntensity = intensity

        val maxInt = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxInt, 0)
        val maxTex = if (maxInt[0] > 0) maxInt[0] else 4096
        // 固定小块处理：若用 MAX_TEXTURE_SIZE，一张 6144x8192 的照片会成为单个 tile，
        // 单次 readPixels 就需要 192MB 直连内存 + 192MB IntArray，必然 OOM。
        val tile = if (maxTexOverride > 0) maxTexOverride else minOf(LUT_TILE_SIZE, maxTex)

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val inputTex = IntArray(1)
        GLES30.glGenTextures(1, inputTex, 0)
        val srcTex = inputTex[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        // tile 级缓冲只分配一次并循环复用，峰值内存与整图尺寸无关（约 8MB）
        val tilePixels = IntArray(tile * tile)
        val readBuf = ByteBuffer.allocateDirect(tile * tile * 4).order(ByteOrder.nativeOrder())
        val readInts = readBuf.asIntBuffer()

        try {
            for (ty in 0 until h step tile) {
                val th = minOf(tile, h - ty)
                for (tx in 0 until w step tile) {
                    val tw = minOf(tile, w - tx)
                    val tileBmp = Bitmap.createBitmap(input, tx, ty, tw, th)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
                    GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, tileBmp, 0)

                    ensureCaptureFbo(tw, th)
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, captureFbo)
                    GLES30.glViewport(0, 0, tw, th)
                    GLES30.glClearColor(0f, 0f, 0f, 1f)
                    GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

                    GLES30.glUseProgram(progPostProcess)
                    GLES30.glUniform2f(uniPost.uAspectScale, 1f, 1f)
                    GLES30.glUniform1i(uniPost.uOrientation, 0)
                    GLES30.glUniform1i(uniPost.uMirror, 0)
                    resetCropUniforms(uniPost)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
                    GLES30.glUniform1i(uniPost.uInputTex, 0)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
                    GLES30.glUniform1i(uniPost.uLutTex, 1)
                    GLES30.glUniform1f(uniPost.uLutSizeLoc, lutSize.toFloat())
                    GLES30.glUniform1i(uniPost.uEnableLut, if (lutEnabled && lutFloatArray != null) 1 else 0)
                    GLES30.glUniform1f(uniPost.uLutIntensity, intensity)
                    GLES30.glUniform1f(uniPost.uSaturation, 1f)
                    drawQuadRaw(uniPost.aPos, uniPost.aTexCoord)

                    // 复用缓冲读回（一次读成 int，避免逐字节 4 次 get 的开销）
                    readBuf.clear()
                    GLES30.glReadPixels(0, 0, tw, th, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, readBuf)
                    readInts.clear()
                    readInts.get(tilePixels, 0, tw * th)
                    // 小端序直连内存读出的 int 为 ABGR（R 在低字节），交换 R/B 得 ARGB
                    for (i in 0 until tw * th) {
                        val v = tilePixels[i]
                        tilePixels[i] = (v and -0x1000000) or ((v and 0x000000FF) shl 16) or
                            (v and 0x0000FF00) or ((v ushr 16) and 0x000000FF)
                    }
                    out.setPixels(tilePixels, 0, tw, tx, ty, tw, th)

                    if (tileBmp !== input) tileBmp.recycle()
                }
            }
        } finally {
            GLES30.glDeleteTextures(1, inputTex, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            if (lastViewportW > 0 && lastViewportH > 0) {
                GLES30.glViewport(0, 0, lastViewportW, lastViewportH)
            }
        }
        return out
    }

    /**
     * 把 LUT 滤镜结果直接渲染到当前 MakeCurrent 的窗口 surface（FBO 0）。
     * 用于 TextureView 实时预览，无 glReadPixels 读回，切换滤镜流畅。
     * 内部做 aspect-fit 适配到 [viewW]x[viewH]。GL 线程中调用。
     */
    fun renderLutToView(input: Bitmap, lut: FloatArray?, intensity: Float, viewW: Int, viewH: Int) {
        if (viewW <= 0 || viewH <= 0 || input.width <= 0 || input.height <= 0) return
        setLut(lut)
        lutIntensity = intensity

        // 若原图超过纹理上限，预览用缩放图上传（仅影响预览显示，不影响保存的全图）
        var src = input
        val maxInt = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxInt, 0)
        val maxTex = if (maxInt[0] > 0) maxInt[0] else 4096
        val needsDownscale = src.width > maxTex || src.height > maxTex
        if (needsDownscale) {
            val s = minOf(maxTex.toFloat() / src.width, maxTex.toFloat() / src.height)
            val nw = (src.width * s).toInt().coerceAtLeast(1)
            val nh = (src.height * s).toInt().coerceAtLeast(1)
            src = Bitmap.createScaledBitmap(src, nw, nh, true)
        }

        val inputTex = IntArray(1)
        GLES30.glGenTextures(1, inputTex, 0)
        val srcTex = inputTex[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, src, 0)
        if (src !== input) src.recycle()

        // 绘制到窗口 surface（FBO 0），做 aspect-fit
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewW, viewH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(progPostProcess)
        val imgAspect = input.width.toFloat() / input.height.toFloat()
        val viewAspect = viewW.toFloat() / viewH.toFloat()
        val (ax, ay) = if (imgAspect > viewAspect) Pair(1f, viewAspect / imgAspect)
            else Pair(imgAspect / viewAspect, 1f)
        GLES30.glUniform2f(uniPost.uAspectScale, ax, ay)
        GLES30.glUniform1i(uniPost.uOrientation, 0)
        GLES30.glUniform1i(uniPost.uMirror, 0)
        resetCropUniforms(uniPost)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
        GLES30.glUniform1i(uniPost.uInputTex, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
        GLES30.glUniform1i(uniPost.uLutTex, 1)
        GLES30.glUniform1f(uniPost.uLutSizeLoc, lutSize.toFloat())
        GLES30.glUniform1i(uniPost.uEnableLut, if (lutEnabled && lutFloatArray != null) 1 else 0)
        GLES30.glUniform1f(uniPost.uLutIntensity, intensity)
        GLES30.glUniform1f(uniPost.uSaturation, 1f)
        drawQuadRawFlipped(uniPost.aPos, uniPost.aTexCoord)

        GLES30.glDeleteTextures(1, inputTex, 0)
    }

    /** 设置 LUT 数据（GL 线程中调用）。null = 关闭滤镜。 */
    fun setLut(data: FloatArray?) {
        lutFloatArray = data
        lutEnabled = data != null
        lutSize = data?.let { LutUtils.lutSizeOf(it).takeIf { s -> s > 0 } } ?: LutUtils.LUT_SIZE
        if (data != null && lutTextureId != 0) {
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {}
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
            GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, lutSize, lutSize, lutSize, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, lutToBuffer3D(data))
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {}
        }
    }

    private fun lutToBuffer3D(lut: FloatArray): java.nio.ByteBuffer {
        val size = LutUtils.lutSizeOf(lut).takeIf { it > 0 } ?: LutUtils.LUT_SIZE
        val buf = java.nio.ByteBuffer.allocateDirect(size * size * size * 4).order(java.nio.ByteOrder.nativeOrder())
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val idx = (b * size * size + g * size + r) * 3
                    buf.put((lut[idx] * 255f).toInt().coerceIn(0, 255).toByte())
                    buf.put((lut[idx + 1] * 255f).toInt().coerceIn(0, 255).toByte())
                    buf.put((lut[idx + 2] * 255f).toInt().coerceIn(0, 255).toByte())
                    buf.put(255.toByte())
                }
            }
        }
        buf.rewind()
        return buf
    }

    // ====================== 色调曲线 ======================

    private val TONE_CURVE_LUT_SIZE = 256

    /** 上传 y=x 恒等曲线到纹理。 */
    private fun uploadIdentityToneCurve() {
        val buf = java.nio.ByteBuffer.allocateDirect(TONE_CURVE_LUT_SIZE).order(java.nio.ByteOrder.nativeOrder())
        for (i in 0 until TONE_CURVE_LUT_SIZE) {
            buf.put((i * 255 / (TONE_CURVE_LUT_SIZE - 1)).toByte())
        }
        buf.rewind()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, toneCurveTexId)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GL_R8, TONE_CURVE_LUT_SIZE, 1, 0, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, buf)
    }

    /** 从 float[256] LUT 更新纹理。 */
    private fun uploadToneCurveLUT(lut: FloatArray) {
        val buf = java.nio.ByteBuffer.allocateDirect(TONE_CURVE_LUT_SIZE).order(java.nio.ByteOrder.nativeOrder())
        for (i in 0 until TONE_CURVE_LUT_SIZE.coerceAtMost(lut.size)) {
            buf.put((lut[i].coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255).toByte())
        }
        buf.rewind()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, toneCurveTexId)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, TONE_CURVE_LUT_SIZE, 1, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, buf)
    }

    /** 设置色调曲线（GL 线程中调用）。null = 重置为恒等曲线。 */
    fun setToneCurve(points: FloatArray?) {
        toneCurvePoints = points
        if (points == null) {
            uploadIdentityToneCurve()
        } else {
            val lut = ToneCurveEngine.generateLUT(points, TONE_CURVE_LUT_SIZE)
            uploadToneCurveLUT(lut)
        }
    }

    // ====================== 资源管理 ======================

    private fun checkGlError(op: String) {
        var error: Int
        while (GLES30.glGetError().also { error = it } != GLES30.GL_NO_ERROR) {
            android.util.Log.e("ClassicCamera", "GL error after $op: $error")
        }
    }

    private fun ensureCaptureFbo(w: Int, h: Int) {
        if (captureTex != 0 && captureTexW == w && captureTexH == h) return
        if (captureTex != 0) { GLES30.glDeleteTextures(1, intArrayOf(captureTex), 0); captureTex = 0 }
        if (captureFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(captureFbo), 0); captureFbo = 0 }
        captureTexW = 0; captureTexH = 0

        val texs = IntArray(1)
        GLES30.glGenTextures(1, texs, 0)
        captureTex = texs[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, captureTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        captureFbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, captureFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, captureTex, 0)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            throw RuntimeException("Capture FBO incomplete")
        }
        captureTexW = w; captureTexH = h
    }

    fun release() {
        if (captureTex != 0) { GLES30.glDeleteTextures(1, intArrayOf(captureTex), 0); captureTex = 0 }
        if (captureFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(captureFbo), 0); captureFbo = 0 }
        if (texId != 0) { GLES30.glDeleteTextures(1, intArrayOf(texId), 0); texId = 0 }
        if (lutTextureId != 0) { GLES30.glDeleteTextures(1, intArrayOf(lutTextureId), 0); lutTextureId = 0 }
        if (lscTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(lscTexId), 0); lscTexId = 0 }
        if (toneCurveTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(toneCurveTexId), 0); toneCurveTexId = 0 }
        if (shCurveTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(shCurveTexId), 0); shCurveTexId = 0 }
        if (progBlit != 0) { GLES30.glDeleteProgram(progBlit); progBlit = 0 }
        if (rcdRawTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(rcdRawTexId), 0); rcdRawTexId = 0 }
        if (rcdOutTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(rcdOutTexId), 0); rcdOutTexId = 0 }
        if (rcdSsbo[0] != 0) { GLES31.glDeleteBuffers(9, rcdSsbo, 0); rcdSsbo.fill(0) }
        val progs = intArrayOf(rcdPopulateProg, rcdStep1Prog, rcdStep2Prog, rcdStep3Prog, rcdStep40Prog, rcdStep41Prog, rcdStep42Prog, rcdStep43Prog, rcdWriteProg)
        for (p in progs) if (p != 0) GLES30.glDeleteProgram(p)
        rcdPopulateProg = 0; rcdStep1Prog = 0; rcdStep2Prog = 0; rcdStep3Prog = 0
        rcdStep40Prog = 0; rcdStep41Prog = 0; rcdStep42Prog = 0; rcdStep43Prog = 0; rcdWriteProg = 0
        rcdInitialized = false; rcdEnabled = false
        if (blTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(blTexId), 0); blTexId = 0 }
        if (blFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(blFbo), 0); blFbo = 0 }
        if (progBlSub != 0) { GLES30.glDeleteProgram(progBlSub); progBlSub = 0 }
        if (bayerDsBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(bayerDsBufTexId), 0); bayerDsBufTexId = 0 }
        if (bayerDsBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(bayerDsBufFbo), 0); bayerDsBufFbo = 0 }
        if (progBayerDs != 0) { GLES30.glDeleteProgram(progBayerDs); progBayerDs = 0 }
        if (lscBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(lscBufTexId), 0); lscBufTexId = 0 }
        if (lscBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(lscBufFbo), 0); lscBufFbo = 0 }
        if (progLsc != 0) { GLES30.glDeleteProgram(progLsc); progLsc = 0 }
        if (progLscRgb != 0) { GLES30.glDeleteProgram(progLscRgb); progLscRgb = 0 }
        if (wbBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(wbBufTexId), 0); wbBufTexId = 0 }
        if (wbBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(wbBufFbo), 0); wbBufFbo = 0 }
        if (progWb != 0) { GLES30.glDeleteProgram(progWb); progWb = 0 }
        if (cfaBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(cfaBufTexId), 0); cfaBufTexId = 0 }
        if (cfaBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(cfaBufFbo), 0); cfaBufFbo = 0 }
        if (progCfaReorder != 0) { GLES30.glDeleteProgram(progCfaReorder); progCfaReorder = 0 }
        if (mhcBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(mhcBufTexId), 0); mhcBufTexId = 0 }
        if (mhcBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(mhcBufFbo), 0); mhcBufFbo = 0 }
        if (progMhcDemosaic != 0) { GLES30.glDeleteProgram(progMhcDemosaic); progMhcDemosaic = 0 }
        if (progPostProcess != 0) { GLES30.glDeleteProgram(progPostProcess); progPostProcess = 0 }
        if (ccmBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(ccmBufTexId), 0); ccmBufTexId = 0 }
        if (ccmBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(ccmBufFbo), 0); ccmBufFbo = 0 }
        if (progCcm != 0) { GLES30.glDeleteProgram(progCcm); progCcm = 0 }
        if (toneMapBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(toneMapBufTexId), 0); toneMapBufTexId = 0 }
        if (toneMapBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(toneMapBufFbo), 0); toneMapBufFbo = 0 }
        if (progToneMap != 0) { GLES30.glDeleteProgram(progToneMap); progToneMap = 0 }
        if (curveBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(curveBufTexId), 0); curveBufTexId = 0 }
        if (curveBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(curveBufFbo), 0); curveBufFbo = 0 }
        if (progToneCurve != 0) { GLES30.glDeleteProgram(progToneCurve); progToneCurve = 0 }
        if (gammaBufTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(gammaBufTexId), 0); gammaBufTexId = 0 }
        if (gammaBufFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(gammaBufFbo), 0); gammaBufFbo = 0 }
        if (progGamma != 0) { GLES30.glDeleteProgram(progGamma); progGamma = 0 }
        if (autoCurveTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(autoCurveTexId), 0); autoCurveTexId = 0 }
        if (autoMeterTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(autoMeterTexId), 0); autoMeterTexId = 0 }
        if (autoMeterFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(autoMeterFbo), 0); autoMeterFbo = 0 }
        if (autoLumaTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(autoLumaTexId), 0); autoLumaTexId = 0 }
        if (autoLumaFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(autoLumaFbo), 0); autoLumaFbo = 0 }
        if (autoSmoothTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(autoSmoothTexId), 0); autoSmoothTexId = 0 }
        if (autoSmoothFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(autoSmoothFbo), 0); autoSmoothFbo = 0 }
        if (autoGainTexId != 0) { GLES30.glDeleteTextures(1, intArrayOf(autoGainTexId), 0); autoGainTexId = 0 }
        if (autoGainFbo != 0) { GLES30.glDeleteFramebuffers(1, intArrayOf(autoGainFbo), 0); autoGainFbo = 0 }
        if (autoMeterSync != 0L) { GLES30.glDeleteSync(autoMeterSync); autoMeterSync = 0L }
        if (autoMeterPbo != 0) { GLES30.glDeleteBuffers(1, intArrayOf(autoMeterPbo), 0); autoMeterPbo = 0 }
        autoMeterPending = false
        if (progAutoMeter != 0) { GLES30.glDeleteProgram(progAutoMeter); progAutoMeter = 0 }
        if (progAutoLuma != 0) { GLES30.glDeleteProgram(progAutoLuma); progAutoLuma = 0 }
        if (progAutoBilateral != 0) { GLES30.glDeleteProgram(progAutoBilateral); progAutoBilateral = 0 }
        if (progAutoGain != 0) { GLES30.glDeleteProgram(progAutoGain); progAutoGain = 0 }
    }

    // ====================== GL 工具 ======================

    private fun floatToHalf(f: Float): Int {
        val bits = java.lang.Float.floatToIntBits(f)
        val sign = (bits ushr 16) and 0x8000
        var mant = bits and 0x7fffff
        var exp = ((bits ushr 23) and 0xff) - 127 + 15
        if (exp >= 31) return sign or 0x7c00
        if (exp <= 0) {
            mant = mant or 0x800000
            var shift = 14 - exp
            val half = (mant shr shift).toInt()
            return sign or (half and 0x7fff)
        }
        return sign or (exp shl 10) or (mant shr 13)
    }

    private fun floatBuf(a: FloatArray): FloatBuffer {
        val bb = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder())
        val fb = bb.asFloatBuffer()
        fb.put(a); fb.position(0)
        return fb
    }

    private fun createProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compile(GLES30.GL_VERTEX_SHADER, vsSrc)
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vs); GLES30.glAttachShader(p, fs)
        GLES30.glLinkProgram(p)
        val link = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, link, 0)
        if (link[0] != GLES30.GL_TRUE) {
            throw RuntimeException("link fail: ${GLES30.glGetProgramInfoLog(p)}")
        }
        GLES30.glDeleteShader(vs); GLES30.glDeleteShader(fs)
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] != GLES30.GL_TRUE) {
            throw RuntimeException("compile fail: ${GLES30.glGetShaderInfoLog(s)}\n$src")
        }
        return s
    }

    private fun compileCompute(src: String): Int {
        val s = GLES31.glCreateShader(GLES31.GL_COMPUTE_SHADER)
        GLES31.glShaderSource(s, src)
        GLES31.glCompileShader(s)
        val ok = IntArray(1)
        GLES31.glGetShaderiv(s, GLES31.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] != GLES31.GL_TRUE) {
            throw RuntimeException("compute compile fail: ${GLES31.glGetShaderInfoLog(s)}")
        }
        val p = GLES31.glCreateProgram()
        GLES31.glAttachShader(p, s)
        GLES31.glLinkProgram(p)
        val link = IntArray(1)
        GLES31.glGetProgramiv(p, GLES31.GL_LINK_STATUS, link, 0)
        if (link[0] != GLES31.GL_TRUE) {
            throw RuntimeException("compute link fail: ${GLES31.glGetProgramInfoLog(p)}")
        }
        GLES31.glDeleteShader(s)
        return p
    }

    // ====================== 着色器 ======================

    // ===== 共享 Shader 构建 =====

    // ===== 黑电平扣除 Fragment Shader =====
    private val BLACK_LEVEL_FS = """
#version 300 es
precision highp float;
uniform highp sampler2D uRawTex;
uniform vec3 uBlackLevel;
in vec2 vUV;
out vec4 frag;

int ch(int x, int y) {
    return ((y & 1) == 0) ? (((x & 1) == 0) ? 0 : 1) : (((x & 1) == 0) ? 1 : 2);
}

void main() {
    ivec2 center = ivec2(floor(vUV * vec2(textureSize(uRawTex, 0))));
    int channel = ch(center.x, center.y);
    float bl = (channel == 0) ? uBlackLevel.r
              : ((channel == 1) ? uBlackLevel.g : uBlackLevel.b);
    float raw = texture(uRawTex, vUV).r;
    frag = vec4(max(raw - bl, 0.0), 0.0, 0.0, 1.0);
}
""".trimIndent()

    // ===== LSC 增益 Fragment Shader =====
    private val LSC_FS = """
#version 300 es
precision highp float;
uniform highp sampler2D uInputTex;
uniform highp sampler2D uLscGainTex;
uniform vec2 uLscGridSize;
uniform bool uEnableLsc;
in vec2 vUV;
out vec4 frag;

int ch(int x, int y) {
    return ((y & 1) == 0) ? (((x & 1) == 0) ? 0 : 1) : (((x & 1) == 0) ? 1 : 2);
}

void main() {
    float val = texture(uInputTex, vUV).r;
    if (uEnableLsc) {
        ivec2 center = ivec2(floor(vUV * vec2(textureSize(uInputTex, 0))));
        int channel = ch(center.x, center.y);
        vec2 tc = vec2(
            (vUV.x * (uLscGridSize.x - 1.0) + 0.5) / uLscGridSize.x,
            (vUV.y * (uLscGridSize.y - 1.0) + 0.5) / uLscGridSize.y
        );
        vec4 gain = texture(uLscGainTex, tc);
        val *= (channel == 0) ? gain.r : ((channel == 1) ? gain.g : gain.b);
    }
    frag = vec4(val, 0.0, 0.0, 1.0);
}
""".trimIndent()

    // ===== CFA 重排 Fragment Shader（任意排列 → RGGB）=====
    private val CFA_REORDER_FS = """
#version 300 es
precision highp float;
uniform highp sampler2D uInputTex;
uniform int uCfaPattern;
in vec2 vUV;
out vec4 frag;

void main() {
    ivec2 sz = textureSize(uInputTex, 0);
    ivec2 pos = ivec2(floor(vUV * vec2(sz)));
    int bx = pos.x / 2 * 2;
    int by = pos.y / 2 * 2;
    int rx = pos.x - bx;
    int ry = pos.y - by;

    float s00 = texelFetch(uInputTex, ivec2(bx, by), 0).r;
    float s10 = texelFetch(uInputTex, ivec2(bx + 1, by), 0).r;
    float s01 = texelFetch(uInputTex, ivec2(bx, by + 1), 0).r;
    float s11 = texelFetch(uInputTex, ivec2(bx + 1, by + 1), 0).r;

    float result;
    if (uCfaPattern == 0) {
        result = (rx == 0) ? ((ry == 0) ? s00 : s01) : ((ry == 0) ? s10 : s11);
    } else if (uCfaPattern == 1) {
        result = (rx == 0) ? ((ry == 0) ? s10 : s11) : ((ry == 0) ? s00 : s01);
    } else if (uCfaPattern == 2) {
        result = (rx == 0) ? ((ry == 0) ? s01 : s00) : ((ry == 0) ? s11 : s10);
    } else {
        result = (rx == 0) ? ((ry == 0) ? s11 : s10) : ((ry == 0) ? s01 : s00);
    }
    frag = vec4(result, 0.0, 0.0, 1.0);
}
""".trimIndent()

    // ===== WB 归一化 Fragment Shader =====
    private val WB_NORM_FS = """
#version 300 es
precision highp float;
uniform highp sampler2D uInputTex;
uniform vec3 uBlackLevel;
uniform float uWhiteLevel;
uniform vec3 uWBGain;
in vec2 vUV;
out vec4 frag;

int ch(int x, int y) {
    return ((y & 1) == 0) ? (((x & 1) == 0) ? 0 : 1) : (((x & 1) == 0) ? 1 : 2);
}

void main() {
    ivec2 center = ivec2(floor(vUV * vec2(textureSize(uInputTex, 0))));
    int channel = ch(center.x, center.y);
    float bl = (channel == 0) ? uBlackLevel.r : ((channel == 1) ? uBlackLevel.g : uBlackLevel.b);
    float wb = (channel == 0) ? uWBGain.r  : ((channel == 1) ? uWBGain.g  : uWBGain.b);
    float raw = texture(uInputTex, vUV).r;
    frag = vec4(raw / (uWhiteLevel - bl) * wb, 0.0, 0.0, 1.0);
}
""".trimIndent()

    private val BLIT_VS = """
        #version 300 es
        precision highp float;
        layout(location=0) in vec2 aPos;
        layout(location=1) in vec2 aTexCoord;
        out vec2 vTexCoord;
        void main() {
            gl_Position = vec4(aPos, 0.0, 1.0);
            vTexCoord = aTexCoord;
        }
    """.trimIndent()

    private val BLIT_FS = """
        #version 300 es
        precision highp float;
        in vec2 vTexCoord;
        out vec4 fragColor;
        uniform highp sampler2D uTexture;
        void main() {
            fragColor = texture(uTexture, vTexCoord);
        }
    """.trimIndent()

    private val VS = """
        #version 300 es
        precision highp float;
        layout(location=0) in vec2 aPos;
        layout(location=1) in vec2 aTexCoord;
        uniform vec2 uAspectScale;
        uniform int uOrientation;
        uniform bool uMirror;
        out vec2 vUV;
        void main(){
            vec2 uv = aTexCoord;
            if (uMirror) uv.x = 1.0 - uv.x;
            if (uOrientation == 0) {
                vUV = vec2(uv.x, 1.0 - uv.y);
            } else if (uOrientation == 90) {
                vUV = vec2(uv.y, 1.0 - uv.x);
            } else if (uOrientation == 180) {
                vUV = vec2(1.0 - uv.x, uv.y);
            } else {
                vUV = vec2(1.0 - uv.y, uv.x);
            }
            gl_Position = vec4(aPos * uAspectScale, 0.0, 1.0);
        }
    """.trimIndent()

    // ===== 最终输出专用 VS：先做数码变焦裁切，再做 mirror/orientation =====
    private val POST_VS = """
        #version 300 es
        precision highp float;
        layout(location=0) in vec2 aPos;
        layout(location=1) in vec2 aTexCoord;
        uniform vec2 uAspectScale;
        uniform int uOrientation;
        uniform bool uMirror;
        uniform vec2 uCropOrigin;
        uniform vec2 uCropSize;
        out vec2 vUV;
        void main(){
            vec2 uv = uCropOrigin + aTexCoord * uCropSize;
            if (uMirror) uv.x = 1.0 - uv.x;
            if (uOrientation == 0) {
                vUV = vec2(uv.x, 1.0 - uv.y);
            } else if (uOrientation == 90) {
                vUV = vec2(uv.y, 1.0 - uv.x);
            } else if (uOrientation == 180) {
                vUV = vec2(1.0 - uv.x, uv.y);
            } else {
                vUV = vec2(1.0 - uv.y, uv.x);
            }
            gl_Position = vec4(aPos * uAspectScale, 0.0, 1.0);
        }
    """.trimIndent()

    // ===== MHC 5×5 去马赛克独立 Pass（输入 RGGB 单通道 → 输出 RGB）=====
    private val MHC_DEMOSAIC_FS = """
#version 300 es
precision highp float;
uniform highp sampler2D uInputTex;
in vec2 vUV;
out vec4 frag;

void main() {
    vec2 sz = vec2(textureSize(uInputTex, 0));
    vec2 grid = vec2(1.0) / sz;
    ivec2 center = ivec2(floor(vUV * sz));
    int bx = center.x; int by = center.y;

    float s[25];
    int idx = 0;
    for (int dy = -2; dy <= 2; dy++) {
        for (int dx = -2; dx <= 2; dx++) {
            s[idx] = texture(uInputTex, vUV + vec2(float(dx)*grid.x, float(dy)*grid.y)).r;
            idx++;
        }
    }

    float d0 = (-s[2] + 2.0*s[7] - s[10] + 2.0*s[11] + 4.0*s[12] + 2.0*s[13] - s[14] + 2.0*s[17] - s[22]) / 8.0;
    float d1 = (s[2] - 2.0*s[6] - 2.0*s[8] - 2.0*s[10] + 8.0*s[11] + 10.0*s[12] + 8.0*s[13] - 2.0*s[14] - 2.0*s[16] - 2.0*s[18] + s[22]) / 16.0;
    float d2 = (-2.0*s[2] - 2.0*s[6] + 8.0*s[7] - 2.0*s[8] + s[10] + 10.0*s[12] + s[14] - 2.0*s[16] + 8.0*s[17] - 2.0*s[18] - 2.0*s[22]) / 16.0;
    float d3 = (-3.0*s[2] + 4.0*s[6] + 4.0*s[8] - 3.0*s[10] + 12.0*s[12] - 3.0*s[14] + 4.0*s[16] + 4.0*s[18] - 3.0*s[22]) / 16.0;

    bool R_row = (by & 1) == 0;
    bool B_row = !R_row;
    bool R_col = (bx & 1) == 0;
    bool B_col = !R_col;

    float R, G, B;
    if (R_row && R_col) { R = s[12]; G = d0; B = d3; }
    else if (R_row && B_col) { R = d1; G = s[12]; B = d2; }
    else if (B_row && R_col) { R = d2; G = s[12]; B = d1; }
    else { R = d3; G = d0; B = s[12]; }

    frag = vec4(R, G, B, 1.0);
}
""".trimIndent()

    // ===== CCM 色彩校正独立 Pass =====
    private val CCM_FS = """
#version 300 es
precision highp float;
uniform highp sampler2D uInputTex;
uniform mat3 uCCM;
in vec2 vUV;
out vec4 frag;

void main() {
    vec3 rgb = texture(uInputTex, vUV).rgb;
    frag = vec4(max(uCCM * rgb, 0.0), 1.0);
}
""".trimIndent()

    // ===== 线性域复合色调映射（RawTherapee 风格：曝光 + 黑点/阴影曲线）=====
    // ===== 自动欠曝校正：64x64 亮度统计（sqrt 编码进 RGBA8 提高暗部精度） =====
    private val AUTO_METER_FS = """
#version 300 es
precision highp float;
uniform highp sampler2D uInputTex;
uniform vec2 uOutSize;
in vec2 vUV;
out vec4 frag;

void main() {
    vec2 cell = clamp(floor(vUV * uOutSize), vec2(0.0), uOutSize - 1.0);
    vec2 base = (cell + 0.5) / uOutSize;
    vec2 stepUV = 1.0 / (uOutSize * 4.0);
    float sum = 0.0;
    for (int j = 0; j < 4; j++) {
        for (int i = 0; i < 4; i++) {
            vec2 uv = clamp(base + (vec2(float(i), float(j)) - 1.5) * stepUV, 0.0, 1.0);
            vec3 rgb = texture(uInputTex, uv).rgb;
            float l = max(dot(max(rgb, 0.0), vec3(0.2126, 0.7152, 0.0722)), 0.0);
            sum += sqrt(clamp(l, 0.0, 1.0));
        }
    }
    float v = sum / 16.0;
    frag = vec4(v, v, v, 1.0);
}
""".trimIndent()

    // ===== 自动欠曝校正：1/8 亮度图（4x4 box 下采样） =====
    private val AUTO_LUMA_DS_FS = """
#version 300 es
precision highp float;
uniform highp sampler2D uInputTex;
uniform vec2 uOutSize;
in vec2 vUV;
out vec4 frag;

void main() {
    vec2 cell = clamp(floor(vUV * uOutSize), vec2(0.0), uOutSize - 1.0);
    vec2 base = (cell + 0.5) / uOutSize;
    vec2 stepUV = 1.0 / (uOutSize * 4.0);
    float sum = 0.0;
    for (int j = 0; j < 4; j++) {
        for (int i = 0; i < 4; i++) {
            vec2 uv = clamp(base + (vec2(float(i), float(j)) - 1.5) * stepUV, 0.0, 1.0);
            vec3 rgb = texture(uInputTex, uv).rgb;
            sum += max(dot(max(rgb, 0.0), vec3(0.2126, 0.7152, 0.0722)), 0.0);
        }
    }
    frag = vec4(sum / 16.0, 0.0, 0.0, 1.0);
}
""".trimIndent()

    // ===== 自动欠曝校正：log 域双边滤波（5x5） =====
    private val AUTO_BILATERAL_FS = """
#version 300 es
precision highp float;
uniform highp sampler2D uInputTex;
uniform vec2 uTexel;
uniform float uSigmaR;
in vec2 vUV;
out vec4 frag;

void main() {
    float c = log(max(texture(uInputTex, vUV).r, 1e-4));
    float sum = 0.0;
    float wsum = 0.0;
    float inv2s = 1.0 / (2.0 * 1.5 * 1.5);
    float inv2r = 1.0 / (2.0 * uSigmaR * uSigmaR);
    for (int dy = -2; dy <= 2; dy++) {
        for (int dx = -2; dx <= 2; dx++) {
            vec2 uv = vUV + vec2(float(dx), float(dy)) * uTexel;
            float v = log(max(texture(uInputTex, uv).r, 1e-4));
            float d = v - c;
            float ws = exp(-float(dx * dx + dy * dy) * inv2s);
            float wr = exp(-d * d * inv2r);
            float w = ws * wr;
            sum += w * v;
            wsum += w;
        }
    }
    frag = vec4(exp(sum / max(wsum, 1e-5)), 0.0, 0.0, 1.0);
}
""".trimIndent()

    // ===== 自动欠曝校正：局部增益图 =====
    private val AUTO_GAIN_FS = """
#version 300 es
precision highp float;
uniform highp sampler2D uIllumTex;
uniform float uMid;
uniform float uStrength;
uniform float uMaxLocalEV;
in vec2 vUV;
out vec4 frag;

void main() {
    float illum = max(texture(uIllumTex, vUV).r, 1e-4);
    float mid = max(uMid, 0.01);
    float deltaEV = log2(mid / illum);
    float gainEV = clamp(deltaEV, 0.0, 1.2) * uStrength * uMaxLocalEV;
    // 极暗区域噪声太大，少提或不提
    gainEV *= smoothstep(0.0015, 0.012, illum);
    // 局部高光保护
    gainEV *= 1.0 - smoothstep(0.75, 1.0, illum);
    frag = vec4(exp2(gainEV), 0.0, 0.0, 1.0);
}
""".trimIndent()

    private val TONE_MAP_FS = """
#version 300 es
precision highp float;
uniform highp sampler2D uInputTex;
uniform highp sampler2D uShCurve;
uniform float uToneMapD;
uniform float uToneMapE;
uniform float uExpScale;      // 2^exposureComp
uniform float uBlack;         // 黑点 b（≈±0.2）
uniform float uShadowComp;    // 阴影压缩 0..100
in vec2 vUV;
out vec4 frag;

uniform float uAutoEnable;
uniform highp sampler2D uAutoCurve;
uniform highp sampler2D uAutoGain;

const float SCALE = 65536.0;

void main() {
    // 还原到 0-65535 线性域（WB pass 已归一化到 ~[0,1]）
    vec3 rgb = texture(uInputTex, vUV).rgb;
    if (uAutoEnable > 0.5) {
        float lum0 = max(dot(max(rgb, 0.0), vec3(0.2126, 0.7152, 0.0722)), 0.0);
        // 1) 局部增益（低分辨率增益图双线性上采样），像素本身接近高光时衰减增益
        float g = texture(uAutoGain, vUV).r;
        g = mix(g, 1.0, smoothstep(0.75, 1.0, lum0));
        rgb *= g;
        // 2) 全局单调 S 曲线，只对亮度做映射，按比例保持色相
        float lum = max(dot(max(rgb, 0.0), vec3(0.2126, 0.7152, 0.0722)), 0.0);
        if (lum > 1e-5) {
            float x = min(lum, 1.0);
            float mapped = texture(uAutoCurve, vec2(x, 0.5)).r + max(lum - 1.0, 0.0);
            rgb *= mapped / lum;
        } else {
            rgb = vec3(0.0);
        }
    }
    rgb *= SCALE;
    rgb = max(rgb, 0.0);

    // ① 曝光
    rgb *= uExpScale;

    // ② 黑点/阴影曲线（亮度域查 LUT，增益是比值故域无关）
    float Y = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
    rgb *= texture(uShCurve, vec2(clamp(Y / SCALE, 0.0, 1.0), 0.5)).r;

    // 回到 [0,1] 域，收敛（保留原 Reinhard 参数作最终压缩）
    rgb /= SCALE;
    const float a = 2.51, b = 0.03, c = 2.43;
    rgb = rgb * (a * rgb + b) / (rgb * (c * rgb + uToneMapD) + uToneMapE);
    frag = vec4(max(rgb, 0.0), 1.0);
}
""".trimIndent()

    // ===== 色调曲线独立 Pass =====
    private val TONE_CURVE_FS = """
#version 300 es
precision highp float;
uniform highp sampler2D uInputTex;
uniform highp sampler2D uToneCurveLUT;
in vec2 vUV;
out vec4 frag;

void main() {
    vec3 rgb = texture(uInputTex, vUV).rgb;
    float luminance = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
    float mapped = texture(uToneCurveLUT, vec2(luminance, 0.5)).r;
    frag = vec4(rgb * (mapped / max(luminance, 0.001)), 1.0);
}
""".trimIndent()

    // ===== sRGB Gamma 独立 Pass =====
    private val GAMMA_FS = """
#version 300 es
precision highp float;
uniform highp sampler2D uInputTex;
in vec2 vUV;
out vec4 frag;

void main() {
    vec3 rgb = texture(uInputTex, vUV).rgb;
    frag = vec4(mix(12.92 * rgb, 1.055 * pow(rgb, vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), rgb)), 1.0);
}
""".trimIndent()

    // ===== LUT 滤镜 Pass =====
    private val POST_PROCESS_FS = """
#version 300 es
precision highp float;
precision highp sampler3D;
uniform highp sampler2D uInputTex;
uniform highp sampler3D uLutTexture;
uniform float uLutSize;
uniform bool uEnableLut;
uniform float uLutIntensity;
uniform float uSaturation;
in vec2 vUV;
out vec4 frag;

    vec3 applyLUT(vec3 color) {
        vec3 c = clamp(color, 0.0, 1.0);
        vec3 coord = (c * (uLutSize - 1.0) + 0.5) / uLutSize;
        return mix(color, texture(uLutTexture, coord).rgb, uLutIntensity);
    }

void main() {
    vec3 rgb = texture(uInputTex, vUV).rgb;
    if (uEnableLut) rgb = applyLUT(rgb);
    // 显示域饱和度：绕 Rec.709 亮度轴缩放色度，亮度保持不变，避免整体明暗漂移
    float luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
    rgb = clamp(mix(vec3(luma), rgb, uSaturation), 0.0, 1.0);
    frag = vec4(rgb, 1.0);
}
""".trimIndent()

    // ===== LSC 增益（RGB 版本，用于 RCD 拍照路径）=====
    private val LSC_RGB_FS = """
#version 300 es
precision highp float;
uniform highp sampler2D uInputTex;
uniform highp sampler2D uLscGainTex;
uniform vec2 uLscGridSize;
uniform bool uEnableLsc;
in vec2 vUV;
out vec4 frag;

void main() {
    vec3 rgb = texture(uInputTex, vUV).rgb;
    if (uEnableLsc) {
        vec2 tc = vec2(
            (vUV.x * (uLscGridSize.x - 1.0) + 0.5) / uLscGridSize.x,
            (vUV.y * (uLscGridSize.y - 1.0) + 0.5) / uLscGridSize.y
        );
        vec4 gain = texture(uLscGainTex, tc);
        rgb *= vec3(gain.r, gain.g, gain.b);
    }
    frag = vec4(rgb, 1.0);
}
""".trimIndent()

    // ===== Bayer 降采样 Fragment Shader =====
    private val BAYER_DS_FS = """
#version 300 es
precision highp float;
uniform highp sampler2D uRawTex;
uniform int uCfaPattern;
in vec2 vUV;
out vec4 frag;

int ch(int x, int y) {
    if (uCfaPattern == 0) {
        return ((y & 1) == 0) ? (((x & 1) == 0) ? 0 : 1) : (((x & 1) == 0) ? 1 : 2);
    } else if (uCfaPattern == 1) {
        return ((y & 1) == 0) ? (((x & 1) == 0) ? 1 : 0) : (((x & 1) == 0) ? 2 : 1);
    } else if (uCfaPattern == 2) {
        return ((y & 1) == 0) ? (((x & 1) == 0) ? 1 : 2) : (((x & 1) == 0) ? 0 : 1);
    } else {
        return ((y & 1) == 0) ? (((x & 1) == 0) ? 2 : 1) : (((x & 1) == 0) ? 1 : 0);
    }
}

void main() {
    ivec2 inSz = textureSize(uRawTex, 0);
    ivec2 outPos = ivec2(floor(vUV * vec2(inSz) / 2.0));
    int baseX = outPos.x * 2;
    int baseY = outPos.y * 2;
    int targetCh = ch(outPos.x, outPos.y);

    float sum = 0.0;
    int count = 0;
    int c;

    c = ch(baseX, baseY); if (c == targetCh) { sum += texelFetch(uRawTex, ivec2(baseX, baseY), 0).r; count++; }
    c = ch(baseX + 1, baseY); if (c == targetCh) { sum += texelFetch(uRawTex, ivec2(baseX + 1, baseY), 0).r; count++; }
    c = ch(baseX, baseY + 1); if (c == targetCh) { sum += texelFetch(uRawTex, ivec2(baseX, baseY + 1), 0).r; count++; }
    c = ch(baseX + 1, baseY + 1); if (c == targetCh) { sum += texelFetch(uRawTex, ivec2(baseX + 1, baseY + 1), 0).r; count++; }

    float avg = count > 0 ? sum / float(count) : 0.0;
    frag = vec4(avg, 0.0, 0.0, 1.0);
}
""".trimIndent()
}
