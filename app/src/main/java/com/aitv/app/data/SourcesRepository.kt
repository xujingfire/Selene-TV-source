package com.aitv.app.data

import com.aitv.app.model.LiveSource
import com.aitv.app.model.SearchResource

/**
 * 源仓库：搜索源 / 直播源。
 */
interface SourcesRepository {
    fun getSearchResources(): List<SearchResource>
    fun getLiveSources(): List<LiveSource>
}
