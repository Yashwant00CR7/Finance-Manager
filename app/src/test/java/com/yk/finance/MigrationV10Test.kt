package com.yk.finance

import com.yk.finance.data.SchemaV10
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The v9 -> v10 migration: the auto_pays table.
 *
 * Checked against the schema Room exported, because Room validates a migrated database
 * against exactly that at open time.
 */
class MigrationV10Test {

    private val schemaDir = File("schemas/com.yk.finance.data.AppDatabase")
    private val sql = SchemaV10.STATEMENTS.joinToString("\n")

    private fun schema(version: Int): String {
        val file = File(schemaDir, "$version.json")
        assertTrue("missing exported schema $version.json - build the app first", file.exists())
        return file.readText()
    }

    private fun createSqlByTable(version: Int): Map<String, String> {
        val entry = Regex(""""tableName"\s*:\s*"(\w+)"\s*,\s*"createSql"\s*:\s*"([^"]+)"""")
        return entry.findAll(schema(version)).associate { it.groupValues[1] to it.groupValues[2] }
    }

    @Test
    fun `v10 adds exactly the auto-pays table`() {
        val added = createSqlByTable(10).keys - createSqlByTable(9).keys
        assertEquals(setOf("auto_pays"), added)
    }

    @Test
    fun `the table the migration creates is the table Room expects`() {
        val roomSql = createSqlByTable(10).getValue("auto_pays").replace("\${TABLE_NAME}", "auto_pays")
        assertTrue("migration does not create auto_pays as Room declares it:\n$roomSql", sql.contains(roomSql))
    }

    @Test
    fun `nothing that already exists is touched`() {
        assertTrue(SchemaV10.STATEMENTS.all { it.startsWith("CREATE TABLE IF NOT EXISTS") || " ADD COLUMN " in it })
    }
}
