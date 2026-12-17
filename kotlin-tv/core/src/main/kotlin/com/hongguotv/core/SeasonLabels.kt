// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

private const val SEASON_LABEL_DELIMITERS = "：:·・-—_（）()《》〈〉【】[]"

private fun trimSeasonLabel(value: String): String = value.trim {
    it.isWhitespace() || it in SEASON_LABEL_DELIMITERS
}

/** 季号单独展示时，只取显式季号前的剧名。 */
fun seriesTitleWithoutSeason(raw: String): String {
    val title = seriesTitle(raw)
    val season = SeasonPattern.find(title) ?: return title
    return trimSeasonLabel(title.substring(0, season.range.first)).ifEmpty { title }
}

/** 季标签优先采用已知季号；缺少季号的后续条目才从剧名中提取独立季名。 */
fun seasonLabels(items: Collection<Series>): Map<String, String> {
    val firstSeasonId = SeasonSnapshot.ordered(items).firstOrNull()?.id
    val titles = items.associate { it.id to trimSeasonLabel(seriesTitle(it.title)) }
    val bases = titles.values.mapNotNull { title ->
        SeasonPattern.find(title)?.let { trimSeasonLabel(title.substring(0, it.range.first)) }
            ?.takeIf { it.isNotEmpty() }
    }.distinct()
    val numberedBase = trimSeasonLabel(bases.reduceOrNull { prefix, title ->
        prefix.commonPrefixWith(title)
    }.orEmpty())
    val commonBase = trimSeasonLabel(titles.values.reduceOrNull { prefix, title ->
        prefix.commonPrefixWith(title)
    }.orEmpty())

    return items.associate { series ->
        val title = titles.getValue(series.id)
        val number = seriesSeasonNumber(series)
        val numberedLabel = "第${if (number == Int.MAX_VALUE) 1 else number}季"
        val base = bases.filter { title.startsWith(it) }.maxByOrNull { it.length }
            ?: numberedBase.takeIf { it.isNotEmpty() }
            ?: commonBase.takeIf { it.isNotEmpty() }
        val name = base?.let { trimSeasonLabel(title.removePrefix(it)) }.orEmpty()
        val label = when {
            // 季号统一由剧名或接口补齐；未标季号的首季只显示季号，避免把副标题误当季名。
            number != Int.MAX_VALUE || series.id == firstSeasonId -> numberedLabel
            base != null && title.startsWith(base) -> name.ifEmpty { numberedLabel }
            // 没有剧名前缀的条目已是独立季名；带分隔符时只保留最后的季名。
            base != null -> trimSeasonLabel(title.substringAfterLast('：').substringAfterLast(':'))
            else -> trimSeasonLabel(title.substringAfterLast('：').substringAfterLast(':'))
        }
        // 剧名去掉公共前缀后可能只剩「！」等标点，此时按季号显示，不能当成独立季名。
        series.id to (label.takeIf { it.any { char -> char.isLetterOrDigit() } } ?: numberedLabel)
    }
}
