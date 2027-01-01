package com.example.ui

import android.content.Context
import android.content.res.Configuration
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.R
import com.example.data.AppLanguage
import com.example.data.MatchHistoryRepository
import com.example.data.MesclaDatabase
import com.example.domain.GameModeId
import com.example.domain.MatchResult
import com.example.domain.PlayerScoreRow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
    fun `room database records and clears match history`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MesclaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = MatchHistoryRepository(db.matchHistoryDao())
            repo.record(
                MatchResult(
                    matchId = "test_m1",
                    mode = GameModeId.RUSH,
                    isCooperative = false,
                    winnerPlayerIds = listOf("p1"),
                    playerRows = listOf(PlayerScoreRow("p1", "Ali", 0, 0, 400)),
                    finishedAtEpochMs = 1_700_000_000_000L,
                    durationMs = 60_000L
                )
            )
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
}
