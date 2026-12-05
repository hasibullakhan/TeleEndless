package com.awd.teledrive.gallery.data

import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * The 2 -> 3 migration must create exactly what Room creates for a new install, otherwise Room
 * refuses to open an updated database. Reads the CREATE statements of Room's generated database
 * class (no Android needed) and compares them with the migration's SQL.
 */
class GalleryDatabaseSchemaTest {

    private fun generatedCreateStatements(): List<String> {
        val impl = Class.forName("com.awd.teledrive.gallery.data.GalleryDatabase_Impl")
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

    @Test
    fun migration2to3_matchesRoomSchema() {
        val sql = generatedCreateStatements()
        assertTrue("trash table differs from Room's: $sql", GalleryDatabase.SQL_CREATE_TRASH in sql)
        assertTrue("trash index differs from Room's: $sql", GalleryDatabase.SQL_CREATE_TRASH_INDEX in sql)
        val queue = sql.first { it.startsWith("CREATE TABLE IF NOT EXISTS `gallery_queue`") }
        assertTrue("onPhone column differs from Room's: $queue", "`onPhone` INTEGER NOT NULL DEFAULT 1" in queue)
        assertTrue(GalleryDatabase.SQL_ADD_ON_PHONE.endsWith("`onPhone` INTEGER NOT NULL DEFAULT 1"))
    }
}
