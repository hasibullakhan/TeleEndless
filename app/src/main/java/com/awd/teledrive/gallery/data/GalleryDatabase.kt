package com.awd.teledrive.gallery.data

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Gallery Backup's own per-account database, kept apart from the Drive database so Gallery items
 * can never show up in (or change) Drive lists, search, starred, trash or the cloud manifest.
 */
@Database(entities = [GalleryQueueEntity::class, GalleryRemoteEntity::class, GalleryTrashEntity::class], version = 3, exportSchema = true)
abstract class GalleryDatabase : RoomDatabase() {
    abstract fun galleryDao(): GalleryDao

    companion object {
        val SUPPORTED_MIGRATION_VERSIONS = 1..3

        /** 3.8.1: camera, backup phone and folder name of each cloud item (shown in its details). */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE gallery_remote ADD COLUMN cameraModel TEXT")
                db.execSQL("ALTER TABLE gallery_remote ADD COLUMN deviceModel TEXT")
                db.execSQL("ALTER TABLE gallery_remote ADD COLUMN folderName TEXT")
            }
        }

        /** Must match Room's own CREATE statements exactly (checked by GalleryDatabaseSchemaTest). */
        const val SQL_CREATE_TRASH =
            "CREATE TABLE IF NOT EXISTS `gallery_trash` (`chatId` INTEGER NOT NULL, `messageId` INTEGER NOT NULL, " +
                "`sha256` TEXT, `byteLength` INTEGER NOT NULL, `displayName` TEXT NOT NULL, `isVideo` INTEGER NOT NULL, " +
                "`trashedAt` INTEGER NOT NULL, PRIMARY KEY(`chatId`, `messageId`))"
        const val SQL_CREATE_TRASH_INDEX = "CREATE INDEX IF NOT EXISTS `idx_gt_sha` ON `gallery_trash` (`sha256`)"
        const val SQL_ADD_ON_PHONE = "ALTER TABLE `gallery_queue` ADD COLUMN `onPhone` INTEGER NOT NULL DEFAULT 1"

        /** 3.9.8: Gallery's own trash, and "is the file on the phone right now" for every queue row. Keeps all data. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(SQL_ADD_ON_PHONE)
                db.execSQL(SQL_CREATE_TRASH)
                db.execSQL(SQL_CREATE_TRASH_INDEX)
            }
        }
    }
}
