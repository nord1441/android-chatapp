package uk.nordtek.characterchat.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

// Version 3 adds the pull bookkeeping columns of backup_state (see MIGRATION_2_3).
// Version 2 adds session syncId, message seq and the backup_state table (see MIGRATION_1_2).
@Database(entities = [CharacterEntity::class, SessionEntity::class, MessageEntity::class, AttachmentEntity::class, McpServerEntity::class, PendingOpEntity::class, BackupStateEntity::class], version = 3, exportSchema = true)
abstract class AppDatabase : RoomDatabase() {
    abstract fun characterDao(): CharacterDao
    abstract fun chatDao(): ChatDao
    abstract fun mcpServerDao(): McpServerDao
    abstract fun pendingOpDao(): PendingOpDao
    abstract fun backupStateDao(): BackupStateDao

    companion object {
        @Volatile private var instance: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext, AppDatabase::class.java, "characterchat.db",
            ).addMigrations(MIGRATION_1_2, MIGRATION_2_3).build().also { instance = it }
        }
    }
}

/**
 * Adds sessions.syncId/restoredFromSyncId, messages.seq and backup_state.
 * minSdk 29 ships SQLite 3.22, which has no window functions, so seq is backfilled with a correlated subquery
 * instead of ROW_NUMBER() OVER (...).
 */
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE sessions ADD COLUMN syncId TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE sessions ADD COLUMN restoredFromSyncId TEXT")
        db.execSQL(
            "UPDATE sessions SET syncId = lower(substr(hex(randomblob(4)),1,8) || '-' || substr(hex(randomblob(2)),1,4) || '-4' || " +
                "substr(hex(randomblob(2)),1,3) || '-' || substr('89ab', 1 + (abs(random()) % 4), 1) || " +
                "substr(hex(randomblob(2)),1,3) || '-' || hex(randomblob(6)))",
        )
        db.execSQL("ALTER TABLE messages ADD COLUMN seq INTEGER NOT NULL DEFAULT 0")
        db.execSQL(
            "UPDATE messages SET seq = (SELECT COUNT(*) FROM messages m2 WHERE m2.sessionId = messages.sessionId " +
                "AND (m2.createdAt < messages.createdAt OR (m2.createdAt = messages.createdAt AND m2.id < messages.id)))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `backup_state` (`sessionId` INTEGER NOT NULL, `pageId` TEXT, `databaseId` TEXT, " +
                "`writtenSeq` INTEGER NOT NULL, `attempts` INTEGER NOT NULL, `status` TEXT NOT NULL, `lastError` TEXT, " +
                "PRIMARY KEY(`sessionId`))",
        )
    }
}

/** Adds backup_state.knownUpdated / rejectedUpdated / knownCount (catch-up sync bookkeeping). */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE backup_state ADD COLUMN knownUpdated INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE backup_state ADD COLUMN rejectedUpdated INTEGER NOT NULL DEFAULT -1")
        db.execSQL("ALTER TABLE backup_state ADD COLUMN knownCount INTEGER NOT NULL DEFAULT 0")
    }
}
