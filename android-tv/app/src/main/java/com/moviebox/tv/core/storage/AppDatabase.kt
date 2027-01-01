package com.moviebox.tv.core.storage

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

@Entity(
    tableName = "watch_history",
    primaryKeys = ["provider", "subjectId"]
)
data class WatchHistoryEntity(
    val provider: String,
    val subjectId: String,
    val title: String,
    val year: String = "",
    val isSeries: Boolean = false,
    val season: Int = 0,
    val episode: Int = 0,
    val coverUrl: String = "",
    val progressSecs: Long = 0L,
    val durationSecs: Long = 0L,
    val completed: Boolean = false,
    val updatedAtMs: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "favorites",
    primaryKeys = ["provider", "subjectId"]
)
data class FavoriteEntity(
    val provider: String,
    val subjectId: String,
    val title: String,
    val year: String = "",
    val isSeries: Boolean = false,
    val coverUrl: String = "",
    val addedAtMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "livetv_favorites")
data class LiveTvFavoriteEntity(
    @PrimaryKey val channelId: String,
    val name: String,
    val logoUrl: String = "",
    val streamUrl: String = "",
    val groupTitle: String = "",
    val countryCode: String = "IN",
    val headersJson: String = "{}",
    val drmScheme: String = "",
    val drmLicenseUrl: String = "",
    val addedAtMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "http_cache")
data class HttpCacheEntity(
    @PrimaryKey val cacheKey: String,
    val payload: String,
    val storedAtMs: Long,
    val expiresAtMs: Long
)

@Dao
interface WatchHistoryDao {
    @Query("SELECT * FROM watch_history ORDER BY updatedAtMs DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 60): List<WatchHistoryEntity>

    @Query("SELECT * FROM watch_history WHERE completed = 0 AND progressSecs > 10 ORDER BY updatedAtMs DESC LIMIT :limit")
    suspend fun getContinueWatching(limit: Int = 25): List<WatchHistoryEntity>

    @Query("SELECT * FROM watch_history WHERE provider = :provider AND subjectId = :subjectId LIMIT 1")
    suspend fun get(provider: String, subjectId: String): WatchHistoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: WatchHistoryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<WatchHistoryEntity>)

    @Query("DELETE FROM watch_history WHERE provider = :provider AND subjectId = :subjectId")
    suspend fun delete(provider: String, subjectId: String)

    @Query("DELETE FROM watch_history")
    suspend fun clearAll()
}

@Dao
interface FavoriteDao {
    @Query("SELECT * FROM favorites ORDER BY addedAtMs DESC")
    suspend fun getAll(): List<FavoriteEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM favorites WHERE provider = :provider AND subjectId = :subjectId)")
    suspend fun isFavorite(provider: String, subjectId: String): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: FavoriteEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<FavoriteEntity>)

    @Query("DELETE FROM favorites WHERE provider = :provider AND subjectId = :subjectId")
    suspend fun delete(provider: String, subjectId: String)

    @Query("DELETE FROM favorites")
    suspend fun clearAll()
}

@Dao
interface LiveTvFavoriteDao {
    @Query("SELECT * FROM livetv_favorites ORDER BY addedAtMs DESC")
    suspend fun getAll(): List<LiveTvFavoriteEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM livetv_favorites WHERE channelId = :channelId)")
    suspend fun isFavorite(channelId: String): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: LiveTvFavoriteEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<LiveTvFavoriteEntity>)

    @Query("DELETE FROM livetv_favorites WHERE channelId = :channelId")
    suspend fun delete(channelId: String)

    @Query("DELETE FROM livetv_favorites")
    suspend fun clearAll()
}

@Dao
interface HttpCacheDao {
    @Query("SELECT * FROM http_cache WHERE cacheKey = :key LIMIT 1")
    suspend fun get(key: String): HttpCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entry: HttpCacheEntity)

    @Query("DELETE FROM http_cache WHERE expiresAtMs < :nowMs")
    suspend fun pruneExpired(nowMs: Long = System.currentTimeMillis())

    @Query("DELETE FROM http_cache")
    suspend fun clearAll()
}

@Database(
    entities = [
        WatchHistoryEntity::class,
        FavoriteEntity::class,
        LiveTvFavoriteEntity::class,
        HttpCacheEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun watchHistoryDao(): WatchHistoryDao
    abstract fun favoriteDao(): FavoriteDao
    abstract fun liveTvFavoriteDao(): LiveTvFavoriteDao
    abstract fun httpCacheDao(): HttpCacheDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "moviebox_tv.db"
                )
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }

        /**
         * Clamps cache TTL to any CloudFront `Expires=` or `Edge-Cache-Cookie` `exp=` timestamp
         * embedded in payload URLs so expired signed tokens are never served from cache.
         */
        fun clampExpiryMs(payload: String, defaultTtlMs: Long, nowMs: Long = System.currentTimeMillis()): Long {
            var expiry = nowMs + defaultTtlMs
            val expRegex = Regex("""(?:Expires=|exp=)(\d{10})""", RegexOption.IGNORE_CASE)
            for (match in expRegex.findAll(payload)) {
                val epochSec = match.groupValues[1].toLongOrNull() ?: continue
                val expMs = (epochSec - 60L) * 1000L
                if (expMs > nowMs && expMs < expiry) {
                    expiry = expMs
                }
            }
            return expiry
        }
    }
}
