package fr.guim.cinedoury.core.source.fake

import fr.guim.cinedoury.core.model.FilterOptions
import fr.guim.cinedoury.core.model.HomeExclusions
import fr.guim.cinedoury.core.model.ImageRef
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.ItemKind
import fr.guim.cinedoury.core.model.ItemQuery
import fr.guim.cinedoury.core.model.Library
import fr.guim.cinedoury.core.model.LibraryId
import fr.guim.cinedoury.core.model.MediaItem
import fr.guim.cinedoury.core.model.Page
import fr.guim.cinedoury.core.model.PageRequest
import fr.guim.cinedoury.core.model.PlaybackPreferences
import fr.guim.cinedoury.core.model.SearchText
import fr.guim.cinedoury.core.model.ServerInfo
import fr.guim.cinedoury.core.model.SmartPlay
import fr.guim.cinedoury.core.model.User
import fr.guim.cinedoury.core.model.UserData
import fr.guim.cinedoury.core.model.UserId
import fr.guim.cinedoury.core.source.Credentials
import fr.guim.cinedoury.core.source.LibrarySource
import fr.guim.cinedoury.core.source.ManageSource
import fr.guim.cinedoury.core.source.PlaybackSource
import fr.guim.cinedoury.core.source.QuickConnectRequest
import fr.guim.cinedoury.core.source.ServerAddress
import fr.guim.cinedoury.core.source.Session
import fr.guim.cinedoury.core.source.SourceConnector
import fr.guim.cinedoury.core.source.SourceException
import java.time.Instant
import java.time.LocalDate
import kotlin.time.Duration

/**
 * A source held in memory, for screen and logic tests: the screens are tested against it, never
 * against a real server (`SPEC.md` § 5).
 *
 * @param accounts user names and passwords; every account is a public user, unless listed in
 * [hiddenUsers].
 * @param serverAt the server that answers at an address, to simulate another server on the
 * same address.
 * @param nextUp what « À suivre » gives: the fake does not follow series.
 * @param extras items outside the lists of the libraries: seasons, episodes, people, collections,
 * trailers. Episodes and seasons are found by their [fr.guim.cinedoury.core.model.EpisodeInfo].
 * @param collections the items of each collection.
 * @param similar what [LibrarySource.similar] gives for an item.
 * @param trailers the local trailers of an item.
 * @param tags the tags of the items (F1, the seasonal rows): a filter on tags keeps those with one of them.
 */
class InMemorySource(
    private val server: ServerInfo = ServerInfo(id = "in-memory", name = "En mémoire", version = "12.3.0"),
    private val accounts: Map<String, String> = mapOf("admin" to "password"),
    libraries: List<Library> = emptyList(),
    private val contents: Map<LibraryId, List<MediaItem>> = emptyMap(),
    private val hiddenUsers: Set<String> = emptySet(),
    private val serverAt: (ServerAddress) -> ServerInfo = { server },
    private val exclusions: HomeExclusions = HomeExclusions(),
    private val nextUp: Map<LibraryId, List<MediaItem>> = emptyMap(),
    private val extras: List<MediaItem> = emptyList(),
    private val collections: Map<ItemId, List<ItemId>> = emptyMap(),
    private val similar: Map<ItemId, List<ItemId>> = emptyMap(),
    private val trailers: Map<ItemId, List<ItemId>> = emptyMap(),
    /** What each folder holds (fiches vides): its videos and its folders, by id. */
    private val folders: Map<ItemId, List<ItemId>> = emptyMap(),
    private val tags: Map<ItemId, Set<String>> = emptyMap(),
    var preferences: PlaybackPreferences = PlaybackPreferences(),
    /** Playback, shared by every session. */
    val playback: InMemoryPlayback = InMemoryPlayback(),
    /** Management (J6), shared by every session: what was deleted or changed applies everywhere. */
    val manage: InMemoryManage = InMemoryManage(),
) : SourceConnector {
    /** The libraries, in the order of the profile (J7: [LibrarySource.setLibraryOrder]). */
    var libraries: List<Library> = libraries
        private set

    private val inFolders: Set<ItemId> = folders.values.flatten().toSet()

    private val all: Map<ItemId, MediaItem> = (contents.values.flatten() + extras).associateBy { it.id }

    /** The items not deleted (J6). */
    private val items: Map<ItemId, MediaItem> get() = all.filterKeys { it !in manage.deleted }

    init {
        playback.lookup = { id -> items[id]?.mediaSources?.takeIf { it.isNotEmpty() } }
    }

    /** What the user changed (watched, favourite), over the data the items came with. */
    private val changes = mutableMapOf<ItemId, UserData>()

    /** Number of calls of each function of the libraries, by name, for tests that count requests. */
    val calls: MutableMap<String, Int> = mutableMapOf()

    private fun MediaItem.current(): MediaItem {
        val base = manage.changed[id] ?: this
        return changes[id]?.let { base.copy(userData = it) } ?: base
    }

    /** Addresses that do not answer. */
    val unreachable: MutableSet<ServerAddress> = mutableSetOf()

    var quickConnectEnabled: Boolean = true

    /** Tokens ended by [signOut]. */
    val revokedTokens: MutableSet<String> = mutableSetOf()

    private var nextCode = FIRST_CODE
    private val pending = mutableMapOf<String, String?>()

    fun user(name: String): User =
        User(id = UserId("id-$name"), name = name, isAdministrator = name == "admin", hasPassword = true)

    /** Simulates the user who types [code] on a phone where [username] is signed in. */
    fun approveQuickConnect(code: String, username: String) {
        val secret = pending.keys.single { it.removePrefix("secret-") == code }
        pending[secret] = username
    }

    /** The codes approved from this device (« Connecter un appareil », M1), with the user who did. */
    val authorizedCodes: MutableMap<String, String> = mutableMapOf()

    /** Every address a session was moved to ([LibrarySource.moveTo], M1), in order. */
    val moves: MutableList<ServerAddress> = mutableListOf()

    /** Simulates another device (a TV) that shows a Quick Connect code: the code to approve. */
    fun requestFromOtherDevice(): String {
        val code = (nextCode++).toString()
        pending["secret-$code"] = null
        return code
    }

    /** Simulates the server forgetting every pending Quick Connect request. */
    fun expireQuickConnect() {
        pending.clear()
    }

    private fun check(address: ServerAddress) {
        if (address in unreachable) throw SourceException.Unreachable()
    }

    /** Every address asked for its server info, in order, answered or not (S1). */
    val serverInfoCalls = mutableListOf<ServerAddress>()

    override suspend fun serverInfo(address: ServerAddress): ServerInfo {
        serverInfoCalls += address
        check(address)
        return serverAt(address)
    }

    override suspend fun publicUsers(address: ServerAddress): List<User> {
        check(address)
        return accounts.keys.filterNot { it in hiddenUsers }.map(::user)
    }

    override suspend fun quickConnectEnabled(address: ServerAddress): Boolean {
        check(address)
        return quickConnectEnabled
    }

    override suspend fun startQuickConnect(address: ServerAddress): QuickConnectRequest {
        check(address)
        if (!quickConnectEnabled) throw SourceException.QuickConnectDisabled()
        val code = (nextCode++).toString()
        val secret = "secret-$code"
        pending[secret] = null
        return QuickConnectRequest(code = code, secret = secret)
    }

    override suspend fun isQuickConnectApproved(address: ServerAddress, request: QuickConnectRequest): Boolean {
        check(address)
        if (request.secret !in pending) throw SourceException.QuickConnectExpired()
        return pending[request.secret] != null
    }

    override suspend fun signIn(address: ServerAddress, credentials: Credentials): Session {
        check(address)
        val username =
            when (credentials) {
                is Credentials.Password -> {
                    if (accounts[credentials.username] != credentials.password) {
                        throw SourceException.InvalidCredentials()
                    }
                    credentials.username
                }

                is Credentials.QuickConnect -> {
                    pending.remove(credentials.request.secret) ?: throw SourceException.QuickConnectExpired()
                }
            }
        return Session(
            server = address,
            serverId = serverAt(address).id,
            user = user(username),
            accessToken = "token-$username-${nextToken++}",
        )
    }

    private var nextToken = 1

    override suspend fun signOut(session: Session) {
        revokedTokens += session.accessToken
    }

    /** What the server now says of a user (a picture set after the sign-in, U12), by user id. */
    val usersNow: MutableMap<UserId, User> = mutableMapOf()

    /** The users read by [currentUser], in order. */
    val currentUserReads: MutableList<UserId> = mutableListOf()

    override suspend fun currentUser(session: Session): User {
        if (session.accessToken in revokedTokens) throw SourceException.Unauthorized()
        currentUserReads += session.user.id
        return usersNow[session.user.id] ?: session.user
    }

    override fun open(session: Session): LibrarySource = InMemoryLibrary(session)

    override fun imageUrl(server: ServerAddress, image: ImageRef, width: Int, height: Int): String =
        "$server/image/${image.itemId.value}/${image.type}?w=$width&h=$height&tag=${image.tag}"

    override fun userImageUrl(server: ServerAddress, user: User): String? =
        user.image?.let { "$server/user/${user.id.value}?tag=${it.tag}" }

    /** The diagnostic reports sent to the server (J7). */
    val diagnostics: MutableList<String> = mutableListOf()

    /** The name the device gave itself (J7). */
    var deviceName: String? = null
        private set

    override fun setDeviceName(name: String) {
        deviceName = name
    }

    private inner class InMemoryLibrary(override val session: Session) : LibrarySource {
        override val playback: PlaybackSource get() = this@InMemorySource.playback

        override val manage: ManageSource =
            this@InMemorySource.manage.Session(
                user = session.user,
                find = { id -> items[id]?.current() },
                pool = { library -> pool(library) },
                episodesOf = { series -> episodesOf(series) },
                checkSession = { checkSession() },
            )

        private fun checkSession() {
            check(session.server)
            if (session.accessToken in revokedTokens) throw SourceException.Unauthorized()
        }

        override suspend fun libraries(): List<Library> {
            checkSession()
            return libraries
        }

        override suspend fun homeExclusions(): HomeExclusions {
            checkSession()
            return exclusions
        }

        override suspend fun items(
            query: ItemQuery,
            page: PageRequest,
        ): Page<MediaItem> {
            val all = run(query)
            return Page(
                items = all.drop(page.startIndex).take(page.limit),
                startIndex = page.startIndex,
                totalCount = all.size,
            )
        }

        override suspend fun count(query: ItemQuery): Int = run(query).size

        /** The items of [query]: filters on what a [MediaItem] carries, then the sort. */
        private fun run(query: ItemQuery): List<MediaItem> {
            if (query.ids.isNotEmpty()) {
                checkSession()
                return query.ids.mapNotNull { items[it]?.current() }
            }
            val matching =
                pool(query.library)
                    .map { it.current() }
                    // Without kinds, the direct children of the library: not what a folder holds.
                    .filter { if (query.kinds.isEmpty()) it.id !in inFolders else it.kind in query.kinds }
                    .filter { InMemoryQueries.matches(it, query.filters) }
                    .filter { item ->
                        query.filters.tags.isEmpty() || tags[item.id].orEmpty().any { it in query.filters.tags }
                    }.filter { item ->
                        query.releasedBefore?.let { (item.premiereDate ?: return@filter false) <= it }
                            ?: true
                    }
            val sorted = InMemoryQueries.sort(matching, query.sort)
            return query.titleBelow?.let { below ->
                sorted.filter { InMemoryQueries.sortKey(it) < below.lowercase() }
            } ?: sorted
        }

        override suspend fun resume(
            library: LibraryId?,
            limit: Int,
        ): List<MediaItem> =
            pool(library)
                .filter { item -> item.userData?.let { !it.played && it.playbackPosition.isPositive() } == true }
                .sortedByDescending { it.userData?.lastPlayed ?: Instant.EPOCH }
                .take(limit)

        override suspend fun nextUp(
            library: LibraryId?,
            since: Instant?,
            limit: Int,
        ): List<MediaItem> {
            checkSession()
            val candidates = library?.let { nextUp[it].orEmpty() } ?: nextUp.values.flatten()
            return candidates
                .filter { item -> since == null || (item.userData?.lastPlayed ?: Instant.EPOCH) >= since }
                .take(limit)
        }

        override suspend fun latest(
            library: LibraryId,
            limit: Int,
        ): List<MediaItem> = pool(library).sortedByDescending { it.dateAdded ?: Instant.EPOCH }.take(limit)

        override suspend fun filterOptions(
            library: LibraryId,
            kinds: Set<ItemKind>,
        ): FilterOptions {
            val items = pool(library).filter { kinds.isEmpty() || it.kind in kinds }
            return FilterOptions(
                genres = items.flatMap { it.genres }.distinct().sorted(),
                years = items.mapNotNull { it.year }.distinct().sorted(),
                officialRatings = items.mapNotNull { it.officialRating }.distinct().sorted(),
            )
        }

        private fun count(name: String) {
            checkSession()
            calls[name] = (calls[name] ?: 0) + 1
        }

        override suspend fun itemIds(query: ItemQuery): List<ItemId> {
            count("itemIds")
            return run(query).map { it.id }
        }

        private fun episodesOf(series: ItemId): List<MediaItem> =
            items.values
                .filter { it.kind == ItemKind.Episode && it.episode?.seriesId == series }
                .sortedWith(compareBy({ it.episode?.seasonNumber }, { it.episode?.episodeNumber }))
                .map { it.current() }

        override suspend fun seasons(series: ItemId): List<MediaItem> {
            count("seasons")
            return items.values
                .filter { it.kind == ItemKind.Season && it.episode?.seriesId == series }
                .sortedBy { it.episode?.seasonNumber }
                .map { season ->
                    val episodes = episodesOf(series).filter { it.episode?.seasonId == season.id }
                    val unplayed = episodes.count { it.userData?.played != true }
                    season.current().let {
                        it.copy(
                            userData =
                                (it.userData ?: UserData(false, Duration.ZERO, 0, false)).copy(
                                    played = episodes.isNotEmpty() && unplayed == 0,
                                    unplayedCount = unplayed,
                                ),
                        )
                    }
                }
        }

        override suspend fun episodes(
            series: ItemId,
            season: ItemId?,
        ): List<MediaItem> {
            count("episodes")
            return episodesOf(series).filter { season == null || it.episode?.seasonId == season }
        }

        // The rules of the 1.0.6, over every episode: what Jellyfin's resume and next up give.
        override suspend fun seriesPlay(series: ItemId): SmartPlay? {
            count("seriesPlay")
            val episodes = episodesOf(series)
            return SmartPlay.of(episodes)?.takeIf { play ->
                play.resume || episodes.any { it.userData?.played != true }
            }
        }

        override suspend fun similar(
            item: ItemId,
            limit: Int,
        ): List<MediaItem> {
            count("similar")
            return similar[item].orEmpty().mapNotNull { items[it]?.current() }.take(limit)
        }

        override suspend fun collectionsOf(item: ItemId): List<MediaItem> {
            count("collectionsOf")
            return collections.filterValues { item in it }.keys.mapNotNull { items[it]?.current() }
        }

        override suspend fun collectionItems(collection: ItemId): List<MediaItem> {
            count("collectionItems")
            return collections[collection]
                .orEmpty()
                .mapNotNull { items[it]?.current() }
                .sortedWith(compareBy({ it.premiereDate ?: LocalDate.MAX }, { it.year }))
        }

        override suspend fun children(
            folder: ItemId,
            limit: Int,
        ): List<MediaItem> {
            count("children")
            return folders[folder].orEmpty().mapNotNull { items[it]?.current() }.take(limit)
        }

        override suspend fun filmography(person: ItemId): List<MediaItem> {
            count("filmography")
            return items.values
                .filter { item ->
                    item.kind in setOf(ItemKind.Movie, ItemKind.Series) &&
                        item.people.any { it.id == person }
                }.sortedByDescending { it.premiereDate ?: LocalDate.MIN }
                .map { it.current() }
        }

        override suspend fun localTrailers(item: ItemId): List<MediaItem> {
            count("localTrailers")
            return trailers[item].orEmpty().mapNotNull { items[it] }
        }

        override suspend fun setPlayed(
            item: ItemId,
            played: Boolean,
        ): UserData {
            count("setPlayed")
            val target = items[item] ?: throw SourceException.NotFound("item ${item.value}")
            val children =
                when (target.kind) {
                    ItemKind.Series -> {
                        episodesOf(item)
                    }

                    ItemKind.Season -> {
                        items.values.filter {
                            it.kind == ItemKind.Episode && it.episode?.seasonId == item
                        }
                    }

                    else -> {
                        emptyList()
                    }
                }
            (children + target).forEach { child ->
                val data = child.current().userData ?: UserData(false, Duration.ZERO, 0, false)
                changes[child.id] = data.copy(played = played, playbackPosition = Duration.ZERO)
            }
            return changes.getValue(item)
        }

        override suspend fun setFavorite(
            item: ItemId,
            favorite: Boolean,
        ): UserData {
            count("setFavorite")
            val target = items[item] ?: throw SourceException.NotFound("item ${item.value}")
            val data = target.current().userData ?: UserData(false, Duration.ZERO, 0, false)
            return data.copy(isFavorite = favorite).also { changes[item] = it }
        }

        override suspend fun setNotForMe(
            item: ItemId,
            excluded: Boolean,
        ): UserData {
            count("setNotForMe")
            val target = items[item] ?: throw SourceException.NotFound("item ${item.value}")
            val data = target.current().userData ?: UserData(false, Duration.ZERO, 0, false)
            return data.copy(likes = if (excluded) false else null).also { changes[item] = it }
        }

        override suspend fun clearProgress(item: ItemId): UserData {
            count("clearProgress")
            val target = items[item] ?: throw SourceException.NotFound("item ${item.value}")
            val data = target.current().userData ?: UserData(false, Duration.ZERO, 0, false)
            return data.copy(playbackPosition = Duration.ZERO).also { changes[item] = it }
        }

        override suspend fun playbackPreferences(): PlaybackPreferences {
            count("playbackPreferences")
            return preferences
        }

        override suspend fun setPlaybackPreferences(preferences: PlaybackPreferences) {
            checkSession()
            count("setPlaybackPreferences")
            this@InMemorySource.preferences = preferences
        }

        /** Where the calls of this session go: [moveTo] follows the network (M1). */
        var address: ServerAddress = session.server
            private set

        override fun moveTo(address: ServerAddress) {
            this.address = address
            moves += address
        }

        override suspend fun authorizeQuickConnect(code: String) {
            checkSession()
            check(address)
            if (!quickConnectEnabled) throw SourceException.QuickConnectDisabled()
            val secret = "secret-$code"
            if (secret !in pending) throw SourceException.QuickConnectExpired()
            pending[secret] = session.user.name
            authorizedCodes[code] = session.user.name
        }

        override suspend fun sendDiagnostic(report: String): String {
            checkSession()
            diagnostics += report
            return "upload_cine_doury_${diagnostics.size}.log"
        }

        override suspend fun setLibraryOrder(order: List<LibraryId>) {
            checkSession()
            count("setLibraryOrder")
            val all = this@InMemorySource.libraries
            this@InMemorySource.libraries =
                order.mapNotNull { id -> all.firstOrNull { it.id == id } } + all.filter { it.id !in order }
        }

        override suspend fun technicalItems(
            library: LibraryId,
            changedSince: Instant?,
            page: PageRequest,
        ): Page<MediaItem> {
            count("technicalItems")
            val pool = pool(library)
            val playable =
                (pool + pool.flatMap { if (it.kind == ItemKind.Series) episodesOf(it.id) else emptyList() })
                    .filter { it.kind == ItemKind.Movie || it.kind == ItemKind.Episode }
                    .filter { item -> changedSince == null || (item.dateAdded ?: Instant.EPOCH) >= changedSince }
                    .sortedBy { InMemoryQueries.sortKey(it) }
            return Page(playable.drop(page.startIndex).take(page.limit), page.startIndex, playable.size)
        }

        /** As Jellyfin does: every word of [term] starts a word of the name, accents and case aside. */
        override suspend fun search(
            term: String,
            kinds: Set<ItemKind>,
            limit: Int,
        ): List<MediaItem> {
            count("search")
            checkSession()
            val words = SearchText.words(term)
            if (words.isEmpty()) return emptyList()
            return items.values
                .map { it.current() }
                .filter { it.kind in kinds }
                .filter { item ->
                    val name = SearchText.words(item.title)
                    words.all { word -> name.any { it.startsWith(word) } }
                }.sortedBy { InMemoryQueries.sortKey(it) }
                .take(limit)
        }

        override suspend fun titles(
            library: LibraryId,
            changedSince: Instant?,
            page: PageRequest,
        ): Page<MediaItem> {
            count("titles")
            val titles =
                pool(library)
                    .filter { it.kind == ItemKind.Movie || it.kind == ItemKind.Series }
                    .filter { item -> changedSince == null || (item.dateAdded ?: Instant.EPOCH) >= changedSince }
                    .sortedBy { InMemoryQueries.sortKey(it) }
            return Page(titles.drop(page.startIndex).take(page.limit), page.startIndex, titles.size)
        }

        private fun pool(library: LibraryId?): List<MediaItem> {
            checkSession()
            return (
                library?.let { contents[it] ?: throw SourceException.NotFound("library ${it.value}") }
                    ?: contents.values.flatten()
            ).filter { it.id !in this@InMemorySource.manage.deleted }
                .map { it.current() }
        }

        override suspend fun item(id: ItemId): MediaItem {
            count("item")
            return items[id]?.current() ?: throw SourceException.NotFound("item ${id.value}")
        }
    }

    private companion object {
        const val FIRST_CODE = 482_913
    }
}
