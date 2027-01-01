package screen.party.game.local.ui

import android.content.Context
import android.content.res.Configuration
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import screen.party.game.local.R
import screen.party.game.local.core.AppContainer
import screen.party.game.local.data.AppLanguage
import screen.party.game.local.data.MatchHistoryRepository
import screen.party.game.local.data.MesclaDatabase
import screen.party.game.local.domain.GameModeId
import screen.party.game.local.domain.MatchResult
import screen.party.game.local.domain.PlayerScoreRow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MesclaRobolectricTest {

    @Test
    fun `persian and english resources exist and match RTL rules`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val faConfig = Configuration(context.resources.configuration).apply {
            setLocale(Locale.forLanguageTag("fa"))
        }
        val enConfig = Configuration(context.resources.configuration).apply {
            setLocale(Locale.forLanguageTag("en"))
        }
        val faTitle = context.createConfigurationContext(faConfig).getString(R.string.app_name)
        val enTitle = context.createConfigurationContext(enConfig).getString(R.string.app_name)

        assertTrue(AppLanguage.PERSIAN.isRtl)
        assertTrue(!AppLanguage.ENGLISH.isRtl)
        assertEquals("Mescla Local", enTitle)
        assertTrue(faTitle.isNotBlank())
    }

    @Test
    fun `room database records deduplicates and clears match history`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MesclaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = MatchHistoryRepository(db.matchHistoryDao())
            val result = MatchResult(
                matchId = "test_m1",
                mode = GameModeId.RUSH,
                isCooperative = false,
                winnerPlayerIds = listOf("p1"),
                playerRows = listOf(PlayerScoreRow("p1", "Ali", 0, 0, 400)),
                finishedAtEpochMs = 1_700_000_000_000L,
                durationMs = 60_000L
            )
            assertTrue(repo.record(result))
            // Duplicate matchId must be ignored without overwriting or creating a second row.
            assertFalse(repo.record(result.copy(playerRows = listOf(PlayerScoreRow("p1", "Ali", 0, 0, 999)))))

            val rows = repo.history.first()
            assertEquals(1, rows.size)
            assertEquals("Ali", rows.first().winnerSummary)
            assertEquals(400, rows.first().topScore)

            repo.clearAll()
            assertTrue(repo.history.first().isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun `app container survives repeated lookup and shuts down cleanly on release`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val first = AppContainer.getInstance(context)
        val same = AppContainer.getInstance(context)
        assertSame(first, same)
        assertFalse(first.isShutDown())

        // Idempotent suspending shutdown closes resources cleanly.
        first.shutdownAndAwait()
        first.shutdownAndAwait()
        assertTrue(first.isShutDown())
        assertFalse(first.hostServer.isRunning.value)

        // Next lookup after shutdown produces a fresh active container.
        val next = AppContainer.getInstance(context)
        assertNotSame(first, next)
        assertFalse(next.isShutDown())
        next.shutdownAndAwait()
        AppContainer.releaseInstance()
    }

    @Test
    fun `package identity is screen party game local and mode strings exist in both locales`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("screen.party.game.local", context.packageName)

        val keyIds = listOf(
            R.string.app_name,
            R.string.mode_rush_name,
            R.string.mode_hold_name,
            R.string.mode_echo_name,
            R.string.mode_duel_name,
            R.string.game_host_disconnected_title,
            R.string.results_title
        )
        listOf("en", "fa").forEach { langTag ->
            val cfg = Configuration(context.resources.configuration).apply {
                setLocale(Locale.forLanguageTag(langTag))
            }
            val localized = context.createConfigurationContext(cfg)
            keyIds.forEach { id ->
                assertTrue(
                    "Missing localized string for id=$id in locale=$langTag",
                    localized.getString(id).isNotBlank()
                )
            }
        }
    }

    @Test
    fun `match history rejects blank matchId and orders newest matches first`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MesclaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = MatchHistoryRepository(db.matchHistoryDao())
            val blankResult = MatchResult(
                matchId = "   ",
                mode = GameModeId.ECHO,
                isCooperative = false,
                winnerPlayerIds = listOf("p1"),
                playerRows = listOf(PlayerScoreRow("p1", "Ali", 0, 0, 300)),
                finishedAtEpochMs = 1_700_000_000_000L,
                durationMs = 75_000L
            )
            assertFalse(repo.record(blankResult))

            val older = blankResult.copy(matchId = "m_old", mode = GameModeId.HOLD, isCooperative = true, sharedScore = 200, finishedAtEpochMs = 1_700_000_001_000L)
            val newer = blankResult.copy(matchId = "m_new", mode = GameModeId.DUEL, finishedAtEpochMs = 1_700_000_009_000L)
            assertTrue(repo.record(older))
            assertTrue(repo.record(newer))

            val rows = repo.history.first()
            assertEquals(listOf("m_new", "m_old"), rows.map { it.matchId })
            assertEquals(200, rows.last().topScore)
            assertEquals("Co-op", rows.last().winnerSummary)
        } finally {
            db.close()
        }
    }
}
