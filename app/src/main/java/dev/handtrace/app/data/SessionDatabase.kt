package dev.handtrace.app.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

/**
 * Recorded session metadata. Frames themselves are stored as an append-only JSONL file referenced
 * by [framesPath]: a recording can be long (tens of thousands of frames) and streaming frames to
 * disk keeps memory flat and preserves every raw observation even if the app is killed.
 */
@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey val id: String,
    val name: String,
    val description: String,
    val createdAtMs: Long,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
    val frameCount: Int,
    val validMeasurements: Int,
    val framesWithMeasurements: Int,
    val calibrationId: String?,
    val calibrationGrade: String?,
    val framesPath: String,
    val metadataJson: String,
    val notes: String = "",
)

@Dao
interface SessionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(session: SessionEntity)

    @Query("SELECT * FROM sessions ORDER BY startedAtMs DESC")
    fun observeAll(): Flow<List<SessionEntity>>

    @Query("SELECT * FROM sessions ORDER BY startedAtMs DESC")
    suspend fun all(): List<SessionEntity>

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun byId(id: String): SessionEntity?

    @Delete
    suspend fun delete(session: SessionEntity)

    @Query("DELETE FROM sessions WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Database(entities = [SessionEntity::class], version = 1, exportSchema = false)
abstract class SessionDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao

    companion object {
        @Volatile
        private var instance: SessionDatabase? = null

        fun get(context: Context): SessionDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                SessionDatabase::class.java,
                "handtrace-sessions.db",
            ).fallbackToDestructiveMigration().build().also { instance = it }
        }
    }
}
