package com.aitv.app.model

/**
 * 一部作品只保留最近一次有效观看。存储键仍是最近播放的源和影片 ID，
 * 便于旧版记录、历史卡片和详情页按原地址找回该源。
 */
internal object PlayHistory {
    // 与搜索聚合一致，保留标题里的季数、年份和单集/多集区别，连载更新不改变身份。
    private data class Work(val title: String, val series: Boolean)

    private fun work(title: String, episodes: Int) = Work(normalizeTitleForMatch(title), episodes > 1)
    private fun knownYear(value: String) = value.trim().takeUnless {
        it.isEmpty() || it.equals("unknown", ignoreCase = true) || it == "0"
    }

    private val PlayRecord.work get() = work(title, totalEpisodes)
    private val PlayRecord.validId get() = doubanId?.takeIf { it > 0 }
    private val byRecency = compareBy<PlayRecord> { it.playTime > 0 }.thenBy { it.saveTime }

    fun update(records: Map<String, PlayRecord>, record: PlayRecord): Map<String, PlayRecord> {
        val old = records[record.sourceKey]
        if (record.playTime <= 0 || (old != null && old.saveTime > record.saveTime)) return compact(records.values)
        // 片源本身缺少 ID 时，后续定时保存仍要保留从上一个源带过来的作品信息。
        val next = if (old != null && old.work == record.work &&
            (old.validId == null || record.validId == null || old.validId == record.validId) &&
            (knownYear(record.year) == null || knownYear(old.year) == null || old.year == record.year)
        ) {
            record.copy(doubanId = record.validId ?: old.validId, year = knownYear(record.year) ?: old.year)
        } else record
        // 新源写入与旧源替换合成一次存储操作。同毫秒内以最后提交的记录为准。
        return compact(listOf(next) + records.values.filterNot { it.sourceKey == next.sourceKey })
    }

    fun compact(records: Collection<PlayRecord>): Map<String, PlayRecord> = buildMap {
        for ((work, group) in records.groupBy { it.work }) {
            if (group.size == 1 || work.title.isBlank()) {
                group.forEach { put(it.sourceKey, it) }
                continue
            }
            // 缺年只接受相同且有效的豆瓣 ID 补足年份，不让它连接两部不同年份的翻拍片。
            val yearsById = group.filter { it.validId != null }.groupBy { it.validId }
                .mapValues { (_, copies) -> copies.mapNotNull { knownYear(it.year) }.distinct().singleOrNull() }
            for ((year, sameYear) in group.groupBy { knownYear(it.year) ?: yearsById[it.validId] }) {
                // 同名同年仍可能是不同影片。缺少 ID 的旧记录不能把两个已知作品串在一起。
                val ids = sameYear.mapNotNull { it.validId }.distinct()
                val partitions = if (ids.size > 1) sameYear.groupBy { it.validId }.values else listOf(sameYear)
                for (versions in partitions) {
                    val latest = versions.maxWith(byRecency)
                    put(latest.sourceKey, latest.copy(year = year ?: latest.year, doubanId = latest.validId ?: ids.singleOrNull()))
                }
            }
        }
    }

    /** 收藏和详情批量查找时，按需建立一次索引，避免给每个源重扫全部历史。 */
    class Index(private val records: Map<String, PlayRecord>) {
        private val byWork by lazy { records.values.groupBy { it.work } }

        fun find(source: SearchResult): PlayRecord? = find(
            "${source.source}+${source.id}", work(source.title, source.episodes.size),
            knownYear(source.year), source.doubanId?.takeIf { it > 0 },
        )

        fun find(favorite: FavoriteItem): PlayRecord? = find(
            "${favorite.source}+${favorite.id}", work(favorite.title, favorite.totalEpisodes),
            knownYear(favorite.year), null,
        )

        private fun find(key: String, target: Work, year: String?, id: Long?): PlayRecord? {
            val exact = records[key]
            if (exact != null && (id == null || exact.validId == null || exact.validId == id)) return exact
            if (target.title.isBlank()) return null
            val matches = byWork[target]?.filter {
                val savedYear = knownYear(it.year)
                savedYear == year || (id != null && id == it.validId && (savedYear == null || year == null))
            } ?: return null
            if (matches.size > 1) return matches.singleOrNull { it.validId == id }
            return matches.singleOrNull()?.takeIf { id == null || it.validId == null || it.validId == id }
        }
    }
}
