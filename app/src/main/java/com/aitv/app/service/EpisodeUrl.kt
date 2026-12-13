package com.aitv.app.service

import java.net.URI
import java.net.URISyntaxException

/**
 * 魔都的这个播放页只把 url 参数交给网页播放器。只识别这个页面和对应的直链主机，
 * 不拆通用的 ?url= 代理。直接传入的内层地址可能已带签名，只有整条地址被编码才解码一次。
 */
internal fun resolveEpisodeUrl(raw: String): String {
    if (!raw.contains("modujiexi66.com", ignoreCase = true)) return raw
    try {
        val page = URI(raw)
        // 比较完整 authority，拒绝账号、显式端口、相似域名。
        if (!page.scheme.equals("https", true) ||
            !(page.rawAuthority.equals("www.modujiexi66.com", true) ||
                page.rawAuthority.equals("modujiexi66.com", true)) ||
            page.rawPath != "/" || page.rawFragment != null
        ) return raw
        val query = page.rawQuery ?: return raw
        if (!query.startsWith("url=") || '&' in query) return raw
        val value = query.substring(4)
        // URI.query 只解一层百分号编码，保留签名中的加号。
        val target = if (value.startsWith("https://", true)) value else page.query.substring(4)
        val playlist = URI(target)
        if (!playlist.scheme.equals("https", true) ||
            !playlist.rawAuthority.equals("play.modujx17.com", true) ||
            playlist.rawFragment != null || !playlist.rawPath.endsWith(".m3u8", ignoreCase = true)
        ) return raw
        return target
    } catch (_: URISyntaxException) {
        return raw
    }
}
