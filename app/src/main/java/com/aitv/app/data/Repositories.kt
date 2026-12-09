package com.aitv.app.data

import com.aitv.app.data.local.LocalSourcesRepository
import com.aitv.app.data.local.LocalUserDataRepository

/**
 * 仓库工厂：纯单机模式下固定路由到本地存储实现。
 */
object Repositories {
    fun userData(): UserDataRepository = LocalUserDataRepository

    fun sources(): SourcesRepository = LocalSourcesRepository
}
