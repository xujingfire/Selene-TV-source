package com.aitv.app.screen.detail

import com.aitv.app.model.BangumiDetails
import com.aitv.app.model.DoubanMovieDetails
import com.aitv.app.model.PlayHistory
import com.aitv.app.model.PlayRecord
import com.aitv.app.model.SearchResult
import com.aitv.app.model.SourceSpeed
import com.aitv.app.model.TmdbArt
import com.aitv.app.screen.DetailEntry
import com.aitv.app.service.SearchProgress
import com.aitv.app.service.SpeedTestService

/**
 * 详情页 UI 状态。单 Composable 内 mutableStateOf 持有。
 */
data class DetailUiState(
    val entry: DetailEntry,
    val details: DoubanMovieDetails? = null,
    val bangumiDetails: BangumiDetails? = null,
    val detailsLoading: Boolean = true,
    val detailsError: String? = null,
    val sources: List<SearchResult> = emptyList(),
    val sourcesProgress: SearchProgress? = null,
    val sourcesComplete: Boolean = false,
    val selectedSourceKey: String? = null,
    // 用户手选或主动测速后，后到的搜索结果不能抢走选择。
    val sourcePicked: Boolean = false,
    val playRecords: Map<String, PlayRecord> = emptyMap(),
    val favoriteKeys: Set<String> = emptySet(),
    val episodePickerVisible: Boolean = false,
    // TMDB 剧照/ logo（仅 hero 渲染）。非空且含 backdrop 时切到 Apple TV 式布局。
    val tmdbArt: TmdbArt? = null,
    // TMDB 媒体引用（mediaType/tmdbId/season/imdbId）。用于片头/片尾跳过等功能。
    val tmdbRef: com.aitv.app.model.TmdbMediaRef? = null,
    // 测速期间禁止选源，全部完成后自动选中速度最快的源。
    val speedResults: Map<String, SourceSpeed> = emptyMap(),
    val speedTesting: Boolean = false,
) {
    // 搜索结束或补入新源时 sources 会被重建，始终用当前测速结果派生显示顺序。
    val rankedSources by lazy { SpeedTestService.rankedSources(sources, speedResults) }

    internal fun finishSpeedTest(results: Map<String, SourceSpeed>): DetailUiState {
        val finished = copy(speedResults = results, speedTesting = false)
        val fastest = finished.rankedSources.firstOrNull()?.let(::sourceKey) ?: return finished
        if (results[fastest]?.hasMeasuredSpeed != true) return finished
        return finished.copy(selectedSourceKey = fastest, sourcePicked = true)
    }

    val selectedSource: SearchResult?
        get() = sources.firstOrNull { "${it.source}+${it.id}" == selectedSourceKey }

    private val history by lazy { PlayHistory.Index(playRecords) }

    private fun resumable(source: SearchResult): PlayRecord? =
        history.find(source)?.takeIf { it.index in 1..source.episodes.size }

    val selectedPlayRecord: PlayRecord?
        get() = selectedSource?.let(::resumable)

    /** 首批搜索结果、历史记录、后续源到达顺序不固定，优先选最近实际播放过的源。 */
    fun preferredSourceKey(): String? {
        if (sourcePicked && selectedSource != null) return selectedSourceKey
        val available = sources.filter { it.episodes.isNotEmpty() }
        val original = (entry as? DetailEntry.History)?.let { item ->
            available.firstOrNull { it.source == item.source && it.id == item.id }
        }
        // 同名的不同作品可能出现在同一组搜索结果里，先找用户点开的那条记录。
        val saved = original?.let(::resumable) ?: available.mapNotNull(::resumable).maxByOrNull { it.saveTime }
        if (saved != null) {
            // 上次播放的源下架或缺集时，找一个确实有这一集的同片源。
            val target = available.firstOrNull { sourceKey(it) == saved.sourceKey && resumable(it) == saved }
                ?: available.firstOrNull { resumable(it) == saved }
            if (target != null) return sourceKey(target)
        }
        return (original ?: selectedSource ?: available.firstOrNull() ?: sources.firstOrNull())?.let(::sourceKey)
    }

    val isSelectedFavorite: Boolean
        get() = selectedSourceKey != null && selectedSourceKey in favoriteKeys

    /**
     * Hero 信息优先级（需求 5）：
     * - Douban 入口 → 豆瓣详情
     * - Bangumi 入口 → bangumi 详情
     * - History / SearchAggregate → 若已拉到 tier2 豆瓣详情(details)则用之，否则用选中源自身信息
     */
    val heroInfo: HeroInfo?
        get() {
            val base = when (entry) {
                is DetailEntry.Douban -> details?.toHeroInfo()
                is DetailEntry.Bangumi -> bangumiDetails?.toHeroInfo()
                is DetailEntry.History,
                is DetailEntry.SearchAggregate -> details?.toHeroInfo() ?: selectedSource?.toHeroInfo()
            }
            // 注入 TMDB 剧照/ logo，其余字段保持豆瓣/bangumi 数据不变
            return base?.copy(backdrop = tmdbArt?.backdropUrl, logo = tmdbArt?.logoUrl)
        }

    /** 是否使用 Apple TV 式新 hero：拿到 TMDB 剧照即启用，否则旧布局。 */
    val useHeroV2: Boolean
        get() = tmdbArt?.backdropUrl != null
}

fun sourceKey(result: SearchResult): String = "${result.source}+${result.id}"
