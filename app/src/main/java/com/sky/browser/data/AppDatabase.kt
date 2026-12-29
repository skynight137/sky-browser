package com.sky.browser.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.sky.browser.data.dao.*
import com.sky.browser.data.model.*

@Database(
    entities = [
        BrowserProfile::class,
        BrowserTab::class,
        Bookmark::class,
        HistoryItem::class,
        DownloadItem::class,
        SiteException::class,
        CustomShortcut::class,
        DismissedShortcut::class,
        UserScriptEntity::class,
        UserScriptValueEntity::class,
        SiteForceTextSelection::class,
        VisitedHost::class
    ],
    version = 13,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun profileDao(): ProfileDao
    abstract fun tabDao(): TabDao
    abstract fun bookmarkDao(): BookmarkDao
    abstract fun historyDao(): HistoryDao
    abstract fun shortcutDao(): ShortcutDao
    abstract fun dismissedShortcutDao(): DismissedShortcutDao
    abstract fun downloadDao(): DownloadDao
    abstract fun privacyDao(): PrivacyDao
    abstract fun userScriptDao(): UserScriptDao
    abstract fun forceTextSelectionDao(): ForceTextSelectionDao
    abstract fun visitedHostDao(): VisitedHostDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        internal val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE browser_profiles ADD COLUMN adBlockEnabled INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE browser_profiles ADD COLUMN blockThirdPartyCookies INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE browser_profiles ADD COLUMN backgroundPlayEnabled INTEGER NOT NULL DEFAULT 1")
            }
        }

        internal val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE browser_profiles ADD COLUMN fingerprintSeed INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE browser_profiles ADD COLUMN webRtcProtectionEnabled INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE browser_profiles ADD COLUMN proxyUrl TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE browser_profiles ADD COLUMN requireDeviceAuth INTEGER NOT NULL DEFAULT 0")
            }
        }

        internal val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `user_scripts` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, `code` TEXT NOT NULL, " +
                        "`enabled` INTEGER NOT NULL, `sourceUrl` TEXT NOT NULL, " +
                        "`dependencyCache` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `user_script_values` (" +
                        "`scriptId` INTEGER NOT NULL, `key` TEXT NOT NULL, " +
                        "`jsonValue` TEXT NOT NULL, PRIMARY KEY(`scriptId`, `key`))"
                )
            }
        }

        internal val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Site exceptions become per-profile. Existing rows belonged to
                // the (previously global) whitelist, so they move to the
                // default profile instead of leaking into every profile.
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `site_adblock_exceptions_new` (" +
                        "`profileId` TEXT NOT NULL DEFAULT 'default_personal', " +
                        "`domain` TEXT NOT NULL, " +
                        "`isAdBlockDisabled` INTEGER NOT NULL, " +
                        "`addedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`profileId`, `domain`))"
                )
                db.execSQL(
                    "INSERT OR REPLACE INTO `site_adblock_exceptions_new` " +
                        "(`profileId`, `domain`, `isAdBlockDisabled`, `addedAt`) " +
                        "SELECT 'default_personal', `domain`, `isAdBlockDisabled`, `addedAt` " +
                        "FROM `site_adblock_exceptions`"
                )
                db.execSQL("DROP TABLE `site_adblock_exceptions`")
                db.execSQL(
                    "ALTER TABLE `site_adblock_exceptions_new` RENAME TO `site_adblock_exceptions`"
                )
            }
        }

        internal val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE browser_profiles ADD COLUMN antiFingerprintingEnabled INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE browser_profiles ADD COLUMN authCompatExceptionsEnabled INTEGER NOT NULL DEFAULT 1")
            }
        }

        internal val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE browser_profiles ADD COLUMN hardwareNoiseEnabled INTEGER NOT NULL DEFAULT 0")
            }
        }

        internal val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE browser_profiles ADD COLUMN forceTextSelectionEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `site_force_text_selection` (" +
                        "`profileId` TEXT NOT NULL, `domain` TEXT NOT NULL, " +
                        "`enabled` INTEGER NOT NULL, `addedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`profileId`, `domain`))"
                )
            }
        }

        internal val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `visited_hosts` (" +
                        "`profileId` TEXT NOT NULL, `host` TEXT NOT NULL, " +
                        "`lastVisitedAt` INTEGER NOT NULL, `visitCount` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`profileId`, `host`))"
                )
                // Backfill from existing history so bundle export finds
                // cookies for hosts visited before v12 existed.
                db.execSQL(
                    "INSERT OR IGNORE INTO visited_hosts (profileId, host, lastVisitedAt, visitCount) " +
                        "SELECT profileId, " +
                        "LOWER(SUBSTR(SUBSTR(url, INSTR(url, '://') + 3), 1, " +
                        "CASE WHEN INSTR(SUBSTR(url, INSTR(url, '://') + 3), '/') > 0 " +
                        "THEN INSTR(SUBSTR(url, INSTR(url, '://') + 3), '/') - 1 " +
                        "ELSE LENGTH(SUBSTR(url, INSTR(url, '://') + 3)) END)), " +
                        "MAX(visitedAt), COUNT(*) FROM history_entries " +
                        "WHERE url LIKE 'http://%' OR url LIKE 'https://%' " +
                        "GROUP BY profileId, 2"
                )
            }
        }

        internal val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE browser_profiles ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE browser_profiles ADD COLUMN groupName TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE browser_profiles ADD COLUMN lastUsedAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "lightweight_browser.db"
                )
                    .addMigrations(MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13)
                    .fallbackToDestructiveMigration()
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
