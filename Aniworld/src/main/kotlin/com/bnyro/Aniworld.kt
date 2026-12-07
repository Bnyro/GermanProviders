package com.bnyro

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.runBlocking
import org.jsoup.nodes.Element

open class Aniworld : MainAPI() {
    override var mainUrl = "https://aniworld.to"
    override var name = "Aniworld"
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    override val hasMainPage = true
    override var lang = "de"

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val document = app.get(mainUrl).document

        val homePageLists = document.select("ul.v2-shelf__track:has(a.v2-poster)").mapNotNull { shelf ->
            val header = shelf.attr("aria-label").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val items = shelf.select("a.v2-poster").mapNotNull { it.toSearchResult() }
            HomePageList(header, items).takeIf { items.isNotEmpty() }
        }

        return newHomePageResponse(homePageLists, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val resp = app.get(
            "$mainUrl/api/search/suggest",
            params = mapOf("term" to query),
            referer = "$mainUrl/",
            headers = mapOf(
                "x-requested-with" to "XMLHttpRequest",
                "accept" to "application/json"
            )
        )

        return resp.parsed<SuggestResp>().shows.orEmpty().mapNotNull { show ->
            val href = fixUrlNull(show.url)?.let { toLegacyIdUrl(it) } ?: return@mapNotNull null
            val title = show.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val poster = show.poster?.takeIf { it.isNotBlank() }?.let {
                if (it.startsWith("http") || it.startsWith("/")) fixUrlNull(it)
                else "$mainUrl/media/images/channel/mobile/$it?format=jpg"
            }

            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
            }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document

        val title = document.selectFirst("h1.series-hero__title")?.text()?.trim() ?: return null
        val poster = fixUrlNull(
            document.selectFirst("div.series-hero__poster img")
                ?.let { it.attr("data-src").ifBlank { it.attr("src") } }
        )
        val tags = document.select("div.series-hero__genres a.series-genre-tag")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
        val year = document.selectFirst("p.series-hero__meta a[href^=/jahr/]")
            ?.text()?.trim()?.toIntOrNull()
        val description = document.selectFirst("span[data-desc-body]")?.text()?.trim()
        val actors = document.select("li.series-group:contains(Besetzung:) a")
            .map { it.text().trim() }

        val onclickRegex = Regex("""window\.location=['"]([^'"]+)['"]""")

        val episodes = document.selectFirst("#season-nav")?.select("a[href]").orEmpty().mapNotNull { seasonLink ->
            val seasonHref = seasonLink.attr("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val seasonNumber = seasonLink.attr("data-season-pill").toIntOrNull()
                ?: seasonLink.text().trim().toIntOrNull()

            val seasonDocument = if (seasonLink.hasClass("is-current")) {
                document
            } else {
                app.get(fixUrl(seasonHref)).document
            }

            seasonDocument.select("table.episode-table tbody tr.episode-row:not(.upcoming)").mapNotNull { eps ->
                val epPath = onclickRegex.find(eps.attr("onclick"))?.groupValues?.getOrNull(1)
                    ?: return@mapNotNull null

                newEpisode(fixUrl(epPath)) {
                    this.episode = eps.selectFirst("th.episode-number-cell")
                        ?.text()?.trim()?.toIntOrNull()
                    this.name = eps.selectFirst(".episode-title-ger")?.text()?.trim()
                        ?.takeIf { it.isNotBlank() }
                        ?: eps.selectFirst(".episode-title-eng")?.text()?.trim()
                    this.season = seasonNumber
                }
            }
        }.flatten()

        return newTvSeriesLoadResponse(
            title,
            toLegacyIdUrl(url),
            TvType.TvSeries,
            episodes
        ) {
            this.name = title
            this.posterUrl = poster
            this.year = year
            this.plot = description
            this.tags = tags
            addActors(actors)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val response = app.get(data)
        val document = response.document
        val cookies = response.cookies

        document.select("#episode-links button.link-box[data-play-url]").map {
            Triple(
                it.attr("data-play-url"),
                it.attr("data-provider-name").ifBlank { it.text().trim() },
                it.attr("data-language-label")
            )
        }.amap { (playUrl, provider, langLabel) ->
            val redirectResp = app.get(
                fixUrl(playUrl),
                referer = data,
                cookies = cookies,
                allowRedirects = false
            )
            val rawRedirect = redirectResp.headers["location"]?.takeIf { it.isNotBlank() }
                ?: redirectResp.document.selectFirst("a[href]")?.attr("href")?.takeIf { it.isNotBlank() }
                ?: redirectResp.url
            val redirectUrl = fixUrl(rawRedirect)
            val name = if (langLabel.isNotBlank()) "$provider [$langLabel]" else provider

            loadExtractor(redirectUrl, data, subtitleCallback) { link ->
                val linkWithFixedName = runBlocking {
                    newExtractorLink(
                        source = name,
                        name = name,
                        url = link.url
                    ) {
                        referer = link.referer
                        quality = link.quality
                        type = link.type
                        headers = link.headers
                        extractorData = link.extractorData
                    }
                }
                callback.invoke(linkWithFixedName)
            }
        }

        return true
    }

    private fun Element.toSearchResult(): TvSeriesSearchResponse? {
        val href = fixUrlNull(this.attr("href"))?.let { toLegacyIdUrl(it) } ?: return null
        val titleEl = this.selectFirst(".v2-poster__title")
        val title = titleEl?.attr("title")?.takeIf { it.isNotBlank() }
            ?: titleEl?.text()?.trim()
            ?: return null
        val posterUrl = fixUrlNull(
            this.selectFirst("img")?.let { it.attr("data-src").ifBlank { it.attr("src") } }
        )

        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
            this.posterUrl = posterUrl
        }
    }

    private fun toLegacyIdUrl(url: String): String =
        if (url.contains("/anime/") && !url.contains("/anime/stream/")) {
            url.replaceFirst("/anime/", "/anime/stream/")
        } else {
            url
        }

    private data class SuggestResp(
        @JsonProperty("shows") val shows: List<SuggestShow>? = null
    )

    private data class SuggestShow(
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("poster") val poster: String? = null
    )
}
