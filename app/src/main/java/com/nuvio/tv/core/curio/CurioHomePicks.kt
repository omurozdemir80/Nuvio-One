package com.nuvio.tv.core.curio

import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.repository.WatchProgressRepository
import com.nuvio.tv.core.profile.ProfileManager
import java.util.Calendar
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val CURIO_HOME_ADDON_ID = "curio"
private const val CURIO_HOME_PICK_LIMIT = 15
private const val CURIO_HOME_TASTE_THRESHOLD = 0.8f
private const val CURIO_HOME_DEBOUNCE_MS = 1_500L

/**
 * The kinds of Curio Home row. Movies and Series have a row for every mood; Documentaries and Anime
 * have one row each, since their moods are too hard to match.
 */
enum class CurioHomeType(val storageKey: String) {
    Movie("movie"),
    Series("series"),
    Documentary("documentary"),
    Anime("anime");

    /** Whether this kind has a row for each mood. */
    val hasMoods: Boolean get() = this == Movie || this == Series
}

/**
 * The Home key of the row for a kind and a mood. Its catalog id is the same key. A kind without moods
 * has one row, which is for For you.
 */
fun curioRowHomeKey(section: CurioHomeType, mood: CurioMood): String =
    if (section.hasMoods) "curio_home_${section.storageKey}_${mood.storageKey}"
    else "curio_home_${section.storageKey}"

/**
 * Whether a Curio row is named without a type suffix. Documentaries and anime are named by their kind
 * alone ("Curio - Anime"), since their rows mix films and series.
 */
fun isCurioTypelessRow(row: CatalogRow): Boolean =
    row.addonId == "curio" && (
        row.catalogId == curioRowHomeKey(CurioHomeType.Documentary, CurioMood.ForYou) ||
            row.catalogId == curioRowHomeKey(CurioHomeType.Anime, CurioMood.ForYou)
        )

/** Every Curio row key, in the order Curio settings lists them. */
internal fun curioAllRowKeys(): List<String> = CurioHomeType.entries.flatMap { section ->
    if (section.hasMoods) CurioMood.entries.map { mood -> curioRowHomeKey(section, mood) }
    else listOf(curioRowHomeKey(section, CurioMood.ForYou))
}

private val curioRowPairs: Map<String, Pair<CurioHomeType, CurioMood>> =
    CurioHomeType.entries
        .flatMap { section ->
            if (section.hasMoods) CurioMood.entries.map { mood -> curioRowHomeKey(section, mood) to (section to mood) }
            else listOf(curioRowHomeKey(section, CurioMood.ForYou) to (section to CurioMood.ForYou))
        }
        .toMap()

/** Whether a Home order key is one of Curio's rows. */
fun isCurioHomeKey(key: String): Boolean = key.startsWith("curio_home_")

/** The name a mood is given in Curio settings and on its Home row. */
internal fun CurioMood.homeRowTitle(): String = when (this) {
    CurioMood.ForYou -> "For you"
    CurioMood.FeelGood -> "Feel-good"
    CurioMood.Cozy -> "Cozy"
    CurioMood.Funny -> "Funny"
    CurioMood.Romantic -> "Romantic"
    CurioMood.Moving -> "Moving"
    CurioMood.Scary -> "Scary"
    CurioMood.Thriller -> "Thriller"
    CurioMood.Gritty -> "Gritty"
    CurioMood.MindBending -> "Mind-bending"
    CurioMood.Strange -> "Strange"
    CurioMood.HiddenGems -> "Hidden gems"
    CurioMood.Family -> "Family"
    CurioMood.International -> "International"
    CurioMood.Quick -> "Quick"
}

/** The name of a kind in Curio settings. */
internal fun CurioHomeType.homeRowTitle(): String = when (this) {
    CurioHomeType.Movie -> "Movies"
    CurioHomeType.Series -> "Series"
    CurioHomeType.Documentary -> "Documentaries"
    CurioHomeType.Anime -> "Anime"
}

/**
 * The name of a Curio Home row as Home and Reorder Home Catalogs show it, or null for a key that
 * isn't a Curio row. Movie rows are named for their mood alone; the others name their kind too.
 */
internal fun curioHomeRowName(key: String): String? {
    val (section, mood) = curioRowPairs[key] ?: return null
    return when (section) {
        CurioHomeType.Movie -> "Curio - ${mood.homeRowTitle()}"
        CurioHomeType.Series -> "Curio - ${mood.homeRowTitle()}"
        CurioHomeType.Documentary, CurioHomeType.Anime -> "Curio - ${section.homeRowTitle()}"
    }
}

/**
 * The Curio rows Home shows: one for each kind and mood the profile has switched on in Curio settings.
 * Each row is that mood's shelf from the Curio page, built from the catalogs Home has already loaded
 * and this profile's history, and rebuilt when either changes. Reorder Home Catalogs places them.
 */
@Singleton
class CurioHomePicks @Inject constructor(
    private val store: CurioStore,
    private val watchProgressRepository: WatchProgressRepository,
    private val catalogFeed: CurioCatalogFeed,
    private val tmdbRecommendations: CurioTmdbRecommendations,
    private val moodLists: CurioMoodLists,
    private val profileManager: ProfileManager,
) {
    /** The Home keys of the rows switched on in Curio settings, in the order they are listed there. */
    val homeRowKeys: StateFlow<List<String>> = store.homeRowKeys

    private val _rows = MutableStateFlow<List<CatalogRow>>(emptyList())

    /** The Curio rows for Home, in the order of [homeRowKeys]; empty while there is nothing to rank yet. */
    val rows: StateFlow<List<CatalogRow>> = _rows.asStateFlow()

    private var job: Job? = null

    /** Starts ranking once; later calls do nothing while it runs. */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch {
            combine(
                profileManager.activeProfileId,
                catalogFeed.rows,
                store.state,
                watchProgressRepository.allProgress,
            ) { _, rows, state, _ -> Triple(rows, state.reactions(), state.homeRowKeys()) }
                .debounce(CURIO_HOME_DEBOUNCE_MS)
                .collectLatest { (rows, reactions, keys) ->
                    val t0 = System.currentTimeMillis()
                    _rows.value = buildRows(rows, reactions, keys)
                    com.nuvio.tv.livetv.model.LiveTvLoadReport.add(
                        "Curio Home: ranked in ${System.currentTimeMillis() - t0} ms"
                    )
                }
        }
    }

    private suspend fun buildRows(
        rows: List<CatalogRow>,
        reactions: CurioReactions,
        keys: List<String>,
    ): List<CatalogRow> {
        if (keys.isEmpty()) {
            report("no rows switched on in Curio settings, so no Home rows")
            return emptyList()
        }
        // Curio's own row is never a source for Curio.
        val catalogs = rows.filterNot { it.addonId == CURIO_HOME_ADDON_ID }
        if (catalogs.isEmpty()) {
            report("no catalog rows loaded yet (${rows.size} in total), so nothing to rank")
            return emptyList()
        }

        val watchedMovies = runCatching { watchProgressRepository.observeWatchedMovieIds().first() }
            .getOrDefault(emptySet())
        val seeds = runCatching { watchProgressRepository.observeNextUpSeeds().first() }
            .getOrDefault(emptyList())
        val episodes = runCatching { watchProgressRepository.getWatchedShowEpisodes() }
            .getOrDefault(emptyMap())
        val allProgress = runCatching { watchProgressRepository.allProgress.first() }
            .getOrDefault(emptyList())
        val enough = allProgress.filter { it.progressPercentage >= CURIO_HOME_TASTE_THRESHOLD }

        val watched = seeds + enough.filter { p ->
            seeds.none { s -> s.contentId == p.contentId && s.season == p.season }
        }
        // A rating is a taste too: a title rated Love it or Like counts as history before it is watched.
        val rated = curioRatedHistory(catalogs, reactions, watched)
        val history = watched + rated
        if (history.isEmpty()) {
            val ratings = reactions.loved.size + reactions.liked.size
            report("no watch history or ratings yet to tell tastes from (next-up seeds ${seeds.size}, watched past ${(CURIO_HOME_TASTE_THRESHOLD * 100).toInt()}% ${enough.size}, rated $ratings with ${rated.size} in the loaded catalogs), so the rows stay empty")
            return emptyList()
        }

        val watchedKeys = watchedMovies.mapTo(HashSet()) { "movie:${it.trim().lowercase()}" } +
            episodes.keys.mapTo(HashSet()) { "series:${it.trim().lowercase()}" } +
            enough.mapTo(HashSet()) { progressKey(it) }
        val episodesWatched = episodes.entries.associate { (id, watched) ->
            id.trim().lowercase() to watched.size
        }

        val recommended = try {
            tmdbRecommendations.forHistory(history)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            report("TMDB recommendations failed (${error.javaClass.simpleName}); rows use the catalogs only")
            emptyMap()
        }
        val pools = withContext(Dispatchers.IO) { moodLists.pools() }
        val nowYear = Calendar.getInstance().get(Calendar.YEAR)

        // Each shelf set is worked out in one pass, so the rows on at once never repeat a title.
        // Documentaries and anime are filtered shelves, each its own pass, and only when switched on.
        suspend fun shelvesFor(filter: CurioFilter?): Map<CurioMood, CurioDeck> = withContext(Dispatchers.Default) {
            CurioDeckBuilder.buildShelves(
                catalogRows = catalogs,
                history = history,
                watchedKeys = watchedKeys,
                reactions = reactions,
                dismissed = reactions.hidden,
                nowYear = nowYear,
                episodesWatched = episodesWatched,
                recommendations = recommended,
                moodPools = pools,
                filter = filter,
                capped = false,
            )
        }
        val wanted = keys.mapNotNull { curioRowPairs[it] }
        val general = if (wanted.any { it.first == CurioHomeType.Movie || it.first == CurioHomeType.Series }) {
            shelvesFor(null)
        } else {
            emptyMap()
        }
        val documentary = if (wanted.any { it.first == CurioHomeType.Documentary }) {
            shelvesFor(CurioFilter.Documentary)
        } else {
            emptyMap()
        }
        val anime = if (wanted.any { it.first == CurioHomeType.Anime }) {
            shelvesFor(CurioFilter.Anime)
        } else {
            emptyMap()
        }

        val emptyRows = mutableListOf<String>()
        val built = keys.mapNotNull { key ->
            val (section, mood) = curioRowPairs[key] ?: return@mapNotNull null
            val deck = when (section) {
                CurioHomeType.Movie, CurioHomeType.Series -> general[mood]
                CurioHomeType.Documentary -> documentary[mood]
                CurioHomeType.Anime -> anime[mood]
            } ?: return@mapNotNull null
            // Movie rows hold films and Series rows hold series; anime is kept out of the Series row
            // by the same rule the Curio page uses, so it only appears in the Anime rows.
            val deckRows = when (section) {
                CurioHomeType.Movie -> deck.rowsFor(CurioKind.Movie)
                CurioHomeType.Series -> deck.rowsFor(CurioKind.Series)
                else -> deck.rowsFor(null)
            }
            val items = deckRows
                .asSequence()
                .flatMap { row -> row.picks.asSequence() }
                .map { it.item }
                .distinctBy { it.id }
                .take(CURIO_HOME_PICK_LIMIT)
                .toList()
            if (items.isEmpty()) {
                emptyRows += key
                return@mapNotNull null
            }
            val name = curioHomeRowName(key) ?: return@mapNotNull null

            CatalogRow(
                addonId = CURIO_HOME_ADDON_ID,
                addonName = "Curio",
                addonBaseUrl = "",
                catalogId = key,
                catalogName = name,
                type = if (section == CurioHomeType.Series) ContentType.SERIES else ContentType.MOVIE,
                items = items,
                hasMore = false,
            )
        }
        report(
            "rows ${built.size} of ${keys.size} filled" +
                (if (emptyRows.isEmpty()) "" else "; empty: ${emptyRows.joinToString()}") +
                " (catalogs ${catalogs.size}, history ${history.size}, TMDB picks ${recommended.size}, mood pools ${pools.size})"
        )
        return built
    }

    /** Says what Curio's Home rows are waiting on. Only logged when it changes, so it doesn't repeat. */
    private var lastReport: String? = null

    private fun report(line: String) {
        if (line == lastReport) return
        lastReport = line
        com.nuvio.tv.livetv.model.LiveTvLoadReport.add("Curio Home: $line")
    }

    private fun progressKey(p: WatchProgress): String {
        val kind = if (p.season != null) "series" else "movie"
        return "$kind:${p.contentId.trim().lowercase()}"
    }
}

/** The Home key of a Curio row: its catalog id is that key. */
internal fun CatalogRow.curioHomeKey(): String = catalogId

/**
 * Loved and liked titles as history entries, for those [history] does not already hold, so a rating
 * counts as taste before anything is watched. A rating has no watch record, so each one takes its name
 * and id from the loaded [catalogs] and a time of now (the rating's own time is not kept). A rated title
 * in no loaded catalog is skipped, since it has no genres to rank on.
 */
internal fun curioRatedHistory(
    catalogs: List<CatalogRow>,
    reactions: CurioReactions,
    history: List<WatchProgress>,
): List<WatchProgress> {
    val held = history.mapTo(HashSet()) { p ->
        val kind = if (p.season != null) "series" else "movie"
        "$kind:${p.contentId.trim().lowercase()}"
    }
    val wanted = (reactions.loved + reactions.liked).filter { it !in held }
    if (wanted.isEmpty()) return emptyList()
    val byKey = HashMap<String, MetaPreview>()
    catalogs.forEach { row ->
        row.items.forEach { item ->
            val kind = curioKindOf(item.type) ?: return@forEach
            byKey.putIfAbsent(CurioDeckBuilder.keyFor(kind, item.id), item)
        }
    }
    val now = System.currentTimeMillis()
    return wanted.mapNotNull { key ->
        val item = byKey[key] ?: return@mapNotNull null
        val isSeries = curioKindOf(item.type) == CurioKind.Series
        WatchProgress(
            contentId = item.id,
            contentType = if (isSeries) "series" else "movie",
            name = item.name,
            poster = item.poster,
            backdrop = item.background,
            logo = item.logo,
            videoId = item.id,
            season = null,
            episode = null,
            episodeTitle = null,
            position = 0L,
            duration = 0L,
            lastWatched = now,
        )
    }
}
