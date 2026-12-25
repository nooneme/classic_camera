package com.classic.camera

/** 主界面滑块栏可放置的参数。 */
enum class MainSliderParam(val id: String, val title: String, val shortTitle: String) {
    SHUTTER("shutter", "快门", "快门"),
    ISO("iso", "ISO", "ISO"),
    EXPOSURE("exposure", "曝光补偿", "曝光"),
    SHADOW_LIFT("shadow_lift", "暗部提亮", "暗部"),
    SATURATION("saturation", "饱和度", "饱和度"),
    LUT_INTENSITY("lut_intensity", "滤镜强度", "滤镜"),
    COLOR_TEMP("color_temp", "色温", "色温"),
    COLOR_TINT("color_tint", "色调", "色调"),
    AUTO_UNDEREXPOSE("auto_underexpose", "欠曝校正强度", "欠曝");

    companion object {
        fun fromId(id: String?, fallback: MainSliderParam): MainSliderParam =
            values().firstOrNull { it.id == id } ?: fallback

        val OPTIONS: List<Pair<String, String>> =
            values().map { it.id to it.title }
    }
}
