package com.homecloud.mobile.data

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
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "synced_files")
data class SyncedFileEntity(
    @PrimaryKey val localUri: String,
    val sha256: String,
    val sourceFolder: String,
    val fileName: String,
    val sizeBytes: Long,
    val dateTakenMs: Long,
    val cleanable: Boolean,
    val syncedAtMs: Long = System.currentTimeMillis()
)

@Dao
interface SyncedFileDao {
    @Query("SELECT * FROM synced_files WHERE localUri = :uri LIMIT 1")
    suspend fun findByUri(uri: String): SyncedFileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: SyncedFileEntity)

    @Query("SELECT * FROM synced_files WHERE cleanable = 1")
    fun observeCleanable(): Flow<List<SyncedFileEntity>>

    @Query("SELECT * FROM synced_files WHERE cleanable = 1")
    suspend fun getCleanable(): List<SyncedFileEntity>

    @Query("DELETE FROM synced_files WHERE localUri IN (:uris)")
    suspend fun deleteByUris(uris: List<String>)

    @Query("SELECT COUNT(*) FROM synced_files")
    fun observeTotalCount(): Flow<Int>
}

@Database(entities = [SyncedFileEntity::class], version = 1, exportSchema = false)
abstract class SyncedFileDb : RoomDatabase() {
    abstract fun syncedFiles(): SyncedFileDao

    companion object {
        @Volatile
        private var instance: SyncedFileDb? = null

        fun get(context: Context): SyncedFileDb =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    SyncedFileDb::class.java,
                    "homecloud_mobile.db"
                ).build().also { instance = it }
            }
    }
}
