package com.homecloud.tvbox.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import com.homecloud.shared.CloudFileDto
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "stored_files",
    indices = [Index(value = ["sha256"], unique = true)]
)
data class StoredFileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sha256: String,
    val phoneName: String,
    val sourceFolder: String,
    val fileName: String,
    val relativePath: String,
    val documentUri: String,
    val mimeType: String,
    val sizeBytes: Long,
    val dateTakenMs: Long,
    val uploadedAtMs: Long = System.currentTimeMillis()
) {
    fun toDto() = CloudFileDto(
        id = id,
        sha256 = sha256,
        phoneName = phoneName,
        sourceFolder = sourceFolder,
        fileName = fileName,
        relativePath = relativePath,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        dateTakenMs = dateTakenMs
    )
}

@Entity(tableName = "paired_devices")
data class PairedDeviceEntity(
    @PrimaryKey val authToken: String,
    val phoneName: String,
    val pairedAtMs: Long = System.currentTimeMillis(),
    val lastSyncMs: Long = 0
)

@Entity(tableName = "transfer_logs")
data class TransferLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampMs: Long = System.currentTimeMillis(),
    val phoneName: String,
    val message: String,
    val isError: Boolean = false
)

@Dao
interface StoredFileDao {
    @Query("SELECT sha256 FROM stored_files WHERE sha256 IN (:hashes)")
    suspend fun findExistingHashes(hashes: List<String>): List<String>

    @Query("SELECT * FROM stored_files WHERE sha256 = :sha256 LIMIT 1")
    suspend fun findByHash(sha256: String): StoredFileEntity?

    @Query("SELECT * FROM stored_files WHERE id = :id LIMIT 1")
    suspend fun findById(id: Long): StoredFileEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(file: StoredFileEntity): Long

    @Query("SELECT COUNT(*) FROM stored_files")
    fun observeCount(): Flow<Long>

    @Query("SELECT COUNT(*) FROM stored_files")
    suspend fun getCount(): Long

    @Query(
        """
        SELECT * FROM stored_files
        WHERE (:phone = '' OR phoneName = :phone)
          AND (:query = '' OR fileName LIKE '%' || :query || '%' OR relativePath LIKE '%' || :query || '%')
        ORDER BY dateTakenMs DESC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun search(phone: String, query: String, limit: Int, offset: Int): List<StoredFileEntity>

    @Query("SELECT DISTINCT phoneName FROM stored_files ORDER BY phoneName")
    suspend fun getDistinctPhones(): List<String>

    @Query(
        """
        SELECT COUNT(*) FROM stored_files
        WHERE (:phone = '' OR phoneName = :phone)
          AND (:query = '' OR fileName LIKE '%' || :query || '%' OR relativePath LIKE '%' || :query || '%')
        """
    )
    suspend fun searchCount(phone: String, query: String): Int
}

@Dao
interface PairedDeviceDao {
    @Query("SELECT * FROM paired_devices ORDER BY pairedAtMs DESC")
    fun observeAll(): Flow<List<PairedDeviceEntity>>

    @Query("SELECT * FROM paired_devices WHERE authToken = :token LIMIT 1")
    suspend fun findByToken(token: String): PairedDeviceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(device: PairedDeviceEntity)

    @Query("UPDATE paired_devices SET lastSyncMs = :timeMs WHERE authToken = :token")
    suspend fun updateLastSync(token: String, timeMs: Long)
}

@Dao
interface TransferLogDao {
    @Query("SELECT * FROM transfer_logs ORDER BY timestampMs DESC LIMIT 100")
    fun observeRecent(): Flow<List<TransferLogEntity>>

    @Insert
    suspend fun insert(log: TransferLogEntity)
}

@Database(
    entities = [StoredFileEntity::class, PairedDeviceEntity::class, TransferLogEntity::class],
    version = 1,
    exportSchema = false
)
abstract class BoxDatabase : RoomDatabase() {
    abstract fun storedFiles(): StoredFileDao
    abstract fun pairedDevices(): PairedDeviceDao
    abstract fun transferLogs(): TransferLogDao

    companion object {
        @Volatile
        private var instance: BoxDatabase? = null

        fun get(context: Context): BoxDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    BoxDatabase::class.java,
                    "homecloud_box.db"
                ).build().also { instance = it }
            }
    }
}
