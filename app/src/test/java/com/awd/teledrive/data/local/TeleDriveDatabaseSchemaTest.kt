package com.awd.teledrive.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Verifies TeleDriveDatabase v7 schema consistency with MIGRATION_6_7 and tests
 * [DatabaseBackupHelper] pre-open inspection & single-.bak recovery (#15).
 */
class TeleDriveDatabaseSchemaTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun generatedCreateStatements(): List<String> {
        val impl = Class.forName("com.awd.teledrive.data.local.TeleDriveDatabase_Impl")
        val db = impl.getDeclaredConstructor().newInstance()
        var c: Class<*>? = impl
        var factory: Method? = null
        while (c != null && factory == null) {
            factory = c.declaredMethods.firstOrNull { it.name == "createOpenDelegate" && it.parameterCount == 0 }
            c = c.superclass
        }
        checkNotNull(factory) { "createOpenDelegate not found in ${impl.declaredMethods.map { it.name }}" }
        factory.isAccessible = true
        val delegate = factory.invoke(db)!!
        val create = delegate.javaClass.methods.first { it.name == "createAllTables" && it.parameterCount == 1 }
        val statements = ArrayList<String>()
        val connectionType = create.parameterTypes[0]
        val connection = Proxy.newProxyInstance(connectionType.classLoader, arrayOf(connectionType)) { _, m, args ->
            when (m.name) {
                "prepare" -> {
                    statements += args!![0] as String
                    val st = m.returnType
                    Proxy.newProxyInstance(st.classLoader, arrayOf(st)) { _, sm, _ -> defaultFor(sm.returnType) }
                }
                else -> defaultFor(m.returnType)
            }
        }
        create.isAccessible = true
        create.invoke(delegate, connection)
        return statements
    }

    private fun defaultFor(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Double.TYPE -> 0.0
        else -> null
    }

    private fun writeFakeSqliteHeader(file: File, userVersion: Int) {
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(128L)
            raf.seek(0L)
            raf.write("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII))
            raf.seek(60L)
            raf.writeInt(userVersion)
        }
    }

    @Test
    fun migration6to7And7to8_indexesMatchRoomGeneratedSchema() {
        val sql = generatedCreateStatements()
        assertTrue(sql.any { it.startsWith("CREATE TABLE IF NOT EXISTS `drive_items`") })
        assertTrue(sql.any { it.startsWith("CREATE TABLE IF NOT EXISTS `transfers`") })
        TeleDriveDatabase.MIGRATION_6_7_INDEXES.forEach { expectedIndex ->
            assertTrue("Missing v7 index in Room schema: $expectedIndex\nActual: $sql", expectedIndex in sql)
        }
        TeleDriveDatabase.MIGRATION_7_8_INDEXES.forEach { expectedIndex ->
            assertTrue("Missing v8 index in Room schema: $expectedIndex\nActual: $sql", expectedIndex in sql)
        }
        assertEquals(5..8, TeleDriveDatabase.SUPPORTED_MIGRATION_VERSIONS)
    }

    @Test
    fun backupHelper_keepsSupportedVersionUntouched() {
        val db = tmp.newFile("teledrive.db")
        writeFakeSqliteHeader(db, userVersion = 8)

        assertEquals(
            DatabaseBackupHelper.InspectionResult.SUPPORTED,
            DatabaseBackupHelper.inspect(db, TeleDriveDatabase.SUPPORTED_MIGRATION_VERSIONS)
        )
        assertFalse(DatabaseBackupHelper.prepareBeforeOpen(db, TeleDriveDatabase.SUPPORTED_MIGRATION_VERSIONS))
        assertTrue(db.exists())
        assertFalse(File(db.parentFile, "teledrive.db.bak").exists())

        // Also confirm beta.1 (v7) and stable 3.17.10 (v6) upgrade cleanly without backup-wipe.
        writeFakeSqliteHeader(db, userVersion = 7)
        assertEquals(
            DatabaseBackupHelper.InspectionResult.SUPPORTED,
            DatabaseBackupHelper.inspect(db, TeleDriveDatabase.SUPPORTED_MIGRATION_VERSIONS)
        )
        writeFakeSqliteHeader(db, userVersion = 6)
        assertEquals(
            DatabaseBackupHelper.InspectionResult.SUPPORTED,
            DatabaseBackupHelper.inspect(db, TeleDriveDatabase.SUPPORTED_MIGRATION_VERSIONS)
        )
    }

    @Test
    fun backupHelper_backsUpUnsupportedOrCorruptDbOnceAndDeletesWalShm() {
        val db = tmp.newFile("teledrive.db")
        val wal = tmp.newFile("teledrive.db-wal")
        val shm = tmp.newFile("teledrive.db-shm")
        writeFakeSqliteHeader(db, userVersion = 99) // downgrade / unknown future version

        assertEquals(
            DatabaseBackupHelper.InspectionResult.UNSUPPORTED_VERSION,
            DatabaseBackupHelper.inspect(db, TeleDriveDatabase.SUPPORTED_MIGRATION_VERSIONS)
        )
        assertTrue(DatabaseBackupHelper.prepareBeforeOpen(db, TeleDriveDatabase.SUPPORTED_MIGRATION_VERSIONS))
        assertFalse(db.exists())
        assertFalse(wal.exists())
        assertFalse(shm.exists())
        val bak = File(db.parentFile, "teledrive.db.bak")
        assertTrue(bak.exists())

        // Second corrupt file overwrites the single .bak instead of piling up copies.
        db.writeText("not-a-sqlite-file")
        assertEquals(
            DatabaseBackupHelper.InspectionResult.CORRUPT_HEADER,
            DatabaseBackupHelper.inspect(db, TeleDriveDatabase.SUPPORTED_MIGRATION_VERSIONS)
        )
        assertTrue(DatabaseBackupHelper.prepareBeforeOpen(db, TeleDriveDatabase.SUPPORTED_MIGRATION_VERSIONS))
        assertEquals("not-a-sqlite-file", bak.readText())
    }
}
