package com.awd.teledrive.gallery.data

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * Gallery Backup's own per-account database, kept apart from the Drive database so Gallery items
 * can never show up in (or change) Drive lists, search, starred, trash or the cloud manifest.
 */
@Database(entities = [GalleryQueueEntity::class, GalleryRemoteEntity::class], version = 1, exportSchema = false)
abstract class GalleryDatabase : RoomDatabase() {
    abstract fun galleryDao(): GalleryDao
}
