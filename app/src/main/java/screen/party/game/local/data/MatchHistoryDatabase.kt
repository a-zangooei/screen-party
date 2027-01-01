package screen.party.game.local.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import screen.party.game.local.domain.MatchResult
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "match_history")
data class MatchHistoryEntity(
    @PrimaryKey val matchId: String,
    val modeName: String,
    val isCooperative: Boolean,
    val winnerSummary: String,
    val topScore: Int,
    val playerCount: Int,
    val durationMs: Long,
    val finishedAtEpochMs: Long
)

@Dao
interface MatchHistoryDao {
    @Query("SELECT * FROM match_history ORDER BY finishedAtEpochMs DESC LIMIT 50")
    fun observeHistory(): Flow<List<MatchHistoryEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMatch(entity: MatchHistoryEntity): Long

    @Query("DELETE FROM match_history")
    suspend fun clearAll()
}

@Database(entities = [MatchHistoryEntity::class], version = 1, exportSchema = false)
abstract class MesclaDatabase : RoomDatabase() {
    abstract fun matchHistoryDao(): MatchHistoryDao

    companion object {
        @Volatile
        private var instance: MesclaDatabase? = null

        fun getInstance(context: Context): MesclaDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    MesclaDatabase::class.java,
                    "mescla_local.db"
                ).build().also { instance = it }
            }
        }
    }
}

class MatchHistoryRepository(private val dao: MatchHistoryDao) {
    val history: Flow<List<MatchHistoryEntity>> = dao.observeHistory()

    suspend fun record(result: MatchResult): Boolean {
        if (result.matchId.isBlank()) return false
        val winners = if (result.isCooperative) {
            "Co-op"
        } else {
            result.playerRows
                .filter { it.playerId in result.winnerPlayerIds }
                .joinToString(", ") { it.name }
                .ifBlank { "—" }
        }
        val topScore = if (result.isCooperative) {
            result.sharedScore
        } else {
            result.playerRows.firstOrNull()?.score ?: 0
        }
        val rowId = dao.insertMatch(
            MatchHistoryEntity(
                matchId = result.matchId,
                modeName = result.mode.name,
                isCooperative = result.isCooperative,
                winnerSummary = winners,
                topScore = topScore,
                playerCount = result.playerRows.size,
                durationMs = result.durationMs,
                finishedAtEpochMs = if (result.finishedAtEpochMs > 0L) result.finishedAtEpochMs else System.currentTimeMillis()
            )
        )
        return rowId != -1L
    }

    suspend fun clearAll() {
        dao.clearAll()
    }
}
