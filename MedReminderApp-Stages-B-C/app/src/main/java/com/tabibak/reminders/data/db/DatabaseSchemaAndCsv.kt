package com.tabibak.reminders.data.db

import com.tabibak.reminders.domain.scheduling.DoseRecord
import com.tabibak.reminders.domain.scheduling.ReminderStatus
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Pure Kotlin database schema definitions, V1 -> V2 migration SQL statements,
 * delete-all-data SQL statements, and RFC-4180 UTF-8 CSV export logic.
 *
 * Kept free of Android framework dependencies so SQL migrations and CSV export
 * can be unit-tested directly in JUnit.
 */
object DatabaseSchemaAndCsv {

    const val DATABASE_NAME: String = "tabibak_local.db"
    const val VERSION_1: Int = 1
    const val LATEST_VERSION: Int = 2

    val CREATE_V1_TABLES_SQL: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS medicines (
            id TEXT PRIMARY KEY NOT NULL,
            name TEXT NOT NULL,
            dose_amount TEXT NOT NULL,
            dosage_form TEXT NOT NULL,
            timing_instructions TEXT NOT NULL,
            start_date TEXT NOT NULL,
            end_date TEXT,
            schedule_type TEXT NOT NULL,
            interval_minutes INTEGER,
            fixed_anchor_time TEXT,
            creation_zone_id TEXT NOT NULL DEFAULT 'Asia/Baghdad',
            fixed_anchor_instant_epoch_sec INTEGER,
            doses_per_day_count INTEGER,
            explicit_daily_times TEXT NOT NULL DEFAULT '',
            waking_start TEXT NOT NULL DEFAULT '08:00',
            waking_end TEXT NOT NULL DEFAULT '22:00',
            minimum_interval_minutes INTEGER NOT NULL,
            is_active INTEGER NOT NULL DEFAULT 1
        );
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS scheduled_reminders (
            reminder_id TEXT PRIMARY KEY NOT NULL,
            medicine_id TEXT NOT NULL,
            medicine_name TEXT NOT NULL,
            dose_amount TEXT NOT NULL,
            planned_dose_iso TEXT NOT NULL,
            planned_dose_epoch_sec INTEGER NOT NULL,
            effective_trigger_iso TEXT NOT NULL,
            effective_trigger_epoch_sec INTEGER NOT NULL,
            status TEXT NOT NULL DEFAULT 'PENDING',
            snooze_count INTEGER NOT NULL DEFAULT 0,
            schedule_type TEXT NOT NULL,
            mode_label TEXT NOT NULL DEFAULT 'FIXED',
            mode_explanation_key TEXT NOT NULL,
            FOREIGN KEY(medicine_id) REFERENCES medicines(id) ON DELETE CASCADE
        );
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS dose_history (
            record_id TEXT PRIMARY KEY NOT NULL,
            reminder_id TEXT NOT NULL,
            medicine_id TEXT NOT NULL,
            medicine_name TEXT NOT NULL,
            planned_dose_iso TEXT NOT NULL,
            action_timestamp_iso TEXT NOT NULL,
            status TEXT NOT NULL,
            dose_amount_recorded TEXT NOT NULL,
            is_doubled_dose INTEGER NOT NULL DEFAULT 0
        );
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS app_settings (
            setting_key TEXT PRIMARY KEY NOT NULL,
            setting_value TEXT NOT NULL
        );
        """.trimIndent()
    )

    /**
     * Database migration from Version 1 to Version 2:
     * - Adds optional wake-time adaptation columns (off by default: 0) to medicines.
     * - Adds notes column to dose_history.
     * - Adds notification_action_logs table for the Test Lab screen (last 20 action events).
     * - Adds performance indexes for rolling-window alarm lookups and dose history queries.
     */
    val MIGRATION_1_TO_2_SQL: List<String> = listOf(
        "ALTER TABLE medicines ADD COLUMN allows_wake_adaptation INTEGER NOT NULL DEFAULT 0;",
        "ALTER TABLE medicines ADD COLUMN wake_adaptation_enabled INTEGER NOT NULL DEFAULT 0;",
        "ALTER TABLE dose_history ADD COLUMN notes TEXT NOT NULL DEFAULT '';",
        """
        CREATE TABLE IF NOT EXISTS notification_action_logs (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            event_timestamp_iso TEXT NOT NULL,
            reminder_id TEXT NOT NULL,
            medicine_id TEXT NOT NULL,
            action_type TEXT NOT NULL,
            details TEXT NOT NULL
        );
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_reminders_trigger ON scheduled_reminders(effective_trigger_epoch_sec, status);",
        "CREATE INDEX IF NOT EXISTS idx_dose_history_med ON dose_history(medicine_id, action_timestamp_iso);"
    )

    /**
     * Complete schema creation for a fresh Version 2 install (executes V1 tables + V1->V2 migration).
     */
    val CREATE_LATEST_TABLES_SQL: List<String> = CREATE_V1_TABLES_SQL + MIGRATION_1_TO_2_SQL

    /**
     * Ordered SQL statements to wipe all user data locally when "Delete all data" is triggered.
     */
    val DELETE_ALL_DATA_SQL: List<String> = listOf(
        "DELETE FROM notification_action_logs;",
        "DELETE FROM dose_history;",
        "DELETE FROM scheduled_reminders;",
        "DELETE FROM medicines;",
        "DELETE FROM app_settings;"
    )

    /**
     * Returns the ordered list of SQL statements required to migrate from [oldVersion] to [newVersion].
     */
    fun getMigrationStatements(oldVersion: Int, newVersion: Int): List<String> {
        require(oldVersion >= 1) { "oldVersion must be >= 1" }
        require(newVersion >= oldVersion) { "newVersion ($newVersion) must be >= oldVersion ($oldVersion)" }
        val statements = mutableListOf<String>()
        if (oldVersion < 2 && newVersion >= 2) {
            statements.addAll(MIGRATION_1_TO_2_SQL)
        }
        return statements
    }

    /**
     * Row model used for exporting dose history to CSV.
     */
    data class DoseHistoryExportRow(
        val recordId: String,
        val reminderId: String,
        val medicineId: String,
        val medicineName: String,
        val plannedDoseIso: String,
        val actionTimestampIso: String,
        val status: ReminderStatus,
        val doseAmountRecorded: String,
        val isDoubledDose: Boolean,
        val notes: String = ""
    )

    const val CSV_HEADER: String =
        "record_id,reminder_id,medicine_id,medicine_name,planned_dose_time,action_timestamp,status,dose_amount,is_doubled_dose,notes"

    /**
     * Exports a list of [DoseHistoryExportRow] into an RFC-4180 compliant UTF-8 CSV string.
     * Never alters user-typed medicine names, doses, or notes.
     */
    fun exportDoseHistoryToCsv(rows: List<DoseHistoryExportRow>): String {
        val sb = StringBuilder()
        sb.append(CSV_HEADER).append("\n")
        for (row in rows) {
            val fields = listOf(
                escapeCsvField(row.recordId),
                escapeCsvField(row.reminderId),
                escapeCsvField(row.medicineId),
                escapeCsvField(row.medicineName),
                escapeCsvField(row.plannedDoseIso),
                escapeCsvField(row.actionTimestampIso),
                escapeCsvField(row.status.name),
                escapeCsvField(row.doseAmountRecorded),
                escapeCsvField(row.isDoubledDose.toString()),
                escapeCsvField(row.notes)
            )
            sb.append(fields.joinToString(",")).append("\n")
        }
        return sb.toString()
    }

    /**
     * Converts a domain [DoseRecord] + medicine name into a [DoseHistoryExportRow].
     */
    fun toExportRow(
        record: DoseRecord,
        medicineName: String,
        notes: String = ""
    ): DoseHistoryExportRow {
        return DoseHistoryExportRow(
            recordId = record.recordId,
            reminderId = record.reminderId,
            medicineId = record.medicineId,
            medicineName = medicineName,
            plannedDoseIso = formatIso(record.plannedDoseTime),
            actionTimestampIso = formatIso(record.actionTimestamp),
            status = record.status,
            doseAmountRecorded = record.doseAmountRecorded,
            isDoubledDose = record.isDoubledDose,
            notes = notes
        )
    }

    fun escapeCsvField(value: String): String {
        val needsQuoting = value.contains(',') ||
            value.contains('"') ||
            value.contains('\n') ||
            value.contains('\r')
        if (!needsQuoting) {
            return value
        }
        val escaped = value.replace("\"", "\"\"")
        return "\"$escaped\""
    }

    private fun formatIso(dateTime: ZonedDateTime): String {
        return dateTime.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    }
}
