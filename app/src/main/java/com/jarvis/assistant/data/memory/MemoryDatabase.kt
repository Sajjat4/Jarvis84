package com.jarvis.assistant.data.memory

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.jarvis.assistant.data.appintelligence.InstalledAppDao
import com.jarvis.assistant.data.appintelligence.InstalledAppEntity

@Database(
    entities = [
        MemoryEntity::class,
        TaskProjectEntity::class,
        LearnedInstructionEntity::class,
        InstalledAppEntity::class,
        PendingTaskEntity::class,
        TaskRecordEntity::class,
        ConversationTurnEntity::class
    ],
    version = 6,
    exportSchema = false
)
abstract class MemoryDatabase : RoomDatabase() {

    abstract fun memoryDao(): MemoryDao
    abstract fun taskProjectDao(): TaskProjectDao
    abstract fun learnedInstructionDao(): LearnedInstructionDao
    abstract fun installedAppDao(): InstalledAppDao
    abstract fun pendingTaskDao(): PendingTaskDao
    abstract fun taskRecordDao(): TaskRecordDao
    abstract fun conversationTurnDao(): ConversationTurnDao

    companion object {
        private const val DATABASE_NAME = "jarvis_memory.db"

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `installed_apps` (
                        `packageName` TEXT NOT NULL,
                        `appName` TEXT NOT NULL,
                        `normalizedName` TEXT NOT NULL,
                        `normalizedAliases` TEXT NOT NULL,
                        `launchActivity` TEXT,
                        `category` TEXT NOT NULL,
                        `versionName` TEXT NOT NULL,
                        `isInstalled` INTEGER NOT NULL,
                        `isLaunchable` INTEGER NOT NULL,
                        `lastUpdatedMs` INTEGER NOT NULL,
                        PRIMARY KEY(`packageName`)
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `pending_tasks` (
                        `taskId` TEXT NOT NULL,
                        `command` TEXT NOT NULL,
                        `intent` TEXT NOT NULL,
                        `parametersJson` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `status` TEXT NOT NULL,
                        `retryCount` INTEGER NOT NULL,
                        `lastError` TEXT NOT NULL,
                        `isIrreversible` INTEGER NOT NULL,
                        `requiresWifi` INTEGER NOT NULL,
                        `nextRetryAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`taskId`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_pending_tasks_status` ON `pending_tasks` (`status`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_pending_tasks_createdAt` ON `pending_tasks` (`createdAt`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `task_records` (
                        `taskId` TEXT NOT NULL,
                        `command` TEXT NOT NULL,
                        `intent` TEXT NOT NULL,
                        `parametersJson` TEXT NOT NULL,
                        `state` TEXT NOT NULL,
                        `verificationOutcome` TEXT NOT NULL,
                        `progressPercent` INTEGER NOT NULL,
                        `currentStep` TEXT NOT NULL,
                        `evidenceSummary` TEXT NOT NULL,
                        `evidenceJson` TEXT NOT NULL,
                        `errorMessage` TEXT,
                        `retryCount` INTEGER NOT NULL,
                        `maxRetries` INTEGER NOT NULL,
                        `requiresNetwork` INTEGER NOT NULL,
                        `isIrreversible` INTEGER NOT NULL,
                        `isDeduplicated` INTEGER NOT NULL,
                        `createdAtMs` INTEGER NOT NULL,
                        `updatedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`taskId`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_task_records_state` ON `task_records` (`state`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_task_records_updatedAtMs` ON `task_records` (`updatedAtMs`)")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `conversation_turns` (
                        `id` TEXT NOT NULL,
                        `sessionId` TEXT NOT NULL,
                        `source` TEXT NOT NULL,
                        `rawUserTranscript` TEXT NOT NULL,
                        `rawAssistantTranscript` TEXT NOT NULL,
                        `timestampMs` INTEGER NOT NULL,
                        `updatedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_conversation_turns_timestampMs` ON `conversation_turns` (`timestampMs`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_conversation_turns_sessionId` ON `conversation_turns` (`sessionId`)")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `installed_apps` ADD COLUMN `isSystemApp` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `installed_apps` ADD COLUMN `isEnabled` INTEGER NOT NULL DEFAULT 1")
            }
        }

        @Volatile
        private var instance: MemoryDatabase? = null

        fun getInstance(context: Context): MemoryDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    MemoryDatabase::class.java,
                    DATABASE_NAME
                )
                    .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
        }
    }
}
