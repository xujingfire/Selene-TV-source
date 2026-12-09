package com.aitv.app.data.local

import com.aitv.app.data.SourcesRepository
import com.aitv.app.model.LiveSource
import com.aitv.app.model.SearchResource

object LocalSourcesRepository : SourcesRepository {
    override fun getSearchResources(): List<SearchResource> = LocalStore.getSearchSources()
    override fun getLiveSources(): List<LiveSource> = LocalStore.getLiveSources()
}
