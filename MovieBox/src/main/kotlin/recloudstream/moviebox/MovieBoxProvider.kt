package recloudstream.moviebox

import android.net.Uri
import android.util.Base64
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDate
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.Requests
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * MovieBox (moviebox.ph): a large movie/series catalogue behind the mobile BFF.
 *
 * Every audio language is a separate subject, so the same title can come back
 * once per dub ("Avatar: The Last Airbender [Hindi] S1-S2" next to the plain
 * entry). Search/browse cards are merged by title, release year and season
 * count, the card title lists every audio language (the details response holds
 * the dubs that never get their own card), and the entry page uses the clean
 * title again.
 *
 * Playback: play-info returns the streams for one audio subject, so all dub
 * subject ids are queried and the resulting links are grouped per language,
 * each block running 1080P down to 480P. Hindi heads the language order because
 * CloudStream .cs3 plugins have no per-provider settings screen to configure it.
 */
class MovieBoxProvider : MainAPI() {

    override var mainUrl = "https://moviebox.ph"
    override var name = "MovieBox"

    // The catalogue is mostly Indian/Hollywood content, and CloudStream needs a
    // concrete language for the flag.
    override var lang = "hi"

    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes =
        setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AnimeMovie)

    private val app = Requests(defaultHeaders = mapOf("User-Agent" to BROWSER_UA))

    override val mainPage get() = mainPageOf(
        *orderedSections()
            .filter { it.first !in hiddenSections }
            .map { it.second to it.first }
            .toTypedArray(),
    )

    // ============================== Home page ==============================

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val source = request.data
        val json = (if (source.contains("|")) {
            // Type section such as "1|2;country=India": filter the list API.
            val parts = source.substringBefore(";").split("|")
            val options = source.substringAfter(";", "")
                .split(";")
                .mapNotNull { entry ->
                    val key = entry.substringBefore("=", "")
                    val value = entry.substringAfter("=", "")
                    if (key.isBlank() || value.isBlank()) null else key to value
                }
                .toMap()
            val body = JSONObject().apply {
                put("page", page)
                put("perPage", 20)
                put("keyword", "")
                put("sort", options["sort"] ?: "ForYou")
                put("channelId", parts.getOrNull(1) ?: "1")
                put("classify", options["classify"] ?: "All")
                put("genre", options["genre"] ?: "All")
                put("year", options["year"] ?: "All")
                put("country", options["country"] ?: "All")
            }.toString()
            apiJson(LIST_PATH, isPost = true, body = body)?.first
        } else if (source.startsWith("tab:")) {
            // Ranking section: "tab:<tabId>:<categoryType>". tabId picks the
            // content type (0 movies, 5 series, 8 anime); an unknown
            // categoryType silently falls back to Cinema.
            val parts = source.split(":")
            val tabId = parts.getOrNull(1) ?: "0"
            val categoryType = parts.getOrNull(2) ?: "0"
            apiJson(
                "/wefeed-mobile-bff/tab/ranking-list?tabId=$tabId&categoryType=$categoryType" +
                    "&page=$page&perPage=20",
            )?.first
        } else {
            apiJson(
                "/wefeed-mobile-bff/tab/ranking-list?tabId=0&categoryType=$source" +
                    "&page=$page&perPage=20",
            )?.first
        }) ?: return null
        val data = json.optJSONObject("data") ?: return null
        val (items, hasMore) = parseList(data, withDubs = false)
        return newHomePageResponse(request.name, items, hasMore)
    }

    // ============================== Search ==============================

    override suspend fun quickSearch(query: String): List<SearchResponse>? =
        search(query, 1)?.items

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        if (query.isBlank()) return null
        val body = JSONObject().apply {
            put("page", page)
            put("perPage", 20)
            put("keyword", query)
        }.toString()
        val json = apiJson(SEARCH_PATH, isPost = true, body = body)?.first ?: return null
        val data = json.optJSONObject("data") ?: return null
        val (items, hasMore) = parseList(data)
        val ranked = items
            .map { it to queryRank(it.name, query) }
            .filter { it.second < NO_MATCH_RANK }
            .sortedBy { it.second }
            .map { it.first }
        return newSearchResponseList(ranked, hasMore)
    }

    // ============================== Details ==============================

    override suspend fun load(url: String): LoadResponse? {
        val id = url.substringAfterLast("/").substringBefore("?")
        if (id.isBlank()) return null
        val json = apiJson("/wefeed-mobile-bff/subject-api/get?subjectId=$id", isDetails = true)?.first
            ?: return null
        val data = json.optJSONObject("data") ?: return null
        val subject = data.optJSONObject("subject") ?: data

        val rawTitle = subject.optString("title")
        val title = stripLanguageTags(rawTitle).ifBlank { rawTitle }
        if (title.isBlank()) return null
        val cover = subject.optJSONObject("cover")?.optString("url")?.takeIf { it.isNotBlank() }
        val plot = subject.optString("description").takeIf { it.isNotBlank() }
        val tags = subject.optString("genre").split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val year = YEAR_REGEX.find(subject.optString("releaseDate"))?.value?.toIntOrNull()
        val rating = subject.optString("imdbRatingValue").toDoubleOrNull()

        val ids = subjectIds(subject, data, id)
        val mainSubjectId = subject.optString("subjectId").ifBlank { id }
        detailPathOf(subject).takeIf { it.isNotBlank() }?.let { detailPathCache[mainSubjectId] = it }
        val isMovieSubject = subject.optInt("subjectType", 2) == 1
        val seasons = if (isMovieSubject) emptyMap() else seasonMap(ids)
        val isTv = seasons.isNotEmpty()
        val orderedIds = ids.sortedBy { languageRank(it.second) }
        val idsString = orderedIds.joinToString("~~") { "${it.first}:${it.second}" }

        val meta = fetchCinemeta(title, isTv, year)
        val finalPlot = plot ?: meta.description

        if (!isTv) {
            return newMovieLoadResponse(
                name = title,
                url = url,
                type = TvType.AnimeMovie,
                dataUrl = "0|0|$idsString",
            ) {
                this.posterUrl = cover
                this.plot = finalPlot
                this.tags = tags
                this.year = year
                this.score = rating?.let { Score.from10(it) }
            }
        }

        val episodes = mutableListOf<Episode>()
        seasons.forEach { (se, epNumbers) ->
            epNumbers.sorted().forEach { ep ->
                val metaEp = meta.episodes.firstOrNull { it.season == se && it.episode == ep }
                episodes.add(
                    newEpisode(
                        url = "$se|$ep|$idsString",
                        fix = false,
                        initializer = {
                            name = metaEp?.name?.takeIf { it.isNotBlank() } ?: "Episode $ep"
                            season = se
                            episode = ep
                            posterUrl = metaEp?.thumbnail
                            description = metaEp?.overview
                            metaEp?.released?.let { addDate(it) }
                        },
                    ),
                )
            }
        }

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = cover
            this.plot = finalPlot
            this.tags = tags
            this.year = year
            this.score = rating?.let { Score.from10(it) }
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    private fun subjectIds(
        subject: JSONObject,
        data: JSONObject,
        fallbackId: String,
    ): List<Pair<String, String>> {
        val ids = mutableListOf<Pair<String, String>>()
        val mainId = subject.optString("subjectId").ifBlank { fallbackId }
        val mainLang = subject.optString("lanName")
            .takeIf { it.isNotBlank() } ?: "Original"
        ids.add(mainId to mainLang)
        val dubs = subject.optJSONArray("dubs") ?: data.optJSONArray("dubs")
        dubs?.let { arr ->
            for (i in 0 until arr.length()) {
                val dub = arr.optJSONObject(i) ?: continue
                val sid = dub.optString("subjectId").takeIf { it.isNotBlank() } ?: continue
                val language = dub.optString("lanName").ifBlank { "Unknown" }
                // "English sub" style entries are subtitle-only subjects; the
                // main subject already carries the original audio track.
                if (language.trim().lowercase().endsWith("sub")) continue
                if (ids.none { it.first == sid }) ids.add(sid to language)
            }
        }
        return ids
    }

    private suspend fun seasonMap(ids: List<Pair<String, String>>): Map<Int, Set<Int>> {
        val perSubject = coroutineScope {
            ids.map { (sid, _) ->
                async {
                    val json = apiJson(
                        "/wefeed-mobile-bff/subject-api/season-info?subjectId=$sid",
                        isDetails = true,
                    )?.first ?: return@async emptyList<Pair<Int, Int>>()
                    val data = json.optJSONObject("data") ?: json
                    val resource = data.optJSONObject("resource") ?: data
                    val arr = resource.optJSONArray("seasons")
                        ?: data.optJSONArray("seasons")
                        ?: return@async emptyList<Pair<Int, Int>>()
                    val out = mutableListOf<Pair<Int, Int>>()
                    for (i in 0 until arr.length()) {
                        val season = arr.optJSONObject(i) ?: continue
                        val se = season.optInt("se", 1).coerceAtLeast(1)
                        val allEp = season.optString("allEp")
                        val maxEp = if (allEp.isNotBlank()) {
                            allEp.split(",").count { it.isNotBlank() }
                        } else {
                            season.optInt("maxEp", 1)
                        }
                        if (maxEp > 0) out.add(se to maxEp)
                    }
                    out
                }
            }.awaitAll()
        }
        val seasons = sortedMapOf<Int, MutableSet<Int>>()
        for (pairs in perSubject) {
            for ((se, maxEp) in pairs) {
                val epSet = seasons.getOrPut(se) { mutableSetOf() }
                for (ep in 1..maxEp) epSet.add(ep)
            }
        }
        return seasons
    }

    // ============================== Playback ==============================

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val parts = data.split("|")
        if (parts.size < 3) return false
        val se = parts[0].toIntOrNull() ?: 0
        val ep = parts[1].toIntOrNull() ?: 0
        val ids = parts[2].split("~~").mapNotNull { entry ->
            val pair = entry.split(":", limit = 2)
            if (pair.size == 2) pair[0] to pair[1] else null
        }
        if (ids.isEmpty()) return false

        // One play-info request per audio subject, with the UGC download list
        // and captions fetched in parallel. play-info returns a 15-minute
        // /preview/ file for many episodes, so the full UGC files come first
        // and play-info is only a fallback for non-preview streams.
        val responses = coroutineScope {
            ids.map { (sid, language) ->
                async {
                    val play = apiJson(PLAY_PATH(sid, se, ep), isPlayback = true)?.first
                    val full = runCatching { fetchUgcStreams(sid, se, ep) }
                        .getOrNull().orEmpty()
                    // The web player endpoint gives 1080p/720p MP4 files for
                    // free; the mobile API only exposes 480p without a VIP.
                    val web = runCatching { fetchWebStreams(sid, se, ep) }
                        .getOrNull().orEmpty()
                    val streams = play?.optJSONObject("data")?.optJSONArray("streams")
                    val captions = mutableListOf<Pair<String, String>>()
                    if (streams != null) {
                        val streamIds = (0 until streams.length()).mapNotNull { i ->
                            streams.optJSONObject(i)?.optString("id")
                                ?.takeIf { it.isNotBlank() }
                        }.distinct()
                        val captionJsonList = streamIds.map { streamId ->
                            async {
                                apiJson(
                                    "/wefeed-mobile-bff/subject-api/get-stream-captions" +
                                        "?subjectId=$sid&streamId=$streamId",
                                    isPlayback = true,
                                )?.first
                            }
                        }.awaitAll()
                        for (captionsJson in captionJsonList) {
                            val arr = captionsJson?.optJSONObject("data")
                                ?.optJSONArray("extCaptions") ?: continue
                            for (j in 0 until arr.length()) {
                                val cap = arr.optJSONObject(j) ?: continue
                                val capUrl = cap.optString("url")
                                    .takeIf { it.isNotBlank() } ?: continue
                                captions.add(captionLanguageName(cap) to capUrl)
                            }
                        }
                    }
                    SubjectPlay(language, streams, full, web, captions)
                }
            }.awaitAll()
        }

        val seenSubtitles = mutableSetOf<String>()
        for (response in responses) {
            for ((langName, capUrl) in response.captions) {
                if (!seenSubtitles.add(capUrl)) continue
                subtitleCallback(
                    newSubtitleFile(langName, capUrl) {
                        headers = mapOf(
                            "Referer" to STREAM_REFERER,
                            "User-Agent" to BROWSER_UA,
                        )
                    },
                )
            }
        }

        val groups = LinkedHashMap<String, MutableList<Pair<Int, ExtractorLink>>>()
        val seenUrls = mutableSetOf<String>()
        val seenQuality = mutableMapOf<String, MutableSet<Int>>()

        fun addLink(language: String, quality: Int, link: ExtractorLink) {
            val label = displayLanguage(language)
            val qual = getQualityFromName(if (quality > 0) "${quality}P" else null)
            // The player lists one link per quality and language.
            if (!seenQuality.getOrPut(label) { mutableSetOf() }.add(qual)) return
            groups.getOrPut(label) { mutableListOf() }.add(qual to link)
        }

        for (response in responses) {
            val language = response.language
            for (web in response.web) {
                if (!seenUrls.add(web.url)) continue
                val quality = web.resolution
                val qual = getQualityFromName(if (quality > 0) "${quality}P" else null)
                val qualityText = if (quality > 0) "${quality}P " else ""
                val link = newExtractorLink(
                    source = name,
                    name = "$name $qualityText(${displayLanguage(language)})",
                    url = web.url,
                    type = linkTypeOf(web.url, null),
                ) {
                    headers = buildMap {
                        put("User-Agent", WEB_UA)
                        put("Referer", "${web.host}/")
                        put("Origin", web.host)
                        web.cookie?.let { put("Cookie", it) }
                    }
                    this.quality = qual
                }
                addLink(language, quality, link)
            }
            if (response.full.isNotEmpty()) {
                for (full in response.full) {
                    if (!seenUrls.add(full.url)) continue
                    val quality = full.resolution.toIntOrNull() ?: 0
                    val qual = getQualityFromName(if (quality > 0) "${quality}P" else null)
                    val qualityText = if (full.resolution.isNotBlank()) {
                        "${full.resolution}P "
                    } else {
                        ""
                    }
                    val link = newExtractorLink(
                        source = name,
                        name = "$name $qualityText(${displayLanguage(language)})",
                        url = full.url,
                        type = linkTypeOf(full.url, null),
                    ) {
                        // The UGC CDN rejects browser UAs and the h5 referer
                        // with 428/429; it only answers the app UA directly.
                        headers = buildMap {
                            put("User-Agent", MOBILE_UA)
                            full.cookie?.let { put("Cookie", it) }
                        }
                        this.quality = qual
                    }
                    addLink(language, quality, link)
                }
            }

            val streams = response.streams ?: continue
            for (i in 0 until streams.length()) {
                val stream = streams.optJSONObject(i) ?: continue
                val url = stream.optString("url")
                    .takeIf { it.isNotBlank() } ?: continue
                // Never emit the 15-minute /preview/ streams.
                if (url.contains("/preview/", ignoreCase = true)) continue
                if (!seenUrls.add(url)) continue
                val cookie = stream.optString("signCookie")
                    .takeIf { it.isNotBlank() }
                val resolution = highestResolution(stream.optString("resolutions"))
                val quality = resolution
                val qual = getQualityFromName(if (resolution > 0) "${resolution}P" else null)
                val qualityText = if (resolution > 0) "${resolution}P " else ""
                val link = newExtractorLink(
                    source = name,
                    name = "$name $qualityText(${displayLanguage(language)})",
                    url = url,
                    type = linkTypeOf(url, stream.optString("format")),
                ) {
                    referer = STREAM_REFERER
                    headers = buildMap {
                        put("Referer", STREAM_REFERER)
                        put("User-Agent", BROWSER_UA)
                        cookie?.let { put("Cookie", it) }
                    }
                    this.quality = qual
                }
                addLink(language, quality, link)
            }
        }

        var emitted = false
        groups.entries
            .sortedBy { languageRank(it.key) }
            .forEach { (_, tracks) ->
                tracks.sortedByDescending { it.first }.forEach { (_, link) ->
                    callback(link)
                    emitted = true
                }
            }
        return emitted
    }

    // ============================== Full streams (UGC) ==============================

    private data class SubjectPlay(
        val language: String,
        val streams: JSONArray?,
        val full: List<UgcStream>,
        val web: List<WebStream>,
        val captions: List<Pair<String, String>>,
    )

    private data class WebStream(
        val url: String,
        val resolution: Int,
        val host: String,
        val cookie: String?,
    )

    /** Finds the web detail slug ("black-clover-xxxx") for a subject id. */
    private suspend fun detailPathFor(subjectId: String): String? {
        detailPathCache[subjectId]?.takeIf { it.isNotBlank() }?.let { return it }
        val json = apiJson(
            "/wefeed-mobile-bff/subject-api/get?subjectId=$subjectId",
            isDetails = true,
        )?.first ?: return null
        val data = json.optJSONObject("data") ?: return null
        val subject = data.optJSONObject("subject") ?: data
        val path = detailPathOf(subject)
        if (path.isNotBlank()) {
            if (detailPathCache.size > 500) detailPathCache.clear()
            detailPathCache[subjectId] = path
            return path
        }
        return null
    }

    private fun detailPathOf(subject: JSONObject): String {
        val detailUrl = subject.optString("detailUrl")
        if (detailUrl.isNotBlank()) {
            val path = Uri.parse(detailUrl).path.orEmpty()
            val marker = "/detail/"
            val index = path.indexOf(marker)
            if (index >= 0) {
                return path.substring(index + marker.length).substringBefore("/")
            }
        }
        return subject.optString("detailPath")
    }

    /**
     * The web player API returns 360p-1080p MP4 files without a VIP, while the
     * mobile play-info endpoint stops at 480p for non-members. It needs the
     * subject's web slug and a browser-like request.
     */
    private suspend fun fetchWebStreams(subjectId: String, se: Int, ep: Int): List<WebStream> {
        val cacheKey = "web|$subjectId|$se|$ep"
        webCache[cacheKey]?.let { return it }
        val detailPath = detailPathFor(subjectId) ?: return emptyList()
        val token = getToken()
        for (host in WEB_HOSTS) {
            val url = "$host/wefeed-h5api-bff/subject/play?subjectId=$subjectId&se=$se&ep=$ep" +
                "&detailPath=${Uri.encode(detailPath)}&streamSignType=1" +
                "&supportCodecs%5Bhevc%5D=1&supportCodecs%5Bh264%5D=1"
            val headers = buildMap {
                put("User-Agent", WEB_UA)
                put(
                    "Referer",
                    "$host/movies/$detailPath?id=$subjectId&type=/movie/detail" +
                        "&detailSe=&detailEp=&lang=en",
                )
                put("Accept", "application/json")
                put("x-client-info", "{\"timezone\":\"Asia/Calcutta\"}")
                put("x-request-lang", "en")
                put("x-vip-restrict", "0")
                put("x-no-high-risk-restrict", "0")
                put("x-source", "moviebox")
                if (token.isNotEmpty()) put("Authorization", "Bearer $token")
            }
            val response = runCatching {
                withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                    app.get(url, headers = headers, cacheTime = 0)
                }
            }.getOrNull() ?: continue
            val text = response.text.trim()
            if (!text.startsWith("{")) continue
            val json = runCatching { JSONObject(text) }.getOrNull() ?: continue
            if (json.optInt("code", -1) != 0) continue
            val arr = json.optJSONObject("data")?.optJSONArray("streams") ?: continue
            val out = mutableListOf<WebStream>()
            for (i in 0 until arr.length()) {
                val stream = arr.optJSONObject(i) ?: continue
                val streamUrl = stream.optString("url").takeIf { it.isNotBlank() } ?: continue
                val format = stream.optString("format")
                if (format.equals("DASH", ignoreCase = true) ||
                    streamUrl.contains(".mpd", ignoreCase = true)
                ) {
                    continue
                }
                val resolution = highestResolution(stream.optString("resolutions"))
                val cookie = stream.optString("signCookie").takeIf { it.isNotBlank() }
                out.add(WebStream(streamUrl, resolution, host, cookie))
            }
            if (out.isNotEmpty()) {
                if (webCache.size > 300) webCache.clear()
                webCache[cacheKey] = out
                return out
            }
        }
        return emptyList()
    }

    private data class UgcStream(
        val url: String,
        val resolution: String,
        val cookie: String?,
        val size: Long = 0L,
    )

    private data class UgcPage(
        val entries: List<Pair<Pair<Int, Int>, List<UgcStream>>>,
        val hasMore: Boolean,
        val totalCount: Int,
        val perPage: Int,
    )

    /**
     * play-info answers with a 15-minute `/preview/` file for many episodes.
     * The download list of the same subject has the full files (360P-1080P MP4),
     * for movies directly and for episodes inside the subject collection.
     */
    private suspend fun fetchUgcStreams(subjectId: String, se: Int, ep: Int): List<UgcStream> {
        val cacheKey = "$subjectId|$se|$ep"
        ugcCache[cacheKey]?.let { return it }
        val isMovie = se == 0 && ep == 0
        val resources = mutableListOf<UgcStream>()
        val first = apiJson("/wefeed-mobile-bff/ugc/video/first-by-subject?subjectId=$subjectId")
            ?.first
        val data = first?.optJSONObject("data")
        if (data != null) {
            val ugcId = data.optString("ugcVideoId")
            if (!isMovie) {
                val collectionId = data.optJSONObject("belongToCollection")
                    ?.optString("collectionId").orEmpty()
                if (collectionId.isNotBlank()) {
                    resources.addAll(findCollectionStreams(collectionId, se, ep))
                }
            }
            if (resources.isEmpty() && ugcId.isNotBlank() && ugcId != "0" &&
                (isMovie || matchesEpisode(data.optString("epTitle"), se, ep))
            ) {
                resources.addAll(fetchUgcDownload(ugcId))
            }
        }
        if (resources.isEmpty() && !isMovie) {
            // Fallback: the subject resource list holds one full file per episode.
            resources.addAll(findResourceStreams(subjectId, se, ep))
        }

        val result = cleanUgcStreams(resources)
        if (result.isNotEmpty()) {
            if (ugcCache.size > 300) ugcCache.clear()
            ugcCache[cacheKey] = result
        }
        return result
    }

    private suspend fun fetchUgcDownload(ugcVideoId: String): List<UgcStream> {
        val json = apiJson("/wefeed-mobile-bff/ugc/video/download?ugcVideoId=$ugcVideoId")?.first
            ?: return emptyList()
        val items = json.optJSONObject("data")?.optJSONArray("items") ?: return emptyList()
        val out = mutableListOf<UgcStream>()
        for (i in 0 until items.length()) {
            items.optJSONObject(i)?.let { out.addAll(ugcStreamsOf(it)) }
        }
        return out
    }

    /**
     * Collection and resource pages are sorted by season and episode, so binary
     * search finds an episode in a long list (One Piece has over 1100 entries)
     * in a few requests instead of walking every page from the start.
     */
    private suspend fun findCollectionStreams(collectionId: String, se: Int, ep: Int): List<UgcStream> {
        val cacheKey = "$collectionId|$se|$ep"
        ugcCollectionCache[cacheKey]?.let { return it }
        return findInPagedUgc(se to ep, cacheKey) { page -> fetchUgcPage(collectionId, page) }
    }

    private suspend fun findResourceStreams(subjectId: String, se: Int, ep: Int): List<UgcStream> {
        val cacheKey = "resource|$subjectId|$se|$ep"
        ugcCollectionCache[cacheKey]?.let { return it }
        return findInPagedUgc(se to ep, cacheKey) { page -> fetchResourcePage(subjectId, page) }
    }

    private suspend fun findInPagedUgc(
        target: Pair<Int, Int>,
        cacheKey: String,
        fetchPage: suspend (Int) -> UgcPage?,
    ): List<UgcStream> {
        val first = fetchPage(1) ?: return emptyList()
        first.entries.firstOrNull { it.first == target }?.let {
            cacheCollectionEpisode(cacheKey, it.second)
            return it.second
        }
        val perPage = first.perPage.takeIf { it > 0 } ?: UGC_PAGE_SIZE
        val lastPage = when {
            first.totalCount > 0 -> (first.totalCount + perPage - 1) / perPage
            first.hasMore -> 2
            else -> 1
        }.coerceIn(1, UGC_MAX_PAGES)
        if (lastPage < 2) return emptyList()

        var lo = 2
        var hi = lastPage
        var fallbackFrom = -1
        var fallbackTo = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            val pageData = fetchPage(mid)
            if (pageData == null) {
                // Page request failed: check the remaining range one page at a
                // time instead of giving up on the whole episode.
                fallbackFrom = lo
                fallbackTo = hi
                break
            }
            pageData.entries.firstOrNull { it.first == target }?.let {
                cacheCollectionEpisode(cacheKey, it.second)
                return it.second
            }
            val firstKey = pageData.entries.firstOrNull()?.first
            val lastKey = pageData.entries.lastOrNull()?.first
            when {
                firstKey == null || lastKey == null ||
                    compareEpisode(target, firstKey) < 0 -> hi = mid - 1
                compareEpisode(target, lastKey) > 0 -> lo = mid + 1
                // The target would be on this page if it exists at all.
                else -> return emptyList()
            }
        }
        if (fallbackFrom in 2..fallbackTo) {
            for (page in fallbackFrom..fallbackTo) {
                val pageData = fetchPage(page) ?: continue
                pageData.entries.firstOrNull { it.first == target }?.let {
                    cacheCollectionEpisode(cacheKey, it.second)
                    return it.second
                }
            }
        }
        return emptyList()
    }

    private suspend fun fetchUgcPage(collectionId: String, page: Int): UgcPage? {
        val cacheKey = "$collectionId|$page"
        ugcPageCache[cacheKey]?.let { return it }
        val json = apiJson(
            "/wefeed-mobile-bff/ugc/collection/download-list" +
                "?collectionId=$collectionId&page=$page&perPage=$UGC_PAGE_SIZE",
        )?.first ?: return null
        val data = json.optJSONObject("data") ?: return null
        val items = data.optJSONArray("items") ?: return null
        val entries = mutableListOf<Pair<Pair<Int, Int>, List<UgcStream>>>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val key = parseEpisodeKey(item.optString("epTitle")) ?: continue
            val streams = cleanUgcStreams(ugcStreamsOf(item))
            if (streams.isNotEmpty()) entries.add(key to streams)
        }
        val pager = data.optJSONObject("pager")
        val pageData = UgcPage(
            entries = entries,
            hasMore = pager?.optBoolean("hasMore") == true,
            totalCount = pager?.optString("totalCount")?.toIntOrNull() ?: entries.size,
            perPage = pager?.optString("perPage")?.toIntOrNull() ?: UGC_PAGE_SIZE,
        )
        cacheUgcPage(cacheKey, pageData)
        return pageData
    }

    private suspend fun fetchResourcePage(subjectId: String, page: Int): UgcPage? {
        val cacheKey = "resource|$subjectId|$page"
        ugcPageCache[cacheKey]?.let { return it }
        val json = apiJson(
            "/wefeed-mobile-bff/subject-api/resource" +
                "?subjectId=$subjectId&page=$page&perPage=$RESOURCE_PAGE_SIZE",
        )?.first ?: return null
        val data = json.optJSONObject("data") ?: return null
        val list = data.optJSONArray("list") ?: return null
        val entries = mutableListOf<Pair<Pair<Int, Int>, List<UgcStream>>>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val se = item.optInt("se", -1)
            val ep = item.optInt("ep", -1)
            if (se < 0 || ep < 0) continue
            val stream = resourceStreamOf(item) ?: continue
            entries.add((se to ep) to listOf(stream))
        }
        val pager = data.optJSONObject("pager")
        val pageData = UgcPage(
            entries = entries,
            hasMore = pager?.optBoolean("hasMore") == true,
            totalCount = pager?.optString("totalCount")?.toIntOrNull() ?: entries.size,
            perPage = pager?.optString("perPage")?.toIntOrNull() ?: RESOURCE_PAGE_SIZE,
        )
        cacheUgcPage(cacheKey, pageData)
        return pageData
    }

    private fun cacheUgcPage(cacheKey: String, pageData: UgcPage) {
        if (ugcPageCache.size > 250) ugcPageCache.clear()
        ugcPageCache[cacheKey] = pageData
    }

    private fun resourceStreamOf(item: JSONObject): UgcStream? {
        val url = item.optString("resourceLink")
            .takeIf { it.isNotBlank() } ?: return null
        val resolution = parseResolution(item.optString("resolution")) ?: return null
        val cookie = item.optString("signCookie").takeIf { it.isNotBlank() }
        val size = item.optString("size").toLongOrNull() ?: 0L
        return UgcStream(url, resolution, cookie, size)
    }

    private fun cacheCollectionEpisode(cacheKey: String, streams: List<UgcStream>) {
        val cleaned = cleanUgcStreams(streams)
        if (cleaned.isEmpty()) return
        if (ugcCollectionCache.size > 300) ugcCollectionCache.clear()
        ugcCollectionCache[cacheKey] = cleaned
    }

    private fun ugcStreamsOf(item: JSONObject): List<UgcStream> {
        val arr = item.optJSONArray("resources") ?: return emptyList()
        val out = mutableListOf<UgcStream>()
        for (i in 0 until arr.length()) {
            val res = arr.optJSONObject(i) ?: continue
            val url = res.optString("url").takeIf { it.isNotBlank() } ?: continue
            val resolution = parseResolution(res.optString("resolutions")) ?: continue
            val cookie = res.optString("signCookie").takeIf { it.isNotBlank() }
            val size = res.optString("size").toLongOrNull() ?: 0L
            out.add(UgcStream(url, resolution, cookie, size))
        }
        return out
    }

    private fun cleanUgcStreams(streams: List<UgcStream>): List<UgcStream> =
        streams
            .distinctBy { it.url }
            .groupBy { it.resolution }
            .map { (_, list) -> list.maxByOrNull { it.size } ?: list.first() }
            .sortedByDescending { it.resolution.toIntOrNull() ?: 0 }

    private fun parseResolution(raw: String): String? {
        val value = raw.substringBefore(",").trim().lowercase()
        if (value.isBlank()) return null
        if (value.contains("4k") || value.contains("2160")) return "2160"
        return Regex("""\d+""").find(value)?.value
    }

    private fun parseEpisodeKey(epTitle: String): Pair<Int, Int>? {
        if (epTitle.isBlank()) return null
        val match = EP_TITLE_REGEX.find(epTitle) ?: return null
        val season = match.groupValues[1].toIntOrNull() ?: return null
        val episode = match.groupValues[2].toIntOrNull() ?: return null
        return season to episode
    }

    private fun matchesEpisode(epTitle: String, se: Int, ep: Int): Boolean =
        parseEpisodeKey(epTitle) == (se to ep)

    private fun compareEpisode(a: Pair<Int, Int>, b: Pair<Int, Int>): Int =
        if (a.first != b.first) a.first.compareTo(b.first) else a.second.compareTo(b.second)

    private fun linkTypeOf(url: String, format: String?): ExtractorLinkType =
        when {
            format.equals("DASH", ignoreCase = true) ||
                url.contains(".mpd", ignoreCase = true) -> ExtractorLinkType.DASH
            url.contains(".m3u8", ignoreCase = true) -> ExtractorLinkType.M3U8
            else -> ExtractorLinkType.VIDEO
        }

    private fun highestResolution(raw: String): Int =
        Regex("""\d+""").findAll(raw)
            .mapNotNull { it.value.toIntOrNull() }
            .filter { it in 144..4320 }
            .maxOrNull() ?: 0

    private fun displayLanguage(raw: String): String {
        val cleaned = cleanLanguageToken(raw.trim())
        if (cleaned.isBlank()) return "Original"
        return when (cleaned.lowercase()) {
            "original", "original audio" -> "Original"
            "esla" -> "Spanish (LatAm)"
            "ptbr" -> "Portuguese (Brazil)"
            "ukr" -> "Ukrainian"
            else -> cleaned.replaceFirstChar { it.uppercase() }
        }
    }

    private fun captionLanguageName(cap: JSONObject): String {
        val code = cap.optString("lan").trim()
        val rawName = cap.optString("lanName").trim()
        val fromCode = if (code.isNotBlank()) {
            runCatching { Locale.forLanguageTag(code).displayLanguage }
                .getOrNull().orEmpty()
        } else {
            ""
        }
        // Some captions give an abbreviation such as "BD" as lanName; use
        // the language code (for example en -> English) when that happens.
        val usableName = rawName.isNotBlank() &&
            !rawName.equals("BD", ignoreCase = true) &&
            !(rawName.length <= 3 && !rawName.contains(" "))
        return when {
            usableName -> rawName
            fromCode.isNotBlank() -> fromCode
            else -> rawName.ifBlank { code.ifBlank { "Unknown" } }
        }
    }

    // ============================== List parsing ==============================

    private suspend fun parseList(
        data: JSONObject,
        withDubs: Boolean = true,
    ): Pair<List<SearchResponse>, Boolean> {
        val raw = mutableListOf<JSONObject>()
        val seenIds = mutableSetOf<String>()
        fun addSubject(item: JSONObject) {
            val subject = item.optJSONObject("subject") ?: item
            val id = subject.optString("subjectId").ifBlank { subject.optString("id") }
            if (id.isNotBlank() && !seenIds.add(id)) return
            raw.add(item)
        }

        // Search answers with a relevance-ordered "results" list of subject
        // groups, while "subjectList" holds the flat list. Merge both: results
        // adds fuzzy relevance, subjectList adds subjects results skips.
        val results = data.optJSONArray("results")
        if (results != null) {
            for (i in 0 until results.length()) {
                val subjects = results.optJSONObject(i)?.optJSONArray("subjects") ?: continue
                for (j in 0 until subjects.length()) {
                    subjects.optJSONObject(j)?.let { addSubject(it) }
                }
            }
        }
        val direct = data.optJSONArray("subjectList")
            ?: data.optJSONArray("items")
            ?: data.optJSONArray("subjects")
        if (direct != null) {
            for (i in 0 until direct.length()) direct.optJSONObject(i)?.let { addSubject(it) }
        }
        if (raw.isEmpty()) return emptyList<SearchResponse>() to false

        val groups = LinkedHashMap<String, MutableList<SubjectCard>>()
        for (item in raw) {
            val subject = item.optJSONObject("subject") ?: item
            if (!isAllowed(subject)) continue
            val id = subject.optString("subjectId")
                .ifBlank { subject.optString("id") }
                .takeIf { it.isNotBlank() } ?: continue
            val rawTitle = subject.optString("title").takeIf { it.isNotBlank() } ?: continue
            val baseTitle = stripLanguageTags(rawTitle)
            if (baseTitle.isBlank()) continue
            // "Black Clover S1-S2" and "Black Clover [English]" are the same
            // show; drop the season range before building the group key.
            val groupTitle = SEASON_SUFFIX_REGEX.replace(baseTitle, "").trim()
            val year = YEAR_REGEX.find(subject.optString("releaseDate"))?.value.orEmpty()
            val seasonCount = subject.optInt("seNum", 0)
            val key = "${titleKey(groupTitle)}|$year|$seasonCount"
            groups.getOrPut(key) { mutableListOf() }.add(
                SubjectCard(
                    subject = subject,
                    id = id,
                    baseTitle = baseTitle,
                    languages = languagesOf(subject, rawTitle),
                    hasLanguageTag = rawTitle != baseTitle,
                ),
            )
        }

        // The plain card is the original subject; its details carry every dub.
        val cardGroups = groups.values.map { cards ->
            (cards.firstOrNull { !it.hasLanguageTag } ?: cards.first()) to cards
        }
        // Home lists skip the per-title details calls; they are only needed
        // to discover dubs that have no separate language-tagged card.
        val detailLanguages = if (withDubs) {
            fetchDubLanguages(cardGroups.map { (card, _) -> card.id })
        } else {
            emptyMap()
        }

        val responses = cardGroups.mapNotNull { (card, cards) ->
            val orderedCards = cards.sortedBy { if (it.hasLanguageTag) 1 else 0 }
            val languages = orderLanguages(
                (orderedCards.flatMap { it.languages } + detailLanguages[card.id].orEmpty())
                    .distinct(),
            )
            val subject = card.subject
            val year = YEAR_REGEX.find(subject.optString("releaseDate"))?.value?.toIntOrNull()
            val rating = subject.optString("imdbRatingValue").toDoubleOrNull()
            val type = if (subject.optInt("subjectType", 2) == 1) {
                TvType.AnimeMovie
            } else {
                TvType.Anime
            }
            newAnimeSearchResponse(
                withLanguageTags(card.baseTitle, languages),
                "$mainUrl/movies/${card.id}",
                type,
            ) {
                this.posterUrl = subject.optJSONObject("cover")
                    ?.optString("url")
                    ?.takeIf { it.isNotBlank() }
                this.year = year
                this.score = rating?.let { Score.from10(it) }
            }
        }

        val pager = data.optJSONObject("pager")
        val perPage = pager?.optString("perPage")?.toIntOrNull() ?: 20
        val currentPage = pager?.optString("page")?.toIntOrNull() ?: 1
        val totalCount = pager?.optString("totalCount")?.toIntOrNull() ?: 0
        val nextPage = pager?.optString("nextPage")?.toIntOrNull() ?: currentPage
        val hasMore = responses.isNotEmpty() && (
            pager?.optBoolean("hasMore") == true ||
                responses.size >= perPage ||
                totalCount > currentPage * perPage ||
                nextPage > currentPage
            )
        return responses to hasMore
    }

    private data class SubjectCard(
        val subject: JSONObject,
        val id: String,
        val baseTitle: String,
        val languages: List<String>,
        val hasLanguageTag: Boolean,
    )

    private fun isAllowed(subject: JSONObject): Boolean {
        val title = subject.optString("title").lowercase()
        val type = subject.optInt("subjectType", 1)
        if (BLOCKED_KEYWORDS.any { title.contains(it) }) return false
        if (type != 1 && type != 2 && type != 100) return false
        return true
    }

    // ============================== Language handling ==============================

    private fun languagesOf(subject: JSONObject, rawTitle: String): List<String> {
        val tagged = extractLanguageTags(rawTitle)
        val declared = splitLanguageList(subject.optString("language")) +
            splitLanguageList(subject.optString("corner"))
        return (tagged + declared).distinct()
    }

    /** Audio languages from a details response, including every dub track. */
    private fun dubLanguageNames(subject: JSONObject): List<String> {
        val names = mutableListOf<String>()
        splitLanguageList(subject.optString("language")).forEach { names.add(it) }
        subject.optJSONArray("dubs")?.let { dubs ->
            for (i in 0 until dubs.length()) {
                val raw = dubs.optJSONObject(i)?.optString("lanName") ?: continue
                // The dubs array also carries subtitle-only entries.
                if (raw.trim().lowercase().endsWith("sub")) continue
                val cleaned = cleanLanguageToken(raw)
                if (isLanguageName(cleaned)) names.add(canonicalLanguage(cleaned))
            }
        }
        return names.distinct()
    }

    private suspend fun fetchDubLanguages(ids: List<String>): Map<String, List<String>> {
        val distinct = ids.filter { it.isNotBlank() }.distinct()
        if (dubCache.size > 1000) dubCache.clear()
        val missing = distinct.filter { !dubCache.containsKey(it) }
        if (missing.isNotEmpty()) {
            coroutineScope {
                missing.map { id -> async { fetchDubLanguagesFor(id) } }.awaitAll()
            }
        }
        return distinct.associateWith { dubCache[it].orEmpty() }
    }

    private suspend fun fetchDubLanguagesFor(id: String): List<String> {
        dubCache[id]?.let { return it }
        val json = apiJson(
            "/wefeed-mobile-bff/subject-api/get?subjectId=$id",
            isDetails = true,
        )?.first ?: return emptyList()
        val data = json.optJSONObject("data") ?: return emptyList()
        val subject = data.optJSONObject("subject") ?: data
        detailPathOf(subject).takeIf { it.isNotBlank() }?.let { detailPathCache[id] = it }
        val languages = dubLanguageNames(subject)
        dubCache[id] = languages
        return languages
    }

    private fun titleKey(title: String): String =
        title.lowercase().replace(Regex("""\s+"""), " ").trim()

    private fun extractLanguageTags(title: String): List<String> =
        BRACKET_TAG_REGEX.findAll(title)
            .flatMap { match -> bracketLanguages(match.groupValues[1]).asSequence() }
            .toList()

    private fun bracketLanguages(raw: String): List<String> {
        val tokens = raw.split(",", "/", "&", "|").map { cleanLanguageToken(it) }
        if (tokens.isEmpty() || tokens.any { !isLanguageName(it) }) return emptyList()
        return tokens.filter { it.isNotEmpty() }.map { canonicalLanguage(it) }
    }

    private fun splitLanguageList(raw: String): List<String> =
        raw.split(",", "/", "&", "|")
            .map { cleanLanguageToken(it) }
            .filter { isLanguageName(it) }
            .map { canonicalLanguage(it) }

    private fun cleanLanguageToken(value: String): String =
        value.trim().replace(
            Regex("""\s*(?:\(\s*)?(?:dub|dubbed|sub|subbed)(?:\s*\))?$""", RegexOption.IGNORE_CASE),
            "",
        ).trim()

    private fun isLanguageName(value: String): Boolean =
        value.trim().lowercase() in KNOWN_LANGUAGES

    private fun canonicalLanguage(value: String): String =
        when (val name = value.trim().lowercase()) {
            "esla", "spanish (latam)", "spanish (latin america)" -> "Spanish (LatAm)"
            "ptbr", "portuguese (brazil)" -> "Portuguese (Brazil)"
            "ukr" -> "Ukrainian"
            else -> name.replaceFirstChar { it.uppercase() }
        }

    /**
     * Search relevance: exact title, then prefix/phrase, then the titles that
     * match the most query words. NO_MATCH_RANK drops unrelated padding.
     */
    private fun queryRank(title: String, query: String): Int {
        val base = SEASON_SUFFIX_REGEX.replace(stripLanguageTags(title), "").trim()
        val normalized = normalizeText(base)
        val phrase = normalizeText(query)
        val terms = phrase.split(" ").filter { it.isNotBlank() }
        val matched = terms.count { normalized.contains(it) }
        return when {
            normalized == phrase -> 0
            normalized.startsWith("$phrase ") -> 1
            normalized.contains(phrase) -> 2
            terms.isNotEmpty() && matched == terms.size -> 3
            matched > 0 -> 4
            else -> NO_MATCH_RANK
        }
    }

    private fun normalizeText(value: String): String =
        value.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    /** Removes the "[Hindi]" style tags so the entry page shows a clean title. */
    private fun stripLanguageTags(title: String): String {
        val stripped = BRACKET_TAG_REGEX.replace(title) { match ->
            if (bracketLanguages(match.groupValues[1]).isNotEmpty()) "" else match.value
        }
        return stripped.replace(Regex("""\s{2,}"""), " ").trim()
    }

    /** Puts the "[English, Hindi]" tag in front of a trailing season range. */
    private fun withLanguageTags(title: String, languages: List<String>): String {
        if (languages.isEmpty()) return title
        val tag = "[${languages.joinToString(", ")}]"
        val season = SEASON_SUFFIX_REGEX.find(title) ?: return "$title $tag"
        if (season.range.first == 0) return "$title $tag"
        return title.substring(0, season.range.first).trimEnd() + " $tag " +
            title.substring(season.range.first)
    }

    private fun orderLanguages(languages: List<String>): List<String> =
        languages.sortedBy { languageRank(it) }

    private fun languageRank(language: String): Int {
        val name = language.trim().lowercase()
        val order = orderedLanguages()
        if (name.isEmpty()) return order.size + 1
        val index = order.indexOfFirst {
            name == it || name.startsWith("$it ") || name.contains(it)
        }
        return if (index >= 0) index else order.size + 1
    }

    // ============================== Cinemeta metadata ==============================

    private data class CinemetaEpisode(
        val season: Int,
        val episode: Int,
        val name: String?,
        val overview: String?,
        val thumbnail: String?,
        val released: String?,
    )

    private data class CinemetaMeta(
        val description: String?,
        val episodes: List<CinemetaEpisode>,
    )

    /**
     * Remakes share a title (Avatar is both the 2005 animated series and the
     * 2024 live action one), so the release year decides which Cinemeta entry
     * supplies episode names and artwork; an ambiguous match returns nothing
     * rather than another show's metadata.
     */
    private suspend fun fetchCinemeta(
        title: String,
        isTv: Boolean,
        year: Int?,
    ): CinemetaMeta {
        val cleanTitle = title.substringBefore("(").substringBefore("[").trim()
        if (cleanTitle.isBlank()) return CinemetaMeta(null, emptyList())
        val metaType = if (isTv) "series" else "movie"
        val searchJson = runCatching {
            JSONObject(
                app.get(
                    "https://v3-cinemeta.strem.io/catalog/$metaType/imdb-search/search=${Uri.encode(cleanTitle)}.json",
                    cacheTime = 0,
                ).text,
            )
        }.getOrNull() ?: return CinemetaMeta(null, emptyList())
        val metas = searchJson.optJSONArray("metas") ?: return CinemetaMeta(null, emptyList())

        val matches = mutableListOf<Pair<String, Int?>>()
        for (i in 0 until metas.length()) {
            val meta = metas.optJSONObject(i) ?: continue
            val name = meta.optString("name").takeIf { it.isNotBlank() } ?: continue
            val nameMatches = name.equals(cleanTitle, true) ||
                name.contains(cleanTitle, true) ||
                cleanTitle.contains(name, true)
            if (!nameMatches) continue
            val imdbId = meta.optString("imdb_id").takeIf { it.isNotBlank() } ?: continue
            matches.add(imdbId to YEAR_REGEX.find(meta.optString("releaseInfo"))?.value?.toIntOrNull())
        }

        val bestId = when {
            year == null -> matches.firstOrNull()?.first
            else -> matches.firstOrNull { it.second == year }?.first
                ?: matches.firstOrNull { (_, candidateYear) ->
                    candidateYear != null && kotlin.math.abs(candidateYear - year) <= 1
                }?.first
                ?: matches.singleOrNull()?.first
        } ?: return CinemetaMeta(null, emptyList())

        val detailsJson = runCatching {
            JSONObject(
                app.get(
                    "https://v3-cinemeta.strem.io/meta/$metaType/$bestId.json",
                    cacheTime = 0,
                ).text,
            )
        }.getOrNull() ?: return CinemetaMeta(null, emptyList())
        val meta = detailsJson.optJSONObject("meta") ?: return CinemetaMeta(null, emptyList())

        val episodes = mutableListOf<CinemetaEpisode>()
        meta.optJSONArray("videos")?.let { videos ->
            for (i in 0 until videos.length()) {
                val video = videos.optJSONObject(i) ?: continue
                episodes.add(
                    CinemetaEpisode(
                        season = video.optInt("season", 1),
                        episode = video.optInt("number", video.optInt("episode", 1)),
                        name = video.optString("name").takeIf { it.isNotBlank() },
                        overview = video.optString("overview").takeIf { it.isNotBlank() }
                            ?: video.optString("description").takeIf { it.isNotBlank() },
                        thumbnail = video.optString("thumbnail").takeIf { it.isNotBlank() },
                        released = video.optString("released").takeIf { it.isNotBlank() }
                            ?: video.optString("firstAired").takeIf { it.isNotBlank() },
                    ),
                )
            }
        }
        return CinemetaMeta(
            description = meta.optString("description").takeIf { it.isNotBlank() },
            episodes = episodes,
        )
    }

    // ============================== API layer ==============================

    private suspend fun apiJson(
        path: String,
        isPost: Boolean = false,
        body: String? = null,
        isDetails: Boolean = false,
        isPlayback: Boolean = false,
        forceNoToken: Boolean = false,
    ): Pair<JSONObject, okhttp3.Headers>? {
        var tokenRefreshed = false
        for (host in orderedHosts()) {
            val url = host + path
            var attempt = 0
            while (attempt < 2) {
                attempt++
                val headers = apiHeaders(
                    url,
                    if (isPost) "POST" else "GET",
                    body,
                    isDetails,
                    isPlayback,
                    forceNoToken,
                )
                val result = runCatching {
                    withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                        if (isPost) {
                            app.post(
                                url,
                                headers = headers,
                                requestBody = body.orEmpty().toRequestBody(JSON_MEDIA_TYPE),
                                cacheTime = 0,
                            )
                        } else {
                            app.get(url, headers = headers, cacheTime = 0)
                        }
                    }
                }
                val response = result.getOrNull()
                if (response == null) {
                    val message = result.exceptionOrNull()?.message.orEmpty()
                    if (!forceNoToken && !tokenRefreshed &&
                        (message.contains("401") || message.contains("441"))
                    ) {
                        bearerToken = null
                        tokenRefreshed = true
                        if (attempt < 2) continue
                    }
                    break
                }
                val text = response.text.trim()
                if (!text.startsWith("{")) break
                val json = runCatching { JSONObject(text) }.getOrNull() ?: break
                val code = json.optInt("code", -1)
                if (code == 0) {
                    if (activeHost != host) activeHost = host
                    return json to response.headers
                }
                if ((code == 401 || code == 441) && !forceNoToken && !tokenRefreshed) {
                    bearerToken = null
                    tokenRefreshed = true
                    if (attempt < 2) continue
                }
                // 407 is an invalid signature; try the next host.
                if (code == 407) break
                // Any other error code is a real answer from a working host;
                // do not retry it on every host.
                if (activeHost != host) activeHost = host
                return null
            }
        }
        return null
    }

    private suspend fun apiHeaders(
        url: String,
        method: String,
        body: String?,
        isDetails: Boolean,
        isPlayback: Boolean,
        forceNoToken: Boolean,
    ): Map<String, String> {
        val timestamp = System.currentTimeMillis()
        val contentType = if (method == "POST") {
            "application/json; charset=utf-8"
        } else {
            "application/json"
        }
        val headers = mutableMapOf(
            "user-agent" to MOBILE_UA,
            "accept" to "application/json",
            "content-type" to contentType,
            "connection" to "keep-alive",
            "x-client-token" to "$timestamp,${md5Hex(timestamp.toString().reversed().toByteArray())}",
            "x-tr-signature" to signature(method, contentType, url, body, timestamp),
            "x-client-info" to clientInfo(),
            "x-client-status" to "0",
        )
        if (isDetails) headers["x-play-mode"] = "2"
        if (isPlayback) headers["x-play-mode"] = "1"
        if (!forceNoToken) {
            val token = getToken()
            if (token.isNotEmpty()) headers["Authorization"] = "Bearer $token"
        }
        return headers
    }

    private suspend fun getToken(): String {
        bearerToken?.let { if (isTokenValid(it)) return it }
        return tokenMutex.withLock {
            bearerToken?.let { if (isTokenValid(it)) return@withLock it }
            for (host in orderedHosts()) {
                val url = "$host/wefeed-mobile-bff/tab/ranking-list" +
                    "?tabId=0&categoryType=4516404531735022304&page=1&perPage=1"
                val response = runCatching {
                    withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                        app.get(
                            url,
                            headers = apiHeaders(url, "GET", null, false, false, true),
                            cacheTime = 0,
                        )
                    }
                }.getOrNull() ?: continue
                val xUser = response.headers["x-user"] ?: continue
                val token = runCatching { JSONObject(xUser).optString("token") }
                    .getOrNull().orEmpty()
                if (token.isNotBlank() && isTokenValid(token)) {
                    bearerToken = token
                    if (activeHost != host) activeHost = host
                    return@withLock token
                }
            }
            ""
        }
    }

    private fun clientInfo(): String = JSONObject().apply {
        put("package_name", "com.community.mbox.in")
        put("version_name", "3.0.03.0529.03")
        put("version_code", 50020042)
        put("os", "android")
        put("os_version", "16")
        put("device_id", deviceId)
        put("install_store", "ps")
        put("gaid", "d7578036d13336cc")
        put("brand", "google")
        put("model", "sdk_gphone64_x86_64")
        put("system_language", "en")
        put("net", "NETWORK_WIFI")
        put("region", "IN")
        put("timezone", "Asia/Calcutta")
        put("sp_code", "")
    }.toString()

    private fun signature(
        method: String,
        contentType: String,
        url: String,
        body: String?,
        timestamp: Long,
    ): String {
        val canonical = buildString {
            append(method.uppercase())
            append('\n')
            append("application/json")
            append('\n')
            append(contentType)
            append('\n')
            val bodyBytes = body?.toByteArray(Charsets.UTF_8)
            append(bodyBytes?.size?.toString() ?: "")
            append('\n')
            append(timestamp)
            append('\n')
            if (bodyBytes != null) {
                val trimmed = if (bodyBytes.size > 102400) {
                    bodyBytes.copyOfRange(0, 102400)
                } else {
                    bodyBytes
                }
                append(md5Hex(trimmed))
            }
            append('\n')
            append(canonicalUrl(url))
        }
        val secret = String(Base64.decode(SECRET_B64, Base64.DEFAULT))
        val key = Base64.decode(secret, Base64.DEFAULT)
        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(key, "HmacMD5"))
        val digest = Base64.encodeToString(
            mac.doFinal(canonical.toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP,
        )
        return "$timestamp|2|$digest"
    }

    private fun canonicalUrl(url: String): String {
        val parsed = Uri.parse(url)
        val path = parsed.path ?: ""
        val query = if (!parsed.queryParameterNames.isNullOrEmpty()) {
            parsed.queryParameterNames.sorted().joinToString("&") { key ->
                parsed.getQueryParameters(key).joinToString("&") { value -> "$key=$value" }
            }
        } else {
            ""
        }
        return if (query.isNotEmpty()) "$path?$query" else path
    }

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun isTokenValid(token: String?): Boolean {
        if (token.isNullOrBlank()) return false
        val payload = token.split(".").getOrNull(1) ?: return false
        val padded = payload.replace("-", "+").replace("_", "/")
            .let { it + "=".repeat((4 - it.length % 4) % 4) }
        val json = runCatching {
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull() ?: return false
        val expiry = Regex("""\"exp\"\s*:\s*(\d+)""").find(json)
            ?.groupValues?.get(1)?.toLongOrNull() ?: return false
        return expiry > System.currentTimeMillis() / 1000 + 3600
    }

    companion object {
        private const val MOBILE_UA =
            "com.community.mbox.in/50020042 (Linux; U; Android 16; en_IN; " +
                "sdk_gphone64_x86_64; Build/BP22.250325.006; Cronet/133.0.6876.3)"
        private const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
        private const val WEB_UA =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/154.0.0.0 Mobile Safari/537.36"
        private const val STREAM_REFERER = "https://h5.aoneroom.com/"

        // Web player hosts that answer the H5 play API.
        private val WEB_HOSTS = listOf(
            "https://123moviesfree.club",
            "https://netnaija.film",
            "https://movieboxhd.net",
        )
        private const val SECRET_B64 =
            "NzZpUmwwN3MweFNOOWpxbUVXQXQ3OUVCSlp1bElRSXNWNjRGWnIyTw=="

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        // Every host answers the same /wefeed-mobile-bff API.
        private val API_HOSTS = listOf(
            "https://apig.inmoviebox.com",
            "https://apii.inmoviebox.com",
            "https://api.inmoviebox.com",
            "https://api7.aoneroom.com",
            "https://api6.aoneroom.com",
            "https://api5.aoneroom.com",
            "https://api4.aoneroom.com",
            "https://api4sg.aoneroom.com",
            "https://api3.aoneroom.com",
        )

        /** Puts the preferred/working hosts before the fallback order. */
        private fun orderedHosts(): List<String> {
            val hosts = ArrayList<String>(API_HOSTS.size + 2)
            val preferred = preferredHost.trim()
            if (preferred.isNotEmpty()) hosts.add(preferred)
            val active = activeHost
            if (active.isNotEmpty() && active !in hosts) hosts.add(active)
            for (host in API_HOSTS) if (host !in hosts) hosts.add(host)
            return hosts
        }

        /** Rank for a title that shares no word with the query. */
        private const val NO_MATCH_RANK = 5

        private const val LIST_PATH = "/wefeed-mobile-bff/subject-api/list"
        private const val SEARCH_PATH = "/wefeed-mobile-bff/subject-api/search/v2"

        private fun PLAY_PATH(subjectId: String, se: Int, ep: Int): String =
            "/wefeed-mobile-bff/subject-api/play-info?subjectId=$subjectId&se=$se&ep=$ep"

        private val YEAR_REGEX = Regex("""\b(?:19|20)\d{2}\b""")
        private val EP_TITLE_REGEX = Regex("""S\s*(\d+)\s*EP?\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val BRACKET_TAG_REGEX = Regex("""\s*\[([^\]]+)]""")
        private val SEASON_SUFFIX_REGEX = Regex("""\bS\d+(?:\s*-\s*S\d+)?\s*$""")

        private val BLOCKED_KEYWORDS = listOf(
            "mma", "ufc", "wrestling", "boxing", "kickboxing", "muay thai", "rizin",
            "nfc", "highlights", "esports", "e-sports", "gaming", "gameplay", "pubg",
            "free fire", "dota", "league of legends", "valorant", "fifa", "fc 24",
            "roblox", "minecraft", "dj mix", "mixtape", "mashup", "remix", "song",
            "lyrics", "audio porn", "massage", "therapist",
        )

        /** Audio languages MovieBox names in titles, corners and dub entries. */
        private val KNOWN_LANGUAGES = setOf(
            "arabic", "bangla", "bengali", "burmese", "cantonese", "chinese", "czech",
            "dutch", "english", "esla", "filipino", "french", "german", "greek",
            "hebrew", "hindi", "hungarian", "indonesian", "italian", "japanese",
            "kannada", "korean", "kurdish", "malay", "malayalam", "mandarin", "nepali",
            "persian", "polish", "portuguese", "portuguese (brazil)", "ptbr", "punjabi",
            "romanian", "russian", "sinhala", "spanish", "spanish (latam)",
            "spanish (latin america)", "spanishlatam", "swahili", "tagalog", "tamil",
            "telugu", "thai", "turkish", "ukr", "ukrainian", "urdu", "vietnamese",
            "zulu", "marathi", "gujarati", "assamese", "odia", "oriya", "bhojpuri",
        )

        /** User priority order of audio language values; empty uses defaults. */
        @Volatile
        var languageOrder: List<String> = emptyList()

        /** Audio language values in their default priority order. */
        val defaultLanguageOrder: List<String>
            get() = audioOptions.drop(1).map { it.second }

        /** Current priority order, falling back to the default list. */
        fun orderedLanguages(): List<String> =
            languageOrder.ifEmpty { defaultLanguageOrder }

        /** Preferred API host from settings; empty uses the built-in order. */
        @Volatile
        var preferredHost: String = ""

        /** Last host that answered successfully, tried right after preferred. */
        @Volatile
        private var activeHost: String = ""

        /** Home sections the user turned off in settings. */
        @Volatile
        var hiddenSections: Set<String> = emptySet()

        /** Every available home section, label to request data. */
        val defaultSections = listOf(
            "Cinema" to "tab:0:5692654647815587592",
            "TOP Movies" to "tab:0:3343007159239034280",
            "Bollywood" to "tab:0:414907768299210008",
            "South Indian" to "tab:0:3859721901924910512",
            "Hollywood" to "tab:0:8019599703232971616",
            "New Release" to "tab:0:1488104699998914056",
            "New Bengali" to "tab:0:6144409817256968824",
            "Top Series This Week" to "tab:5:8992795696977837544",
            "Indian Drama" to "tab:5:4903182713986896328",
            "Reality TV" to "tab:5:1255898847918934600",
            "Western TV" to "tab:5:3910636007619709856",
            "Turkish Drama" to "tab:5:5177200225164885656",
            "Asian Drama" to "tab:5:1976033493293449744",
            "Bengali Series" to "tab:5:735765054104261208",
            "Series New Release" to "tab:5:6768518077748858592",
            "Anime" to "tab:8:8434602210994128512",
            "Anime: Dark Fantasy" to "tab:8:3085012826717671128",
            "Anime: Isekai" to "tab:8:1984688681323581120",
            "Anime: Sci-Fi" to "tab:8:3872057201007156976",
            "Anime: Sports" to "tab:8:26746744553834104",
            "Anime: Comedy" to "tab:8:8094101944874193256",
            "Anime: Suspense" to "tab:8:5720200271855268792",
            "Anime: Sweet Love" to "tab:8:8783930249278097024",
            "Anime: School Love" to "tab:8:3241825906289167712",
            "Anime: Harem" to "tab:8:1094265050883392352",
            "Anime: Heart Warming" to "tab:8:6369393711893598568",
            "Anime: Animated Film" to "tab:8:536501058407990248",
            "Movies" to "1|1",
            "Series" to "1|2",
            "Anime Movies" to "1|1006",
            "Indian (Movies)" to "1|1;country=India",
            "Indian (Series)" to "1|2;country=India",
            "USA (Movies)" to "1|1;classify=Hindi dub;country=United States",
            "USA (Series)" to "1|2;classify=Hindi dub;country=United States",
            "Japan (Movies)" to "1|1;country=Japan",
            "Japan (Series)" to "1|2;country=Japan",
            "China (Movies)" to "1|1;country=China",
            "China (Series)" to "1|2;country=China",
            "Philippines (Movies)" to "1|1;country=Philippines",
            "Philippines (Series)" to "1|2;country=Philippines",
            "Thailand (Movies)" to "1|1;country=Thailand",
            "Thailand (Series)" to "1|2;country=Thailand",
            "Nollywood (Movies)" to "1|1;country=Nigeria",
            "Nollywood (Series)" to "1|2;country=Nigeria",
            "South Korean (Movies)" to "1|1;country=Korea",
            "South Korean (Series)" to "1|2;country=Korea",
            "Action (Movies)" to "1|1;classify=Hindi dub;genre=Action",
            "Crime (Movies)" to "1|1;classify=Hindi dub;genre=Crime",
            "Comedy (Movies)" to "1|1;classify=Hindi dub;genre=Comedy",
            "Romance (Movies)" to "1|1;classify=Hindi dub;genre=Romance",
            "Crime (Series)" to "1|2;classify=Hindi dub;genre=Crime",
            "Comedy (Series)" to "1|2;classify=Hindi dub;genre=Comedy",
            "Romance (Series)" to "1|2;classify=Hindi dub;genre=Romance",
        )

        /** User order of section labels; unknown labels are ignored. */
        @Volatile
        var sectionOrder: List<String> = defaultSections.map { it.first }

        /** Default order with anything new appended, so old preferences keep working. */
        fun orderedSections(): List<Pair<String, String>> {
            val byLabel = defaultSections.toMap()
            val ordered = sectionOrder.mapNotNull { label ->
                byLabel[label]?.let { label to it }
            }
            val rest = defaultSections.filter { it.first !in sectionOrder }
            return ordered + rest
        }

        /** API host choices for the settings screen, label to base URL. */
        val hostOptions: List<Pair<String, String>>
            get() = API_HOSTS.map { it.removePrefix("https://") to it }

        /** Options shown by the plugin settings button, label to language value. */
        val audioOptions = listOf(
            "Default (Hindi first)" to "",
            "Hindi" to "hindi",
            "English" to "english",
            "Original" to "original",
            "Tamil" to "tamil",
            "Telugu" to "telugu",
            "Malayalam" to "malayalam",
            "Kannada" to "kannada",
            "Bengali" to "bengali",
            "Marathi" to "marathi",
            "Punjabi" to "punjabi",
            "Urdu" to "urdu",
            "Spanish" to "spanish",
            "Portuguese" to "portuguese",
            "German" to "german",
            "French" to "french",
            "Japanese" to "japanese",
            "Korean" to "korean",
            "Chinese" to "chinese",
            "Arabic" to "arabic",
            "Russian" to "russian",
            "Turkish" to "turkish",
            "Indonesian" to "indonesian",
            "Thai" to "thai",
            "Vietnamese" to "vietnamese",
            "Filipino" to "filipino",
        )

        private const val REQUEST_TIMEOUT_MS = 8_000L
        private const val UGC_PAGE_SIZE = 50
        private const val RESOURCE_PAGE_SIZE = 15
        private const val UGC_MAX_PAGES = 100

        private val tokenMutex = Mutex()

        private val dubCache = ConcurrentHashMap<String, List<String>>()

        private val ugcCache = ConcurrentHashMap<String, List<UgcStream>>()

        private val ugcCollectionCache = ConcurrentHashMap<String, List<UgcStream>>()

        private val ugcPageCache = ConcurrentHashMap<String, UgcPage>()

        private val webCache = ConcurrentHashMap<String, List<WebStream>>()

        private val detailPathCache = ConcurrentHashMap<String, String>()

        /** Stable for the process, like the token it is paired with. */
        private val deviceId by lazy {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            bytes.joinToString("") { "%02x".format(it) }
        }

        @Volatile
        private var bearerToken: String? = null
    }
}
