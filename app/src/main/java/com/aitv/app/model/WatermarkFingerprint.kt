package com.aitv.app.model

import kotlinx.serialization.Serializable

/**
 * 本地视觉指纹水印库条目（dHash + 归一化文本区坐标 + 来源元数据）。
 */
@Serializable
data class WatermarkFingerprint(
    val hash: Long,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val sampleText: String = "",
    val source: String = "ocr",
    val createdAt: Long = 0L,
)
