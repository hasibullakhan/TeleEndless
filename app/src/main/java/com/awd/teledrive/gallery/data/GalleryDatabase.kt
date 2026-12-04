package com.awd.teledrive.gallery.data

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Gallery Backup's own per-account database, kept apart from the Drive database so Gallery items
 * can never show up in (or change) Drive lists, search, starred, trash or the cloud manifest.
 */
@Database(entities = [GalleryQueueEntity::class, GalleryRemoteEntity::class], version = 2, exportSchema = false)
abstract class GalleryDatabase : RoomDatabase() {
    abstract fun galleryDao(): GalleryDao

    companion object {
        /** 3.8.1: camera, backup phone and folder name of each cloud item (shown in its details). */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE gallery_remote ADD COLUMN cameraModel TEXT")
                db.execSQL("ALTER TABLE gallery_remote ADD COLUMN deviceModel TEXT")
                db.execSQL("ALTER TABLE gallery_remote ADD COLUMN folderName TEXT")
            }
        }
    }
}
