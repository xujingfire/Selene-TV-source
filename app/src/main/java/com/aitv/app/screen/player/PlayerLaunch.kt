package com.aitv.app.screen.player

import com.aitv.app.model.SearchResult
import com.aitv.app.screen.detail.HeroInfo
import com.aitv.app.screen.detail.sourceKey

/**
 * 播放页入口。与 [com.aitv.app.screen.DetailEntry] 一样是内存覆盖层参数，
 * 直接携带详情页已解析好的对象。
 */
data class PlayerLaunch(
    /** 作品标题（用于顶部标题条与详情面板回退）。 */
    val title: String,
    /** 详情面板要展示的统一视图模型，可为空（回退到 title）。 */
    val heroInfo: HeroInfo?,
    /** 全部可用播放源（用于「换源」托盘）。 */
    val sources: List<SearchResult>,
    /** 当前选中源 key（"source+id"）。 */
    val selectedSourceKey: String,
    /** 起播集索引（0 基）。 */
    val episodeIndex: Int,
    /** 续看起播位置（毫秒）。 */
    val startPositionMs: Long = 0L,
    /** 历史时长（毫秒），后端时长就绪前使用。 */
    val durationMs: Long = 45 * 60 * 1000L,
    /** TMDB 媒体引用（用于片头/片尾跳过等需要 TMDB ID 的功能）。可为空（未配 key 或解析失败）。 */
    val tmdbRef: com.aitv.app.model.TmdbMediaRef? = null,
    /** 由其他源续看时，startPositionMs 已是净进度，播放时不再扣一次广告时长。 */
    val fromAnotherSource: Boolean = false,
) {
    val selectedSource: SearchResult?
        get() = sources.firstOrNull { sourceKey(it) == selectedSourceKey }
}
