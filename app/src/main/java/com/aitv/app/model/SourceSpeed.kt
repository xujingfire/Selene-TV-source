package com.aitv.app.model

/**
 * 单个播放源的测速状态。
 * - TESTING：测速进行中（卡片显示占位、整体变暗）
 * - DONE：测速成功，[SourceSpeed] 携带分辨率与下载速度
 * - FAILED：拉流失败 / 超时
 */
enum class SpeedTestState { TESTING, DONE, FAILED }

/**
 * 播放源纯净度判定结果。
 * - UNKNOWN：未检测（或老数据/测速中/失败）
 * - CLEAN：未发现广告特征与固定水印
 * - SUSPECTED_AD：疑似含静态水印或轻度广告特征
 * - HAS_AD：明确检测到中插切片广告或 AI 确认含广告
 */
enum class SourcePurity { UNKNOWN, CLEAN, SUSPECTED_AD, HAS_AD }

/**
 * 一个播放源的测速结果。仅内存持有，不参与序列化。
 *
 * 按实际下载速度排序，速度相同再比较分辨率，纯净度仅供展示。
 * 不含延迟：对视频流（缓冲后顺序播放）而言 RTT 几乎不影响观感，故测速不测延迟。
 */
data class SourceSpeed(
    val state: SpeedTestState,
    /** 分辨率宽度（px），未知为 0。 */
    val widthPx: Int = 0,
    /** 下载速度（KB/s），未知/失败为 0。 */
    val speedKbps: Double = 0.0,
    /** 展示用分辨率档位，如 "1080p"；未知为空串。 */
    val quality: String = "",
    /** 展示用速度，如 "2.1MB/s"；失败为空串。 */
    val speedLabel: String = "",
    /** 纯净度评级。 */
    val purity: SourcePurity = SourcePurity.UNKNOWN,
    /** 检测到的疑似/确认广告切片数。 */
    val adSegmentCount: Int = 0,
    /** 纯净度判定原因简述（供调试与设置参考）。 */
    val purityReason: String = "",
) {
    // 清单解析成功时，分片也可能一个字节都没下载到。
    val hasMeasuredSpeed: Boolean
        get() = state == SpeedTestState.DONE && speedKbps.isFinite() && speedKbps > 0
}
