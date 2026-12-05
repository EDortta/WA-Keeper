package br.com.wanotifkeeper

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "notifications",
    indices = [
        Index(value = ["fingerprint"], unique = true),
        Index(value = ["conversationKey"])
    ]
)
data class NotifEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sender: String,
    val text: String,
    val timestamp: Long,
    val packageName: String = "com.whatsapp",
    val imagePath: String? = null,
    val videoPath: String? = null,
    val audioPath: String? = null,
    val sourceType: String = "NOTIFICATION",
    val sourceRef: String? = null,
    val author: String? = null,
    val fingerprint: String? = null,
    val conversationKey: String? = null,
    val transcript: String? = null,
    val transcriptStatus: String = "NONE",
    val transcriptError: String? = null
)


@Entity(
    tableName = "transcription_runs",
    indices = [
        Index(value = ["notificationId"]),
        Index(value = ["method"]),
        Index(value = ["rating"])
    ]
)
data class TranscriptionRunEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val notificationId: Long,
    val method: String,
    val startedAt: Long,
    val elapsedMs: Long,
    val inferenceMs: Long,
    val audioDurationMs: Long,
    val transcriptChars: Int,
    val status: String,
    val error: String? = null,
    val rating: String? = null,
    val ratedAt: Long? = null
)

data class TranscriptionMethodStats(
    val method: String,
    val total: Int,
    val rated: Int,
    val incomprehensible: Int,
    val acceptable: Int,
    val good: Int,
    val excellent: Int,
    val meanElapsedMs: Double?,
    val meanInferenceMs: Double?,
    val meanRtf: Double?
)

@Entity(tableName = "memory_entities")
data class MemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val kind: String = "PERSON",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "entity_links",
    indices = [
        Index(value = ["entityId"]),
        Index(value = ["packageName", "sender"], unique = true)
    ]
)
data class EntityLinkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val entityId: Long,
    val packageName: String,
    val sender: String,
    val role: String = "CONVERSATION",
    val createdAt: Long = System.currentTimeMillis()
)

enum class RetentionMode { NEVER, CUSTOM, FOREVER }

@Entity(
    tableName = "conversation_bindings",
    primaryKeys = ["packageName", "conversationKey"]
)
data class ConversationBindingEntity(
    val packageName: String,
    val conversationKey: String,
    val sender: String,
    val isGroup: Boolean = false,
    val candidatePhones: String = "",
    val resolvedPhone: String? = null,
    val updatedAt: Long = System.currentTimeMillis()
) {
    val phones: List<String>
        get() = candidatePhones.split(',').map { it.trim() }.filter { it.isNotBlank() }
}

@Dao
interface ConversationBindingDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(binding: ConversationBindingEntity)

    @Query(
        "SELECT * FROM conversation_bindings " +
            "WHERE packageName = :packageName AND conversationKey = :conversationKey LIMIT 1"
    )
    suspend fun get(packageName: String, conversationKey: String): ConversationBindingEntity?

    @Query("SELECT * FROM conversation_bindings")
    suspend fun all(): List<ConversationBindingEntity>

    @Query(
        "SELECT COUNT(*) FROM conversation_bindings " +
            "WHERE packageName = :packageName AND sender = :sender"
    )
    suspend fun countByDisplayName(packageName: String, sender: String): Int
}

@Entity(tableName = "conversation_settings")
data class ConversationSettings(
    @PrimaryKey val sender: String,
    val mode: String = RetentionMode.CUSTOM.name,
    val durationMillis: Long = RetentionPolicy.DEFAULT_WINDOW_MS
) {
    val retentionMode: RetentionMode
        get() = runCatching { RetentionMode.valueOf(mode) }.getOrDefault(RetentionMode.CUSTOM)
}

@Dao
interface NotifDao {
    @Insert
    suspend fun insert(notif: NotifEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(notif: NotifEntity): Long

    @Query("SELECT EXISTS(SELECT 1 FROM notifications WHERE fingerprint = :fingerprint)")
    suspend fun hasFingerprint(fingerprint: String): Boolean

    @Query("UPDATE notifications SET imagePath = :path WHERE id = :id")
    suspend fun setImagePath(id: Long, path: String)

    @Query("UPDATE notifications SET videoPath = :path WHERE id = :id")
    suspend fun setVideoPath(id: Long, path: String)

    @Query("UPDATE notifications SET audioPath = :path WHERE id = :id")
    suspend fun setAudioPath(id: Long, path: String)

    @Query("UPDATE notifications SET transcriptStatus = 'RUNNING', transcriptError = NULL WHERE id = :id")
    suspend fun markTranscriptionRunning(id: Long)

    @Query("UPDATE notifications SET transcript = :text, transcriptStatus = 'DONE', transcriptError = NULL WHERE id = :id")
    suspend fun setTranscript(id: Long, text: String)

    @Query("UPDATE notifications SET transcriptStatus = 'ERROR', transcriptError = :error WHERE id = :id")
    suspend fun setTranscriptError(id: Long, error: String)

    @Query("UPDATE notifications SET audioPath = NULL WHERE sender = :sender")
    suspend fun clearAudioForSender(sender: String)

    @Query("SELECT audioPath FROM notifications WHERE audioPath IS NOT NULL")
    suspend fun allAudioPaths(): List<String>

    @Query("SELECT * FROM notifications ORDER BY timestamp DESC")
    fun allFlow(): Flow<List<NotifEntity>>

    @Query("SELECT * FROM notifications WHERE sender LIKE '%' || :q || '%' OR text LIKE '%' || :q || '%' ORDER BY timestamp DESC")
    fun searchFlow(q: String): Flow<List<NotifEntity>>

    @Query("SELECT * FROM notifications WHERE packageName = :pkg ORDER BY timestamp DESC")
    fun byPackageFlow(pkg: String): Flow<List<NotifEntity>>

    @Query("SELECT DISTINCT sender FROM notifications ORDER BY sender ASC")
    fun sendersFlow(): Flow<List<String>>

    @Query("SELECT DISTINCT sender FROM notifications WHERE packageName = :pkg ORDER BY sender ASC")
    suspend fun sendersByPackage(pkg: String): List<String>

    @Query("SELECT * FROM notifications WHERE sender = :sender ORDER BY timestamp DESC")
    fun bySenderFlow(sender: String): Flow<List<NotifEntity>>

    @Query("SELECT * FROM notifications WHERE sender = :sender AND packageName = :pkg ORDER BY timestamp ASC")
    fun conversationFlow(sender: String, pkg: String): Flow<List<NotifEntity>>

    @Query("SELECT * FROM notifications WHERE sender = :sender AND packageName = :pkg ORDER BY timestamp DESC LIMIT :limit")
    suspend fun lastNForSender(sender: String, pkg: String, limit: Int): List<NotifEntity>

    @Query("SELECT * FROM notifications WHERE id = :id")
    suspend fun byId(id: Long): NotifEntity?

    @Query("SELECT * FROM notifications WHERE id = :id")
    fun byIdFlow(id: Long): Flow<NotifEntity?>

    @Query("SELECT * FROM notifications")
    suspend fun getAll(): List<NotifEntity>

    @Query("SELECT imagePath FROM notifications WHERE imagePath IS NOT NULL")
    suspend fun allImagePaths(): List<String>

    @Query("SELECT videoPath FROM notifications WHERE videoPath IS NOT NULL")
    suspend fun allVideoPaths(): List<String>

    @Query("DELETE FROM notifications WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Query("DELETE FROM notifications WHERE sender = :sender")
    suspend fun deleteSender(sender: String)

    @Query("DELETE FROM notifications WHERE sender = :sender AND timestamp < :cutoff")
    suspend fun purgeSender(sender: String, cutoff: Long)

    @Query("DELETE FROM notifications WHERE timestamp < :cutoff AND sender NOT IN (:excluded)")
    suspend fun purgeDefault(cutoff: Long, excluded: List<String>)

    @Query("SELECT COUNT(*) FROM notifications")
    suspend fun count(): Int
}

@Dao
interface MemoryDao {
    @Insert
    suspend fun insertEntity(entity: MemoryEntity): Long

    @Update
    suspend fun updateEntity(entity: MemoryEntity)

    @Query("SELECT * FROM memory_entities WHERE id = :id")
    suspend fun entityById(id: Long): MemoryEntity?

    @Query("SELECT * FROM memory_entities ORDER BY name COLLATE NOCASE")
    fun entitiesFlow(): Flow<List<MemoryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLink(link: EntityLinkEntity): Long

    @Query("SELECT * FROM entity_links WHERE entityId = :entityId ORDER BY createdAt")
    suspend fun linksForEntity(entityId: Long): List<EntityLinkEntity>

    @Query("SELECT COUNT(*) FROM entity_links WHERE entityId = :entityId")
    suspend fun linkCount(entityId: Long): Int

    @Query("SELECT * FROM entity_links WHERE packageName = :packageName AND sender = :sender LIMIT 1")
    suspend fun linkForConversation(packageName: String, sender: String): EntityLinkEntity?

    @Query("SELECT entityId FROM entity_links WHERE packageName = :packageName AND sender = :sender")
    suspend fun entityIdsForConversation(packageName: String, sender: String): List<Long>

    @Query("SELECT * FROM entity_links WHERE role = :role")
    suspend fun linksByRole(role: String): List<EntityLinkEntity>

    @Query(
        """SELECT n.* FROM notifications n
           INNER JOIN entity_links l
             ON l.packageName = n.packageName AND l.sender = n.sender
           WHERE l.entityId = :entityId
             AND (:query = '' OR n.text LIKE '%' || :query || '%' OR n.transcript LIKE '%' || :query || '%' OR n.sender LIKE '%' || :query || '%')
           ORDER BY n.timestamp DESC
           LIMIT :limit"""
    )
    suspend fun contextForEntity(entityId: Long, query: String, limit: Int): List<NotifEntity>

    @Query("DELETE FROM entity_links WHERE entityId = :entityId AND packageName = :packageName AND sender = :sender")
    suspend fun unlink(entityId: Long, packageName: String, sender: String)

    @Query("DELETE FROM entity_links WHERE entityId = :entityId")
    suspend fun unlinkAll(entityId: Long)

    @Query("DELETE FROM memory_entities WHERE id = :entityId")
    suspend fun deleteEntity(entityId: Long)

    @Query("UPDATE entity_links SET entityId = :targetEntityId WHERE entityId = :sourceEntityId")
    suspend fun moveAllLinks(sourceEntityId: Long, targetEntityId: Long)
}


@Dao
interface TranscriptionRunDao {
    @Insert
    suspend fun insert(run: TranscriptionRunEntity): Long

    @Query("SELECT * FROM transcription_runs WHERE notificationId = :notificationId ORDER BY id DESC LIMIT 1")
    suspend fun latestForNotification(notificationId: Long): TranscriptionRunEntity?

    @Query("UPDATE transcription_runs SET rating = :rating, ratedAt = :ratedAt WHERE id = :runId")
    suspend fun rate(runId: Long, rating: String, ratedAt: Long)

    @Query(
        """SELECT method AS method,
                  COUNT(*) AS total,
                  SUM(CASE WHEN rating IS NOT NULL THEN 1 ELSE 0 END) AS rated,
                  SUM(CASE WHEN rating = 'INCOMPREHENSIBLE' THEN 1 ELSE 0 END) AS incomprehensible,
                  SUM(CASE WHEN rating = 'ACCEPTABLE' THEN 1 ELSE 0 END) AS acceptable,
                  SUM(CASE WHEN rating = 'GOOD' THEN 1 ELSE 0 END) AS good,
                  SUM(CASE WHEN rating = 'EXCELLENT' THEN 1 ELSE 0 END) AS excellent,
                  AVG(elapsedMs) AS meanElapsedMs,
                  AVG(inferenceMs) AS meanInferenceMs,
                  AVG(CASE WHEN audioDurationMs > 0 THEN CAST(inferenceMs AS REAL) / audioDurationMs ELSE NULL END) AS meanRtf
           FROM transcription_runs
           WHERE status = 'DONE'
           GROUP BY method
           ORDER BY method"""
    )
    suspend fun statsByMethod(): List<TranscriptionMethodStats>

    @Query("SELECT * FROM transcription_runs ORDER BY id DESC")
    suspend fun all(): List<TranscriptionRunEntity>
}

@Dao
interface SettingsDao {
    @Query("SELECT * FROM conversation_settings WHERE sender = :sender")
    suspend fun get(sender: String): ConversationSettings?

    @Query("SELECT * FROM conversation_settings")
    suspend fun getAll(): List<ConversationSettings>

    @Query("SELECT sender FROM conversation_settings")
    fun configuredSendersFlow(): Flow<List<String>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(settings: ConversationSettings)

    @Query("DELETE FROM conversation_settings WHERE sender = :sender")
    suspend fun delete(sender: String)
}

@Database(
    entities = [
        NotifEntity::class,
        ConversationSettings::class,
        ScheduledMessageEntity::class,
        MemoryEntity::class,
        EntityLinkEntity::class,
        TranscriptionRunEntity::class,
        ConversationBindingEntity::class
    ],
    version = 15,
    exportSchema = false
)
abstract class NotifDatabase : RoomDatabase() {
    abstract fun dao(): NotifDao
    abstract fun memory(): MemoryDao
    abstract fun settings(): SettingsDao
    abstract fun scheduled(): ScheduledMessageDao
    abstract fun transcriptionRuns(): TranscriptionRunDao
    abstract fun conversationBindings(): ConversationBindingDao

    companion object {
        @Volatile private var INSTANCE: NotifDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) { }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE notifications ADD COLUMN imagePath TEXT")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS conversation_settings (" +
                        "sender TEXT NOT NULL PRIMARY KEY, " +
                        "mode TEXT NOT NULL, " +
                        "durationMillis INTEGER NOT NULL)"
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE notifications ADD COLUMN audioPath TEXT")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS scheduled_messages (" +
                        "id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, " +
                        "packageName TEXT NOT NULL, " +
                        "sender TEXT NOT NULL, " +
                        "text TEXT NOT NULL, " +
                        "state TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL, " +
                        "claimedAt INTEGER, " +
                        "sentAt INTEGER, " +
                        "attempts INTEGER NOT NULL, " +
                        "lastError TEXT, " +
                        "nextAttemptAt INTEGER NOT NULL, " +
                        "triggerNotificationKey TEXT, " +
                        "triggeredAt INTEGER)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_scheduled_messages_conversation " +
                        "ON scheduled_messages (packageName, sender, state)"
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE scheduled_messages ADD COLUMN triggerType TEXT NOT NULL " +
                        "DEFAULT 'NEXT_INCOMING'"
                )
                db.execSQL("ALTER TABLE scheduled_messages ADD COLUMN scheduledAt INTEGER")
                db.execSQL("ALTER TABLE scheduled_messages ADD COLUMN mediaUri TEXT")
                db.execSQL("ALTER TABLE scheduled_messages ADD COLUMN mediaMimeType TEXT")
                db.execSQL("ALTER TABLE scheduled_messages ADD COLUMN mediaName TEXT")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_scheduled_messages_time " +
                        "ON scheduled_messages (triggerType, state, scheduledAt)"
                )
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE notifications ADD COLUMN sourceType TEXT NOT NULL DEFAULT 'NOTIFICATION'")
                db.execSQL("ALTER TABLE notifications ADD COLUMN sourceRef TEXT")
                db.execSQL("ALTER TABLE notifications ADD COLUMN author TEXT")
                db.execSQL("ALTER TABLE notifications ADD COLUMN fingerprint TEXT")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_notifications_fingerprint " +
                        "ON notifications (fingerprint)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS memory_entities (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "name TEXT NOT NULL, " +
                        "kind TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL, " +
                        "updatedAt INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS entity_links (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "entityId INTEGER NOT NULL, " +
                        "packageName TEXT NOT NULL, " +
                        "sender TEXT NOT NULL, " +
                        "role TEXT NOT NULL, " +
                        "createdAt INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_entity_links_entityId ON entity_links (entityId)")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_entity_links_packageName_sender " +
                        "ON entity_links (packageName, sender)"
                )
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE notifications ADD COLUMN conversationKey TEXT")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_notifications_conversationKey " +
                        "ON notifications (conversationKey)"
                )
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE scheduled_messages ADD COLUMN recipientPhone TEXT")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE notifications ADD COLUMN transcript TEXT")
                db.execSQL("ALTER TABLE notifications ADD COLUMN transcriptStatus TEXT NOT NULL DEFAULT 'NONE'")
                db.execSQL("ALTER TABLE notifications ADD COLUMN transcriptError TEXT")
            }
        }


        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS transcription_runs (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "notificationId INTEGER NOT NULL, " +
                        "method TEXT NOT NULL, " +
                        "startedAt INTEGER NOT NULL, " +
                        "elapsedMs INTEGER NOT NULL, " +
                        "inferenceMs INTEGER NOT NULL, " +
                        "audioDurationMs INTEGER NOT NULL, " +
                        "transcriptChars INTEGER NOT NULL, " +
                        "status TEXT NOT NULL, " +
                        "error TEXT, " +
                        "rating TEXT, " +
                        "ratedAt INTEGER)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_transcription_runs_notificationId " +
                        "ON transcription_runs (notificationId)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_transcription_runs_method " +
                        "ON transcription_runs (method)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_transcription_runs_rating " +
                        "ON transcription_runs (rating)"
                )
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS conversation_bindings (" +
                        "packageName TEXT NOT NULL, " +
                        "conversationKey TEXT NOT NULL, " +
                        "sender TEXT NOT NULL, " +
                        "isGroup INTEGER NOT NULL DEFAULT 0, " +
                        "candidatePhones TEXT NOT NULL DEFAULT '', " +
                        "updatedAt INTEGER NOT NULL, " +
                        "PRIMARY KEY(packageName, conversationKey))"
                )
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE scheduled_messages ADD COLUMN conversationKey TEXT")
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE conversation_bindings ADD COLUMN resolvedPhone TEXT")
            }
        }

        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE notifications ADD COLUMN videoPath TEXT")
            }
        }

        fun get(ctx: Context): NotifDatabase = INSTANCE ?: synchronized(this) {
            INSTANCE ?: Room.databaseBuilder(
                ctx.applicationContext,
                NotifDatabase::class.java,
                "wanotif.db"
            ).addMigrations(
                MIGRATION_1_2,
                MIGRATION_2_3,
                MIGRATION_3_4,
                MIGRATION_4_5,
                MIGRATION_5_6,
                MIGRATION_6_7,
                MIGRATION_7_8,
                MIGRATION_8_9,
                MIGRATION_9_10,
                MIGRATION_10_11,
                MIGRATION_11_12,
                MIGRATION_12_13,
                MIGRATION_13_14,
                MIGRATION_14_15
            ).build().also { INSTANCE = it }
        }
    }
}
