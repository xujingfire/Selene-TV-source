package com.aitv.app.data.server

import com.aitv.app.data.SourcesRepository
import com.aitv.app.model.LiveSource
import com.aitv.app.model.SearchResource
import com.aitv.app.service.ApiService

/**
 * 服务端模式的源仓库实现：直接委托 ApiService（保持 1:1 行为）。
 */
object ServerSourcesRepository : SourcesRepository {
    override fun getSearchResources(): List<SearchResource> = ApiService.getSearchResources()
    override fun getLiveSources(): List<LiveSource> = ApiService.getLiveSources()
}
