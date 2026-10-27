package com.tabibak.reminders.data.db

import com.tabibak.reminders.domain.scheduling.DoseRecord
import com.tabibak.reminders.domain.scheduling.ReminderStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class DatabaseSchemaAndCsvTest {

    @Test
    fun v1SchemaAndLatestSchema_defineAllRequiredTablesAndColumns() {
        val v1Joined = DatabaseSchemaAndCsv.CREATE_V1_TABLES_SQL.joinToString("\n")
        assertTrue(v1Joined.contains("CREATE TABLE IF NOT EXISTS medicines"))
        assertTrue(v1Joined.contains("fixed_anchor_instant_epoch_sec"))
        assertTrue(v1Joined.contains("creation_zone_id"))
        assertTrue(v1Joined.contains("CREATE TABLE IF NOT EXISTS scheduled_reminders"))
        assertTrue(v1Joined.contains("CREATE TABLE IF NOT EXISTS dose_history"))
        assertTrue(v1Joined.contains("CREATE TABLE IF NOT EXISTS app_settings"))

        assertEquals(
            DatabaseSchemaAndCsv.CREATE_V1_TABLES_SQL.size + DatabaseSchemaAndCsv.MIGRATION_1_TO_2_SQL.size,
            DatabaseSchemaAndCsv.CREATE_LATEST_TABLES_SQL.size
        )
    }

    @Test
    fun migration1To2_returnsExpectedAlterAndCreateStatements_andRejectsInvalidVersions() {
        val migrationSql = DatabaseSchemaAndCsv.getMigrationStatements(
            oldVersion = DatabaseSchemaAndCsv.VERSION_1,
            newVersion = DatabaseSchemaAndCsv.LATEST_VERSION
        )
        assertEquals(6, migrationSql.size)
        assertTrue(migrationSql[0].contains("ADD COLUMN allows_wake_adaptation INTEGER NOT NULL DEFAULT 0"))
        assertTrue(migrationSql[1].contains("ADD COLUMN wake_adaptation_enabled INTEGER NOT NULL DEFAULT 0"))
        assertTrue(migrationSql[2].contains("ADD COLUMN notes TEXT NOT NULL DEFAULT ''"))
        assertTrue(migrationSql[3].contains("CREATE TABLE IF NOT EXISTS notification_action_logs"))
        assertTrue(migrationSql[4].contains("CREATE INDEX IF NOT EXISTS idx_reminders_trigger"))
        assertTrue(migrationSql[5].contains("CREATE INDEX IF NOT EXISTS idx_dose_history_med"))

        val noOpMigration = DatabaseSchemaAndCsv.getMigrationStatements(
            oldVersion = DatabaseSchemaAndCsv.LATEST_VERSION,
            newVersion = DatabaseSchemaAndCsv.LATEST_VERSION
        )
        assertTrue(noOpMigration.isEmpty())

        var threwOnDowngrade = false
        try {
            DatabaseSchemaAndCsv.getMigrationStatements(oldVersion = 2, newVersion = 1)
        } catch (e: IllegalArgumentException) {
            threwOnDowngrade = true
        }
        assertTrue("getMigrationStatements must reject newVersion < oldVersion", threwOnDowngrade)
    }

    @Test
    fun exportDoseHistoryToCsv_preservesArabicAndEnglishTextVerbatim_andEscapesCommasQuotesAndNewlines() {
        val baghdad = ZoneId.of("Asia/Baghdad")
        val planned = ZonedDateTime.of(LocalDate.of(2026, 10, 27), LocalTime.of(8, 0), baghdad)
        val takenAt = planned.plusMinutes(4)

        val record1 = DoseRecord(
            recordId = "rec_1",
            reminderId = "rem_1",
            medicineId = "med_1",
            plannedDoseTime = planned,
            actionTimestamp = takenAt,
            status = ReminderStatus.TAKEN,
            doseAmountRecorded = "قطرة واحدة، للعين اليمنى",
            isDoubledDose = false
        )
        val row1 = DatabaseSchemaAndCsv.toExportRow(
            record = record1,
            medicineName = "قطرة ترطيب العين \"هاي فريش\"",
            notes = "Taken on time\nNo irritation"
        )

        val csv = DatabaseSchemaAndCsv.exportDoseHistoryToCsv(listOf(row1))
        assertTrue(csv.startsWith(DatabaseSchemaAndCsv.CSV_HEADER + "\n"))
        // Medicine name with quotes is RFC-4180 escaped with doubled quotes, Arabic text preserved verbatim
        assertTrue(csv.contains("\"قطرة ترطيب العين \"\"هاي فريش\"\"\""))
        // Dose amount with comma is wrapped in quotes
        assertTrue(csv.contains("\"قطرة واحدة، للعين اليمنى\""))
        // Multiline note is wrapped in quotes
        assertTrue(csv.contains("\"Taken on time\nNo irritation\""))
        assertTrue(csv.contains(",TAKEN,"))
    }

    @Test
    fun exportDoseHistoryToCsv_withEmptyList_returnsHeaderOnly() {
        val csv = DatabaseSchemaAndCsv.exportDoseHistoryToCsv(emptyList())
        assertEquals(DatabaseSchemaAndCsv.CSV_HEADER + "\n", csv)
    }

    @Test
    fun deleteAllDataSql_clearsAllUserTablesInSafeForeignKeyOrder() {
        val statements = DatabaseSchemaAndCsv.DELETE_ALL_DATA_SQL
        assertEquals(5, statements.size)
        assertEquals("DELETE FROM notification_action_logs;", statements[0])
        assertEquals("DELETE FROM dose_history;", statements[1])
        assertEquals("DELETE FROM scheduled_reminders;", statements[2])
        assertEquals("DELETE FROM medicines;", statements[3])
        assertEquals("DELETE FROM app_settings;", statements[4])
    }
}
