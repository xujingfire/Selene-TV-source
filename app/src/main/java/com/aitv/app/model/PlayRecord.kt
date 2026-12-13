package com.aitv.app.model

import kotlinx.serialization.Serializable

/**
 * 播放记录数据模型
 */
@Serializable
data class PlayRecord(
    val id: String,
    val source: String,
    val title: String,
    val sourceName: String,
    val year: String,
    val cover: String,
    val index: Int,
    val totalEpisodes: Int,
    val playTime: Long,
    val totalTime: Long,
    val saveTime: Long,
    val searchTitle: String,
    /** 仅用于区分同名作品，不改变从历史卡片进入详情时携带的源。 */
    val doubanId: Long? = null,
    /** 去掉已识别广告的进度（秒）。同源继续使用原片 playTime。 */
    val contentTime: Long? = null,
) {
    val sourceKey: String get() = "$source+$id"

    /**
     * 将播放记录转换为 VideoInfo
     */
    fun toVideoInfo(): VideoInfo {
        return VideoInfo(
            id = id,
            source = source,
            title = title,
            sourceName = sourceName,
            year = year,
            cover = cover,
            index = index,
            totalEpisodes = totalEpisodes,
            playTime = playTime,
            totalTime = totalTime,
            saveTime = saveTime,
            searchTitle = searchTitle,
        )
    }
}
