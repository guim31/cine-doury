package fr.guim.cinedoury.core.data.db

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import fr.guim.cinedoury.core.data.home.HomeRepository
import fr.guim.cinedoury.core.data.home.ProfileKey
import fr.guim.cinedoury.core.data.library.LibraryIconRepository
import fr.guim.cinedoury.core.data.search.SearchRepository
import fr.guim.cinedoury.core.data.tracks.SeriesTracksRepository
import fr.guim.cinedoury.core.model.ItemId
import fr.guim.cinedoury.core.model.LibraryId
import fr.guim.cinedoury.core.model.SeriesTracks
import fr.guim.cinedoury.core.model.TrackTraits
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Each migration from the exported schemas (`core/data/schemas/`): a database created as the
 * previous version wrote it, with data, opened by the current version. Room checks at opening that
 * the migrated tables are exactly those of the current entities.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CineDatabaseMigrationTest {
    private val context = RuntimeEnvironment.getApplication()

    /** The tables of [version] as Room created them, from its exported schema. */
    private fun create(
        name: String,
        version: Int,
    ): SQLiteDatabase {
        val file =
            context.getDatabasePath(name).also {
                it.parentFile?.mkdirs()
                it.delete()
            }
        val schema =
            JSONObject(
                File("schemas/${CineDatabase::class.java.name}/$version.json").readText(),
            ).getJSONObject("database")
        val database = SQLiteDatabase.openOrCreateDatabase(file, null)
        val entities = schema.getJSONArray("entities")
        for (index in 0 until entities.length()) {
            val entity = entities.getJSONObject(index)
            val table = entity.getString("tableName")
            database.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
            // The indices of the table (from version 2 on).
            val indices = entity.optJSONArray("indices") ?: JSONArray()
            for (position in 0 until indices.length()) {
                database.execSQL(
                    indices.getJSONObject(position).getString("createSql").replace("\${TABLE_NAME}", table),
                )
            }
        }
        val setup = schema.getJSONArray("setupQueries")
        for (index in 0 until setup.length()) database.execSQL(setup.getString(index))
        database.version = version
        return database
    }

    @Test
    fun `version 1 of J1 keeps its servers and profiles in version 2`() =
        runTest {
            create("migration-1.db", 1).use { v1 ->
                v1.execSQL(
                    "INSERT INTO servers (id, name, version, local_address, remote_address, added_at) " +
                        "VALUES ('home', 'Maison', '12.3.0', 'http://192.0.2.10:8096', NULL, 1)",
                )
                v1.execSQL(
                    "INSERT INTO profiles (server_id, user_id, name, is_administrator, image_tag, is_public, " +
                        "encrypted_token, pin_hash, last_used_at) " +
                        "VALUES ('home', 'u1', 'Camille', 1, NULL, 1, 'x', NULL, NULL)",
                )
            }
            val database = Room.databaseBuilder(context, CineDatabase::class.java, "migration-1.db").build()
            try {
                assertEquals("Maison", database.servers().get("home")?.name)
                assertEquals("Camille", database.profiles().get("home", "u1")?.name)
                // The new tables are there and empty.
                val home = HomeRepository(database.homeCache(), database.preferences())
                assertEquals(emptyMap(), home.rows(ProfileKey("home", "u1")).first())
            } finally {
                database.close()
            }
        }

    @Test
    fun `version 2 of J2 keeps its preferences in version 3, with an empty index`() =
        runTest {
            create("migration-2.db", 2).use { v2 ->
                v2.execSQL(
                    "INSERT INTO rail_hidden (server_id, user_id, library_id) VALUES ('home', 'u1', 'films')",
                )
            }
            val database = Room.databaseBuilder(context, CineDatabase::class.java, "migration-2.db").build()
            try {
                val home = HomeRepository(database.homeCache(), database.preferences())
                assertEquals(setOf(LibraryId("films")), home.railHidden(ProfileKey("home", "u1")).first())
                assertEquals(0, database.index().count("home", "films"))
                assertEquals(emptyMap(), LibraryIconRepository(database.index()).chosen("home").first())
            } finally {
                database.close()
            }
        }

    @Test
    fun `version 3 of J3 keeps its index in version 4, with an empty title index and no recent search`() =
        runTest {
            create("migration-3.db", 3).use { v3 ->
                v3.execSQL(
                    "INSERT INTO library_icons (server_id, library_id, icon) VALUES ('home', 'films', 'Kids')",
                )
            }
            val database = Room.databaseBuilder(context, CineDatabase::class.java, "migration-3.db").build()
            try {
                assertEquals("Kids", database.index().icon("home", "films"))
                assertEquals(0, database.search().count("home", "u1", "films"))
                val search = SearchRepository(database.search())
                assertEquals(emptyList(), search.recent(ProfileKey("home", "u1")).first())
            } finally {
                database.close()
            }
        }

    @Test
    fun `version 4 keeps its title index in version 5, with no track chosen for any series`() =
        runTest {
            create("migration-4.db", 4).use { v4 ->
                v4.execSQL(
                    "INSERT INTO library_icons (server_id, library_id, icon) VALUES ('home', 'series', 'Shows')",
                )
            }
            val database = Room.databaseBuilder(context, CineDatabase::class.java, "migration-4.db").build()
            try {
                assertEquals("Shows", database.index().icon("home", "series"))
                val tracks = SeriesTracksRepository(database.seriesTracks())
                val profile = ProfileKey("home", "u1")
                assertEquals(null, tracks.get(profile, ItemId("marees")))
                // A choice of audio, then of subtitles: both stay, by language and nature (W).
                tracks.rememberAudio(profile, ItemId("marees"), TrackTraits("eng"))
                tracks.rememberSubtitles(profile, ItemId("marees"), TrackTraits("fra", forced = true))
                assertEquals(
                    SeriesTracks(TrackTraits("eng"), subtitlesChosen = true, TrackTraits("fra", forced = true)),
                    tracks.get(profile, ItemId("marees")),
                )
                tracks.rememberSubtitles(profile, ItemId("marees"), null)
                assertEquals(
                    SeriesTracks(TrackTraits("eng"), subtitlesChosen = true, subtitles = null),
                    tracks.get(profile, ItemId("marees")),
                )
                // The server forgotten: its choices go.
                tracks.clear("home", null)
                assertEquals(null, tracks.get(profile, ItemId("marees")))
            } finally {
                database.close()
            }
        }

    @Test
    fun `version 5 drops its title index in version 6, now per profile, and keeps the recent searches`() =
        runTest {
            create("migration-5.db", 5).use { v5 ->
                v5.execSQL(
                    """
                    INSERT INTO search_titles (server_id, item_id, library_id, kind, title, original_title,
                    sort_title, year, date_added, `primary`, backdrop, indexed_at)
                    VALUES ('home', 'adult', 'films', 'Movie', 'Pour les grands', NULL, NULL, 2001, NULL, NULL, NULL, 1)
                    """.trimIndent(),
                )
                v5.execSQL(
                    "INSERT INTO search_state (server_id, library_id, synced_at, full_sync_at) " +
                        "VALUES ('home', 'films', 1, 1)",
                )
                v5.execSQL(
                    "INSERT INTO recent_searches (server_id, user_id, normalized, text, used_at) " +
                        "VALUES ('home', 'u1', 'phare', 'Phare', 1)",
                )
            }
            val database = Room.databaseBuilder(context, CineDatabase::class.java, "migration-5.db").build()
            try {
                // Filled by whichever profile was open: dropped, each profile fills its own (U8).
                assertEquals(0, database.search().count("home", "", "films"))
                assertEquals(null, database.search().state("home", "", "films"))
                assertEquals(
                    listOf("Phare"),
                    SearchRepository(database.search()).recent(ProfileKey("home", "u1")).first(),
                )
            } finally {
                database.close()
            }
        }

    @Test
    fun `version 6 keeps the cards of the home in version 7, with no Pas pour moi yet`() =
        runTest {
            create("migration-6.db", 6).use { v6 ->
                v6.execSQL(
                    "INSERT INTO cached_items (server_id, user_id, item_id, kind, title, genres, played, " +
                        "position_ms, play_count, favorite) " +
                        "VALUES ('home', 'u1', 'phare', 'Movie', 'Le Phare', '', 0, 0, 0, 0)",
                )
                v6.execSQL(
                    "INSERT INTO home_row_items (server_id, user_id, row_key, position, item_id) " +
                        "VALUES ('home', 'u1', 'latest:films', 0, 'phare')",
                )
            }
            val database = Room.databaseBuilder(context, CineDatabase::class.java, "migration-6.db").build()
            try {
                val home = HomeRepository(database.homeCache(), database.preferences())
                val card =
                    home
                        .rows(ProfileKey("home", "u1"))
                        .first()
                        .getValue("latest:films")
                        .single()
                assertEquals("Le Phare", card.title)
                assertEquals(null, card.userData?.likes)
            } finally {
                database.close()
            }
        }

    @Test
    fun `the exported schema is the one of the code`() {
        val latest =
            File("schemas/${CineDatabase::class.java.name}").listFiles().orEmpty().maxOf {
                it.nameWithoutExtension.toInt()
            }
        assertEquals(7, latest, "export the schema of the new version (CineDatabase.version)")
    }

    @Test
    fun `a database of a later version (rollback release) is made anew instead of failing at start`() =
        runTest {
            create("downgrade.db", 5).use { later ->
                later.execSQL(
                    "INSERT INTO servers (id, name, version, local_address, remote_address, added_at) " +
                        "VALUES ('home', 'Maison', '12.3.0', 'http://192.0.2.10:8096', NULL, 1)",
                )
                // As a later release would leave it: a version this code does not know.
                later.version = 99
            }
            val database = CineDatabase.open(context, "downgrade.db")
            try {
                assertEquals(null, database.servers().get("home"))
                assertTrue(database.openHelper.readableDatabase.version < 99)
            } finally {
                database.close()
            }
        }
}
