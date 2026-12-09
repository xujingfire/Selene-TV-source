package org.moontechlab.selenetv.model

import kotlinx.serialization.Serializable

/**
 * 订阅条目的本地持久化模型。
 * 放在 model 包下以命中 proguard-rules.pro 的 kotlinx.serialization 保留规则。
 */
@Serializable
data class SubscriptionItem(
    val id: String,
    val name: String = "",
    val url: String,
    val enabled: Boolean = true,
    val searchResources: List<SearchResource> = emptyList(),
    val liveSources: List<LiveSource> = emptyList(),
    val updatedAt: Long = 0L,
    val lastError: String? = null,
)
