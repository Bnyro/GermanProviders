package com.bnyro

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDate
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Element

open class KinoKing : MainAPI() {
    override var name: String = "KinoKing"
    override var mainUrl: String = "https://kinoking.cc"
    open val tmdbImageUrl = "https://image.tmdb.org/t/p/w500"
    override val supportedTypes: Set<TvType> = setOf(TvType.TvSeries, TvType.Movie)
    override var lang = "de"
    override val hasMainPage: Boolean = true

    private val linkProviders = arrayOf("huhu", "fp", "aw", "kk")

    private val DURATION_REGEX = Regex("""^(?:(\d)H )?(\d{1,2})M$""")
    private val IMDB_ID_REGEX = Regex("const imdbId = '(.*)';")
    private val TMDB_ID_REGEX = Regex("const TMDB_SERIES_ID = '(.*)';")

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val response = app.get("$mainUrl/index.php").document

        val seriesResults = response.select("#seriesRef > div")
            .map { it.toSearchResponse() }

        val movieResults = response.select("#moviesRef > div")
            .map { it.toSearchResponse() }

        return newHomePageResponse(
            listOf(
                HomePageList("Filme", movieResults),
                HomePageList("Serien", seriesResults)
            ), hasNext = false
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val response = app.get("$mainUrl/index.php?search=$query").document

        return response.select("main div#ajax-grid-container > div")
            .map { it.toSearchResponse() }
    }

    private fun Element.toSearchResponse(): SearchResponse {
        return newMovieSearchResponse(
            name = attr("data-title"),
            url = "$mainUrl/${attr("data-type")}.php?id=${attr("data-id")}"
        ) {
            posterUrl = attr("data-img")
            type = if (attr("data-type") == "series") TvType.TvSeries else TvType.Movie

            select("span")
                .filter { it.text().trim().toIntOrNull() == null }
                // ratings are always floats, ints are the position or the year, so we don't want ints
                .firstNotNullOfOrNull { it.text().trim().toFloatOrNull() }?.let {
                    score = Score.from(it, 10)
                }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val response = app.get(url)
        val id = url.toHttpUrl().queryParameter("id")

        if (url.contains("movie.php")) {
            val doc = response.document.select("main")

            val title = doc.selectFirst("h1")?.text() ?: return null
            val plot = doc.select("> div:last-child > p").text()
            val poster = doc.selectFirst("> div:nth-child(2) img")?.attr("src")
            val year = doc.select("p")
                .mapNotNull { it.text().trim().toIntOrNull() }
                .firstOrNull { it > 1900 }
            val duration =
                doc.select("div > p").firstNotNullOfOrNull { DURATION_REGEX.find(it.text()) }?.let {
                    runCatching {
                        val hours = if (it.groupValues.size == 3) it.groupValues[1].toInt() else 0
                        val minutes = it.groupValues.last().toInt()
                        hours * 60 + minutes
                    }.getOrNull()
                }
            val serversString = response.text.substringAfter("const SERVERS = ").substringBefore(";\n")
            val links = AppUtils.parseJson<Servers>(serversString)
                .flatMap { it.mirrors }

            return newMovieLoadResponse(
                title,
                url,
                type = TvType.Movie,
                data = links
            ) {
                this.plot = plot
                this.posterUrl = poster
                this.year = year
                this.duration = duration
                addTMDbId(id)
            }
        } else {
            val metaInfo = response.document.select("section.bento-card")
            val title = metaInfo.select("h2").text()
            val plot = metaInfo.select("p").text()
            val poster = metaInfo.selectFirst("img")?.attr("src")

            val year = metaInfo.select("span")
                .mapNotNull { it.text().trim().toIntOrNull() }
                .firstOrNull { it > 1900 }

            val script = response.document.select("script").last()!!.data()
            val allEpisodesData = script.substringAfter("const allEpisodesData = ")
                .substringBefore("\n")
                .substringBeforeLast(";")
                .let { AppUtils.parseJson<KinoEpisodeList>(it) }

            val imdbId = IMDB_ID_REGEX.find(response.text)?.groupValues?.getOrNull(1)
            val tmdbId = TMDB_ID_REGEX.find(response.text)?.groupValues?.getOrNull(1)

            val episodes = allEpisodesData.map { episode ->
                // only contains the first link since the recent website update
                // val links = episode.videoLinks.orEmpty().split(",").map { it.fixUrl() }

                val episodeNumber = episode.episodeNumber.toInt()
                val seasonNumber = episode.seasonNumber.toInt()
                newEpisode("$mainUrl/series.php?imdb=$imdbId&tmdb=$tmdbId&title=$title&s=$seasonNumber&e=$episodeNumber") {
                    name = episode.name
                    description = episode.overview
                    this.episode = episodeNumber
                    this.season = seasonNumber
                    this.posterUrl = episode.stillPath?.fixUrl()?.let { "$tmdbImageUrl${it}" }
                    this.runTime = episode.runtime.toInt()
                    this.score = Score.from(episode.voteAverage?.toFloatOrNull(), 10)
                    this.addDate(episode.airDate)
                }
            }

            return newTvSeriesLoadResponse(
                name = title,
                url = url,
                type = TvType.TvSeries,
                episodes = episodes
            ) {
                this.plot = plot
                this.posterUrl = poster
                this.year = year
                addTMDbId(tmdbId)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // movies: we get a list of links from the load response
        // series: we have to load them via an extra JSON request first
        val links = AppUtils.tryParseJson<Links>(data) ?: run {
            linkProviders.toList().amap { provider ->
                val url = "$data&ajax_${provider}_links=1"
                val links = runCatching {
                    app.get(url).let { AppUtils.parseJson<LinksResponse>(it.text) }
                }.getOrNull()

                links.orEmpty().flatMap { it.urls }
            }
        }.flatten().map { it.fixUrl() }

        links.amap { link ->
            loadExtractor(link, subtitleCallback, callback)
        }

        return links.isNotEmpty()
    }

    private fun String.fixUrl() = this.replace("\\/", "/")

    typealias Links = List<String>

    typealias Servers = List<Server>
    data class Server(
        val name: String,
        val mirrors: List<String>
    )

    typealias KinoEpisodeList = List<KinoEpisode>
    data class KinoEpisode(
        val id: Any,
        @JsonProperty("series_id")
        val seriesId: Long,
        @JsonProperty("tmdb_series_id")
        val tmdbSeriesId: Long?,
        @JsonProperty("season_number")
        val seasonNumber: Long,
        @JsonProperty("episode_number")
        val episodeNumber: Long,
        val name: String,
        val overview: String?,
        @JsonProperty("air_date")
        val airDate: String?,
        @JsonProperty("still_path")
        val stillPath: String?,
        @JsonProperty("vote_average")
        val voteAverage: String?,
        val runtime: Long,
        @JsonProperty("video_links")
        val videoLinks: String?,
        @JsonProperty("link_count")
        val linkCount: Long,
    )

    typealias LinksResponse = List<LinkGroup>
    data class LinkGroup(val host: String, val urls: List<String>)
}
