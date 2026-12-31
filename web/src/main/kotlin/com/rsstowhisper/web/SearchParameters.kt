package com.rsstowhisper.web

import com.rsstowhisper.web.models.SearchFilters
import com.rsstowhisper.web.models.SortOrder
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.QueryParam

/** The query parameters `/search` and `/api/search` share. They are `var` because Quarkus sets them from the request. */
class SearchParameters(
    @field:QueryParam("q") @field:DefaultValue("") var query: String = "",
    @field:QueryParam("duration") var durations: List<String> = emptyList(),
    @field:QueryParam("podcast") var podcasts: List<String> = emptyList(),
    @field:QueryParam("collection") var collections: List<String> = emptyList(),
    @field:QueryParam("tag") var tags: List<String> = emptyList(),
    @field:QueryParam("episodeType") var episodeTypes: List<String> = emptyList(),
    @field:QueryParam("year") var years: List<String> = emptyList(),
    @field:QueryParam("sort") @field:DefaultValue("relevance") var sort: String = "relevance",
    @field:QueryParam("page") @field:DefaultValue("1") var page: Int = 1,
) {
    fun toFilters(): SearchFilters =
        SearchFilters(
            query = query.trim(),
            durations = durations.toSet(),
            podcasts = podcasts.toSet(),
            collections = collections.toSet(),
            tags = tags.toSet(),
            episodeTypes = episodeTypes.toSet(),
            years = years.toSet(),
            sort = SortOrder.parse(sort),
            page = page.coerceAtLeast(1),
        )
}
