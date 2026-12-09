package org.moontechlab.selenetv.data

import org.moontechlab.selenetv.data.local.LocalSourcesRepository
import org.moontechlab.selenetv.data.local.LocalUserDataRepository

/**
 * 仓库工厂：纯单机模式下固定路由到本地存储实现。
 */
object Repositories {
    fun userData(): UserDataRepository = LocalUserDataRepository

    fun sources(): SourcesRepository = LocalSourcesRepository
}
