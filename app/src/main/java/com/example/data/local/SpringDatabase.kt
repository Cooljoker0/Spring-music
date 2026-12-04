package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        SavedSongEntity::class,
        UserPlaylistEntity::class,
        SongPlayHistoryEntity::class,
        UserTasteProfileEntity::class,
        RecommendationFeedbackEntity::class,
        CachedRecommendationEntity::class,
        CachedFeedEntity::class,
        PendingSyncMutationEntity::class
    ],
    version = 4,
    exportSchema = false
)
abstract class SpringDatabase : RoomDatabase() {
    abstract fun songDao(): SongDao
    abstract fun playlistDao(): PlaylistDao
    abstract fun recommendationDao(): RecommendationDao
    abstract fun cachedFeedDao(): CachedFeedDao

    companion object {
        @Volatile
        private var INSTANCE: SpringDatabase? = null

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `cached_feeds` (
                        `feedKey` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `songsJson` TEXT NOT NULL,
                        `etag` TEXT,
                        `page` INTEGER NOT NULL,
                        `hasMore` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`feedKey`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `pending_sync_mutations` (
                        `entityKey` TEXT NOT NULL,
                        `entityType` TEXT NOT NULL,
                        `payloadJson` TEXT NOT NULL,
                        `dirtyAt` INTEGER NOT NULL,
                        `retryCount` INTEGER NOT NULL,
                        PRIMARY KEY(`entityKey`)
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `saved_songs` ADD COLUMN `language` TEXT NOT NULL DEFAULT ''")
            }
        }

        fun getInstance(context: Context): SpringDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    SpringDatabase::class.java,
                    "spring_music.db"
                )
                    .addMigrations(MIGRATION_2_3, MIGRATION_3_4)
                    .build()
                    .also {
                        INSTANCE = it
                    }
            }
        }
    }
}
