package eu.kanade.tachiyomi.extension.pt.taiyo

import eu.kanade.tachiyomi.extension.pt.taiyo.dto.ApiResponseDto
import eu.kanade.tachiyomi.extension.pt.taiyo.dto.ChapterDetailsDto
import eu.kanade.tachiyomi.extension.pt.taiyo.dto.ChapterDto
import eu.kanade.tachiyomi.extension.pt.taiyo.dto.LatestChapterDto
import eu.kanade.tachiyomi.extension.pt.taiyo.dto.MediaDetailsDto
import eu.kanade.tachiyomi.extension.pt.taiyo.dto.SearchMediaDto
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.asObservableSuccess
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import rx.Observable
import uy.kohesive.injekt.injectLazy
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class Taiyo : HttpSource() {

    override val supportsLatest = true

    private val json: Json by injectLazy()

    override val client = network.client.newBuilder()
        .rateLimit(3)
        .build()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Origin", baseUrl)
        .add("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override fun popularMangaRequest(page: Int): Request = searchMangaRequest(page, "", FilterList(SortFilter(0)))

    override fun popularMangaParse(response: Response): MangasPage = searchMangaParse(response)

    // =============================== Latest ===============================

    override fun latestUpdatesRequest(page: Int): Request {
        val url = "$API_URL/chapters/latest".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("perPage", "100")
            .addQueryParameter("contentRating", DEFAULT_CONTENT_RATINGS.joinToString(","))
            .addQueryParameter("language", "pt_br")
            .build()

        return GET(url, headers)
    }

    override fun latestUpdatesParse(response: Response): MangasPage {
        val result = response.parseAs<ApiResponseDto<List<LatestChapterDto>>>()

        val mangas = result.data
            .filter { it.language.equals("pt_br", ignoreCase = true) }
            .distinctBy { it.mediaId }
            .map { item ->
                SManga.create().apply {
                    url = "/media/${item.mediaId}"
                    title = item.mediaTitle.takeIf { it.isNotBlank() } ?: "Sem título"
                    thumbnail_url = item.mediaCoverUrl
                }
            }

        val hasNextPage = result.meta?.hasNextPage ?: false
        return MangasPage(mangas, hasNextPage)
    }

    // =============================== Search ===============================

    override fun fetchSearchManga(page: Int, query: String, filters: FilterList): Observable<MangasPage> {
        if (query.startsWith(PREFIX_SEARCH)) {
            val id = query.removePrefix(PREFIX_SEARCH).trim()
            return fetchMangaDetails(SManga.create().apply { url = "/media/$id" })
                .map { MangasPage(listOf(it), false) }
        }
        return super.fetchSearchManga(page, query, filters)
    }

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val selectedRatings = mutableListOf<String>()
        val selectedTypes = mutableListOf<String>()
        val selectedStatuses = mutableListOf<String>()
        val selectedDemographies = mutableListOf<String>()
        var selectedSort: SortOption? = null

        filters.forEach { filter ->
            when (filter) {
                is ContentRatingFilter -> {
                    filter.state.filter { it.state }.forEach { selectedRatings.add(it.value) }
                }
                is TypeFilter -> {
                    filter.state.filter { it.state }.forEach { selectedTypes.add(it.value) }
                }
                is StatusFilter -> {
                    filter.state.filter { it.state }.forEach { selectedStatuses.add(it.value) }
                }
                is DemographyFilter -> {
                    filter.state.filter { it.state }.forEach { selectedDemographies.add(it.value) }
                }
                is SortFilter -> {
                    if (query.isBlank()) {
                        selectedSort = SORT_OPTIONS.getOrNull(filter.state?.index ?: -1)
                    }
                }
                else -> {}
            }
        }

        val ratingsToUse = selectedRatings.ifEmpty { DEFAULT_CONTENT_RATINGS }

        val payload = buildJsonObject {
            put("page", page)
            put("perPage", 24)
            query.trim().takeIf { it.isNotEmpty() }?.let { put("q", it) }
            selectedSort?.let { s ->
                putJsonArray("sort") {
                    add(
                        buildJsonObject {
                            put("field", s.field)
                            put("order", s.order)
                        },
                    )
                }
            }
            putJsonObject("filter") {
                putJsonObject("contentRating") {
                    putJsonArray("in") { ratingsToUse.forEach { add(it) } }
                }
                if (selectedTypes.isNotEmpty()) {
                    putJsonObject("type") {
                        putJsonArray("in") { selectedTypes.forEach { add(it) } }
                    }
                }
                if (selectedStatuses.isNotEmpty()) {
                    putJsonObject("status") {
                        putJsonArray("in") { selectedStatuses.forEach { add(it) } }
                    }
                }
                if (selectedDemographies.isNotEmpty()) {
                    putJsonObject("demography") {
                        putJsonArray("in") { selectedDemographies.forEach { add(it) } }
                    }
                }
            }
        }

        val body = json.encodeToString(payload).toRequestBody(JSON_MEDIA_TYPE)
        return POST("$API_URL/medias/search", headers, body)
    }

    override fun searchMangaParse(response: Response): MangasPage {
        val result = response.parseAs<ApiResponseDto<List<SearchMediaDto>>>()

        val mangas = result.data.map { item ->
            SManga.create().apply {
                url = "/media/${item.id}"
                title = item.mainTitle?.title
                    ?: item.titles.firstOrNull()
                    ?: "Sem título"
                thumbnail_url = item.coverUrl
            }
        }

        val hasNextPage = result.meta?.hasNextPage ?: mangas.isNotEmpty()
        return MangasPage(mangas, hasNextPage)
    }

    // =========================== Manga Details ============================

    override fun getMangaUrl(manga: SManga): String = "$baseUrl${manga.url}"

    override fun mangaDetailsRequest(manga: SManga): Request {
        val id = manga.url.substringAfter("/media/").trimEnd('/')
        return GET("$API_URL/medias/$id", headers)
    }

    override fun mangaDetailsParse(response: Response): SManga {
        val media = response.parseAs<ApiResponseDto<MediaDetailsDto>>().data

        return SManga.create().apply {
            url = "/media/${media.id}"
            title = media.titles.firstOrNull { it.isMainTitle }?.title
                ?: media.titles.firstOrNull { it.language == "pt_br" }?.title
                ?: media.titles.firstOrNull { it.language == "en" }?.title
                ?: media.titles.maxByOrNull { it.priority }?.title
                ?: "Sem título"

            thumbnail_url = media.covers.firstOrNull { it.isMainCover }?.url
                ?: media.covers.firstOrNull()?.url

            author = media.staffs
                .filter { it.role.equals("AUTHOR", ignoreCase = true) }
                .joinToString { it.name }
                .takeIf { it.isNotBlank() }

            artist = media.staffs
                .filter { it.role.equals("ARTIST", ignoreCase = true) }
                .joinToString { it.name }
                .takeIf { it.isNotBlank() }

            genre = media.tags
                .filterNot { it.isSpoiler }
                .joinToString { formatTagName(it.key) }

            status = when (media.status.orEmpty()) {
                "FINISHED" -> SManga.COMPLETED
                "RELEASING" -> SManga.ONGOING
                "HIATUS" -> SManga.ON_HIATUS
                "CANCELLED" -> SManga.CANCELLED
                else -> SManga.UNKNOWN
            }

            description = buildString {
                val synopsisText = media.synopsis?.get("pt_br")?.takeIf { it.isNotBlank() }
                    ?: media.synopsis?.get("en")?.takeIf { it.isNotBlank() }
                    ?: media.synopsis?.values?.firstOrNull { !it.isNullOrBlank() }

                synopsisText?.also { append("$it\n\n") }

                val altTitles = media.titles.filterNot { it.title == title }
                if (altTitles.isNotEmpty()) {
                    append("Títulos alternativos:")
                    altTitles.forEach {
                        val langCode = it.language.substringBefore("_")
                        val languageName = Locale.forLanguageTag(langCode)
                            .getDisplayLanguage(Locale.forLanguageTag("pt-BR"))
                            .replaceFirstChar { c -> c.uppercase() }
                        append("\n• $languageName: ${it.title}")
                    }
                }
            }.trim()
        }
    }

    // ============================== Chapters ==============================

    override fun fetchChapterList(manga: SManga): Observable<List<SChapter>> {
        val id = manga.url.substringAfter("/media/").trimEnd('/')
        return fetchAllChapters(id, 1, emptyList())
    }

    private fun fetchAllChapters(
        id: String,
        page: Int,
        accumulated: List<SChapter>,
    ): Observable<List<SChapter>> {
        val requestUrl = "$API_URL/medias/$id/chapters".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("perPage", "100")
            .addQueryParameter("contentRating", ALL_CONTENT_RATINGS.joinToString(","))
            .build()

        return client.newCall(GET(requestUrl, headers))
            .asObservableSuccess()
            .flatMap { response ->
                val parsed = response.parseAs<ApiResponseDto<List<ChapterDto>>>()

                val pageChapters = parsed.data
                    .filter { !it.isExternal && it.language.equals("pt_br", ignoreCase = true) }
                    .map {
                        SChapter.create().apply {
                            chapter_number = it.number
                            name = buildString {
                                it.volume?.takeIf { v -> v.isNotBlank() }?.let { v -> append("Vol.$v ") }
                                append("Cap.${it.number.toString().removeSuffix(".0")}")
                                it.title?.trim()?.takeIf { t -> t.isNotBlank() }?.let { t -> append(" - $t") }
                            }
                            url = "/chapter/${it.id}/1"
                            scanlator = it.groups.joinToString { g -> g.name }
                                .takeIf { s -> s.isNotBlank() }
                                ?: it.uploader?.bestName?.let { u -> "@$u" }
                                ?: "Sem grupo"
                            date_upload = DATE_FORMATTER.tryParse(it.createdAt)
                        }
                    }

                val combined = accumulated + pageChapters
                val hasNext = parsed.meta?.hasNextPage ?: false

                if (hasNext) {
                    fetchAllChapters(id, page + 1, combined)
                } else {
                    Observable.just(combined.sortedByDescending { it.chapter_number })
                }
            }
    }

    override fun chapterListParse(response: Response): List<SChapter> = throw UnsupportedOperationException()

    // =============================== Pages ================================

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl${chapter.url}"

    override fun pageListRequest(chapter: SChapter): Request {
        val id = chapter.url.substringAfter("/chapter/").substringBefore("/")
        return GET("$API_URL/chapters/$id", headers)
    }

    override fun pageListParse(response: Response): List<Page> {
        val chapterDetails = response.parseAs<ApiResponseDto<ChapterDetailsDto>>().data

        return chapterDetails.pages.mapIndexed { index, item ->
            Page(index, imageUrl = item.url)
        }
    }

    override fun imageUrlParse(response: Response): String = throw UnsupportedOperationException()

    // =============================== Filters ==============================

    override fun getFilterList() = FilterList(
        Filter.Header("Filtros de busca"),
        SortFilter(),
        ContentRatingFilter(),
        TypeFilter(),
        StatusFilter(),
        DemographyFilter(),
    )

    private class SortOption(val label: String, val field: String, val order: String)

    private class SortFilter(selection: Int = 0) :
        Filter.Sort(
            "Ordenar por",
            SORT_OPTIONS.map { it.label }.toTypedArray(),
            Selection(selection, ascending = false),
        )

    private class CheckOption(name: String, val value: String, state: Boolean = false) : Filter.CheckBox(name, state)

    private class ContentRatingFilter :
        Filter.Group<CheckOption>(
            "Classificação indicativa",
            listOf(
                CheckOption("Seguro (Normal)", "NORMAL"),
                CheckOption("Sugestivo", "SUGGESTIVE"),
                CheckOption("NSFW (+18)", "NSFW"),
                CheckOption("NSFL", "NSFL"),
            ),
        )

    private class TypeFilter :
        Filter.Group<CheckOption>(
            "Tipo",
            listOf(
                CheckOption("Mangá", "MANGA"),
                CheckOption("Manhwa", "MANHWA"),
                CheckOption("Manhua", "MANHUA"),
                CheckOption("Light Novel", "LIGHT_NOVEL"),
                CheckOption("Outro", "OTHER"),
            ),
        )

    private class StatusFilter :
        Filter.Group<CheckOption>(
            "Status",
            listOf(
                CheckOption("Em lançamento", "RELEASING"),
                CheckOption("Finalizado", "FINISHED"),
                CheckOption("Não lançado", "NOT_YET_RELEASED"),
                CheckOption("Hiato", "HIATUS"),
                CheckOption("Cancelado", "CANCELLED"),
            ),
        )

    private class DemographyFilter :
        Filter.Group<CheckOption>(
            "Demografia",
            listOf(
                CheckOption("Shounen", "SHOUNEN"),
                CheckOption("Shoujo", "SHOUJO"),
                CheckOption("Seinen", "SEINEN"),
                CheckOption("Josei", "JOSEI"),
            ),
        )

    // ============================= Utilities ==============================

    private fun formatTagName(key: String): String = TAG_TRANSLATIONS[key] ?: key.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }

    companion object {
        const val PREFIX_SEARCH = "id:"
        private const val API_URL = "https://api.taiyo.moe"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val DEFAULT_CONTENT_RATINGS = listOf("NORMAL", "SUGGESTIVE", "NSFW")

        private val SORT_OPTIONS = listOf(
            SortOption("Popularidade", "libraryCount", "desc"),
            SortOption("Atualizados recentemente", "updatedAt", "desc"),
            SortOption("Adicionados recentemente", "createdAt", "desc"),
            SortOption("Mais capítulos", "chapterCount", "desc"),
            SortOption("Título (A-Z)", "mainTitle", "asc"),
        )
        private val ALL_CONTENT_RATINGS = listOf("NORMAL", "SUGGESTIVE", "NSFW", "NSFL")

        private val DATE_FORMATTER by lazy {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ENGLISH).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
        }

        private val TAG_TRANSLATIONS = mapOf(
            "ACTION" to "Ação",
            "ADVENTURE" to "Aventura",
            "COMEDY" to "Comédia",
            "DRAMA" to "Drama",
            "ECCHI" to "Ecchi",
            "FANTASY" to "Fantasia",
            "HENTAI" to "Hentai",
            "HORROR" to "Horror",
            "MAHOU_SHOUJO" to "Mahou Shoujo",
            "MECHA" to "Mecha",
            "MUSIC" to "Música",
            "MYSTERY" to "Mistério",
            "PSYCHOLOGICAL" to "Psicológico",
            "ROMANCE" to "Romance",
            "SCI_FI" to "Sci-fi",
            "SLICE_OF_LIFE" to "Slice of Life",
            "SPORTS" to "Esportes",
            "SUPERNATURAL" to "Sobrenatural",
            "THRILLER" to "Thriller",
            "LONG_STRIP" to "Webtoon",
            "FULL_COLOR" to "Colorido",
            "ISEKAI" to "Isekai",
            "REINCARNATION" to "Reencarnação",
            "TIME_MANIPULATION" to "Viagem no Tempo",
            "OFFICE" to "Escritório",
            "SCHOOL_LIFE" to "Vida Escolar",
            "MARTIAL_ARTS" to "Artes Marciais",
            "HAREM" to "Harém",
            "HISTORICAL" to "Histórico",
            "TRAGEDY" to "Tragédia",
        )
    }
}
