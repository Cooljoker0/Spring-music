package com.example.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * Offline-first cached feeds (Top Charts, New Releases, Paginated Search snapshots).
 */
@Entity(tableName = "cached_feeds")
data class CachedFeedEntity(
    @PrimaryKey val feedKey: String,
    val category: String,
    val songsJson: String,
    val etag: String? = null,
    val page: Int = 1,
    val hasMore: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * Delta sync queue capturing only changed local records for WorkManager background sync.
 */
@Entity(tableName = "pending_sync_mutations")
data class PendingSyncMutationEntity(
    @PrimaryKey val entityKey: String, // e.g. "playlist:<id>", "liked:<id>"
    val entityType: String,            // "playlist_upsert", "playlist_delete", "liked_upsert", "liked_delete"
    val payloadJson: String,
    val dirtyAt: Long = System.currentTimeMillis(),
    val retryCount: Int = 0
)

@Dao
interface CachedFeedDao {
    @Query("SELECT * FROM cached_feeds WHERE feedKey = :feedKey LIMIT 1")
    fun observeFeed(feedKey: String): Flow<CachedFeedEntity?>

    @Query("SELECT * FROM cached_feeds WHERE feedKey = :feedKey LIMIT 1")
    suspend fun getFeed(feedKey: String): CachedFeedEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFeed(entity: CachedFeedEntity)

    @Query("DELETE FROM cached_feeds WHERE category = 'search' AND updatedAt < :cutoffMs")
    suspend fun clearExpiredSearches(cutoffMs: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun enqueueMutation(mutation: PendingSyncMutationEntity)

    @Query("SELECT * FROM pending_sync_mutations ORDER BY dirtyAt ASC")
    suspend fun getPendingMutations(): List<PendingSyncMutationEntity>

    @Query("DELETE FROM pending_sync_mutations WHERE entityKey = :entityKey")
    suspend fun deleteMutation(entityKey: String)

    @Query("UPDATE pending_sync_mutations SET retryCount = retryCount + 1 WHERE entityKey = :entityKey")
    suspend fun incrementRetry(entityKey: String)

    @Query("SELECT COUNT(*) FROM pending_sync_mutations")
    fun observePendingMutationCount(): Flow<Int>
}
