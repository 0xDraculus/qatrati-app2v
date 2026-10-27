package com.tabibak.reminders.data.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.tabibak.reminders.domain.scheduling.DosageForm
import com.tabibak.reminders.domain.scheduling.DoseRecord
import com.tabibak.reminders.domain.scheduling.MedicineScheduleSpec
import com.tabibak.reminders.domain.scheduling.ReminderStatus
import com.tabibak.reminders.domain.scheduling.ScheduleModeLabel
import com.tabibak.reminders.domain.scheduling.ScheduleType
import com.tabibak.reminders.domain.scheduling.ScheduledReminder
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Audit log entry displayed in the hidden "Test Lab (TEST)" screen (last 20 notification action events).
 */
data class NotificationActionLogEntry(
    val id: Long,
    val eventTimestampIso: String,
    val reminderId: String,
    val medicineId: String,
    val actionType: String,
    val details: String
)

/**
 * Local SQLite database implementation using Android's native [SQLiteOpenHelper].
 * Zero cloud sync, zero analytics, 100% offline local storage.
 */
class LocalMedicationDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DatabaseSchemaAndCsv.DATABASE_NAME,
    null,
    DatabaseSchemaAndCsv.LATEST_VERSION
) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.beginTransaction()
        try {
            for (sql in DatabaseSchemaAndCsv.CREATE_LATEST_TABLES_SQL) {
                db.execSQL(sql)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        val migrations = DatabaseSchemaAndCsv.getMigrationStatements(oldVersion, newVersion)
        db.beginTransaction()
        try {
            for (sql in migrations) {
                db.execSQL(sql)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---- Medicines CRUD ----

    @Synchronized
    fun upsertMedicine(spec: MedicineScheduleSpec) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("id", spec.id)
            put("name", spec.name)
            put("dose_amount", spec.doseAmount)
            put("dosage_form", spec.dosageForm.name)
            put("timing_instructions", spec.timingInstructions)
            put("start_date", spec.startDate.toString())
            if (spec.endDate != null) {
                put("end_date", spec.endDate.toString())
            } else {
                putNull("end_date")
            }
            put("schedule_type", spec.scheduleType.name)
            if (spec.intervalMinutes != null) {
                put("interval_minutes", spec.intervalMinutes)
            } else {
                putNull("interval_minutes")
            }
            if (spec.fixedIntervalAnchorTime != null) {
                put("fixed_anchor_time", spec.fixedIntervalAnchorTime.toString())
            } else {
                putNull("fixed_anchor_time")
            }
            put("creation_zone_id", spec.creationZoneId.id)
            if (spec.scheduleType == ScheduleType.FIXED_INTERVAL) {
                put("fixed_anchor_instant_epoch_sec", spec.resolvedFixedAnchorInstant().epochSecond)
            } else if (spec.fixedIntervalAnchorInstant != null) {
                put("fixed_anchor_instant_epoch_sec", spec.fixedIntervalAnchorInstant.epochSecond)
            } else {
                putNull("fixed_anchor_instant_epoch_sec")
            }
            if (spec.dosesPerDayCount != null) {
                put("doses_per_day_count", spec.dosesPerDayCount)
            } else {
                putNull("doses_per_day_count")
            }
            put("explicit_daily_times", spec.explicitDailyTimes.joinToString(",") { it.toString() })
            put("waking_start", spec.wakingWindowStart.toString())
            put("waking_end", spec.wakingWindowEnd.toString())
            put("minimum_interval_minutes", spec.minimumIntervalMinutes)
            put("allows_wake_adaptation", if (spec.allowsWakeAdaptation) 1 else 0)
            put("wake_adaptation_enabled", if (spec.wakeAdaptationEnabledByUser) 1 else 0)
            put("is_active", if (spec.isActive) 1 else 0)
        }
        db.insertWithOnConflict("medicines", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun getActiveMedicines(): List<MedicineScheduleSpec> {
        val db = readableDatabase
        val result = mutableListOf<MedicineScheduleSpec>()
        val cursor = db.query(
            "medicines",
            null,
            "is_active = 1",
            null,
            null,
            null,
            "name ASC"
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                result.add(readMedicineFromCursor(c))
            }
        }
        return result
    }

    @Synchronized
    fun getMedicineById(medicineId: String): MedicineScheduleSpec? {
        val db = readableDatabase
        val cursor = db.query(
            "medicines",
            null,
            "id = ?",
            arrayOf(medicineId),
            null,
            null,
            null
        )
        cursor.use { c ->
            if (c.moveToFirst()) {
                return readMedicineFromCursor(c)
            }
        }
        return null
    }

    @Synchronized
    fun deleteMedicineAndPendingReminders(medicineId: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(
                "scheduled_reminders",
                "medicine_id = ? AND status = ?",
                arrayOf(medicineId, ReminderStatus.PENDING.name)
            )
            db.delete("medicines", "id = ?", arrayOf(medicineId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---- Scheduled Reminders (7-Day Rolling Window) ----

    @Synchronized
    fun replaceAllRemindersInWindow(reminders: List<ScheduledReminder>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("scheduled_reminders", null, null)
            for (r in reminders) {
                insertOrReplaceReminderInternal(db, r)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun upsertReminder(reminder: ScheduledReminder) {
        val db = writableDatabase
        insertOrReplaceReminderInternal(db, reminder)
    }

    @Synchronized
    fun getReminderById(reminderId: String): ScheduledReminder? {
        val db = readableDatabase
        val cursor = db.query(
            "scheduled_reminders",
            null,
            "reminder_id = ?",
            arrayOf(reminderId),
            null,
            null,
            null
        )
        cursor.use { c ->
            if (c.moveToFirst()) {
                return readReminderFromCursor(c)
            }
        }
        return null
    }

    @Synchronized
    fun getAllRemindersSorted(): List<ScheduledReminder> {
        val db = readableDatabase
        val list = mutableListOf<ScheduledReminder>()
        val cursor = db.query(
            "scheduled_reminders",
            null,
            null,
            null,
            null,
            null,
            "effective_trigger_epoch_sec ASC"
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                list.add(readReminderFromCursor(c))
            }
        }
        return list
    }

    @Synchronized
    fun getCompletedReminderIds(): Set<String> {
        val db = readableDatabase
        val ids = mutableSetOf<String>()
        val histCursor = db.query(
            true,
            "dose_history",
            arrayOf("reminder_id"),
            null,
            null,
            null,
            null,
            null,
            null
        )
        histCursor.use { c ->
            while (c.moveToNext()) {
                ids.add(c.getString(0))
            }
        }
        val remCursor = db.query(
            true,
            "scheduled_reminders",
            arrayOf("reminder_id"),
            "status != ?",
            arrayOf(ReminderStatus.PENDING.name),
            null,
            null,
            null,
            null
        )
        remCursor.use { c ->
            while (c.moveToNext()) {
                ids.add(c.getString(0))
            }
        }
        return ids
    }

    // ---- Dose History & Conflict Lookup ----

    @Synchronized
    fun insertDoseRecord(record: DoseRecord, medicineName: String, notes: String = "") {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("record_id", record.recordId)
            put("reminder_id", record.reminderId)
            put("medicine_id", record.medicineId)
            put("medicine_name", medicineName)
            put("planned_dose_iso", record.plannedDoseTime.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            put("action_timestamp_iso", record.actionTimestamp.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            put("status", record.status.name)
            put("dose_amount_recorded", record.doseAmountRecorded)
            put("is_doubled_dose", if (record.isDoubledDose) 1 else 0)
            put("notes", notes)
        }
        db.insertWithOnConflict("dose_history", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun getLastTakenDoseTime(medicineId: String): ZonedDateTime? {
        val db = readableDatabase
        val cursor = db.query(
            "dose_history",
            arrayOf("action_timestamp_iso"),
            "medicine_id = ? AND status = ?",
            arrayOf(medicineId, ReminderStatus.TAKEN.name),
            null,
            null,
            "action_timestamp_iso DESC",
            "1"
        )
        cursor.use { c ->
            if (c.moveToFirst()) {
                val iso = c.getString(0)
                return ZonedDateTime.parse(iso, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
            }
        }
        return null
    }

    @Synchronized
    fun getDoseHistoryExportRows(): List<DatabaseSchemaAndCsv.DoseHistoryExportRow> {
        val db = readableDatabase
        val rows = mutableListOf<DatabaseSchemaAndCsv.DoseHistoryExportRow>()
        val cursor = db.query(
            "dose_history",
            null,
            null,
            null,
            null,
            null,
            "action_timestamp_iso DESC"
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                rows.add(
                    DatabaseSchemaAndCsv.DoseHistoryExportRow(
                        recordId = c.getString(c.getColumnIndexOrThrow("record_id")),
                        reminderId = c.getString(c.getColumnIndexOrThrow("reminder_id")),
                        medicineId = c.getString(c.getColumnIndexOrThrow("medicine_id")),
                        medicineName = c.getString(c.getColumnIndexOrThrow("medicine_name")),
                        plannedDoseIso = c.getString(c.getColumnIndexOrThrow("planned_dose_iso")),
                        actionTimestampIso = c.getString(c.getColumnIndexOrThrow("action_timestamp_iso")),
                        status = ReminderStatus.valueOf(c.getString(c.getColumnIndexOrThrow("status"))),
                        doseAmountRecorded = c.getString(c.getColumnIndexOrThrow("dose_amount_recorded")),
                        isDoubledDose = c.getInt(c.getColumnIndexOrThrow("is_doubled_dose")) == 1,
                        notes = c.getString(c.getColumnIndexOrThrow("notes")) ?: ""
                    )
                )
            }
        }
        return rows
    }

    @Synchronized
    fun exportDoseHistoryCsv(): String {
        val rows = getDoseHistoryExportRows()
        return DatabaseSchemaAndCsv.exportDoseHistoryToCsv(rows)
    }

    // ---- Test Lab Notification Action Audit Log (Last 20 Events) ----

    @Synchronized
    fun logNotificationActionEvent(
        eventTimestamp: ZonedDateTime,
        reminderId: String,
        medicineId: String,
        actionType: String,
        details: String
    ) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("event_timestamp_iso", eventTimestamp.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            put("reminder_id", reminderId)
            put("medicine_id", medicineId)
            put("action_type", actionType)
            put("details", details)
        }
        db.insert("notification_action_logs", null, values)
    }

    @Synchronized
    fun getLast20NotificationActionEvents(): List<NotificationActionLogEntry> {
        val db = readableDatabase
        val logs = mutableListOf<NotificationActionLogEntry>()
        val cursor = db.query(
            "notification_action_logs",
            null,
            null,
            null,
            null,
            null,
            "id DESC",
            "20"
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                logs.add(
                    NotificationActionLogEntry(
                        id = c.getLong(c.getColumnIndexOrThrow("id")),
                        eventTimestampIso = c.getString(c.getColumnIndexOrThrow("event_timestamp_iso")),
                        reminderId = c.getString(c.getColumnIndexOrThrow("reminder_id")),
                        medicineId = c.getString(c.getColumnIndexOrThrow("medicine_id")),
                        actionType = c.getString(c.getColumnIndexOrThrow("action_type")),
                        details = c.getString(c.getColumnIndexOrThrow("details"))
                    )
                )
            }
        }
        return logs
    }

    // ---- Settings & Delete All Data ----

    @Synchronized
    fun setSetting(key: String, value: String) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("setting_key", key)
            put("setting_value", value)
        }
        db.insertWithOnConflict("app_settings", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun getSetting(key: String, defaultValue: String): String {
        val db = readableDatabase
        val cursor = db.query(
            "app_settings",
            arrayOf("setting_value"),
            "setting_key = ?",
            arrayOf(key),
            null,
            null,
            null
        )
        cursor.use { c ->
            if (c.moveToFirst()) {
                return c.getString(0) ?: defaultValue
            }
        }
        return defaultValue
    }

    @Synchronized
    fun deleteAllData() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (sql in DatabaseSchemaAndCsv.DELETE_ALL_DATA_SQL) {
                db.execSQL(sql)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---- Cursor Mapping Helpers ----

    private fun insertOrReplaceReminderInternal(db: SQLiteDatabase, r: ScheduledReminder) {
        val values = ContentValues().apply {
            put("reminder_id", r.reminderId)
            put("medicine_id", r.medicineId)
            put("medicine_name", r.medicineName)
            put("dose_amount", r.doseAmount)
            put("planned_dose_iso", r.plannedDoseTime.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            put("planned_dose_epoch_sec", r.plannedDoseTime.toInstant().epochSecond)
            put("effective_trigger_iso", r.effectiveTriggerTime.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            put("effective_trigger_epoch_sec", r.effectiveTriggerTime.toInstant().epochSecond)
            put("status", r.status.name)
            put("snooze_count", r.snoozeCount)
            put("schedule_type", r.scheduleType.name)
            put("mode_label", r.modeLabel.name)
            put("mode_explanation_key", r.modeExplanationKey)
        }
        db.insertWithOnConflict("scheduled_reminders", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun readMedicineFromCursor(c: Cursor): MedicineScheduleSpec {
        val endDateIdx = c.getColumnIndexOrThrow("end_date")
        val intervalIdx = c.getColumnIndexOrThrow("interval_minutes")
        val anchorIdx = c.getColumnIndexOrThrow("fixed_anchor_time")
        val zoneIdx = c.getColumnIndexOrThrow("creation_zone_id")
        val anchorInstantIdx = c.getColumnIndexOrThrow("fixed_anchor_instant_epoch_sec")
        val countIdx = c.getColumnIndexOrThrow("doses_per_day_count")
        val explicitTimesRaw = c.getString(c.getColumnIndexOrThrow("explicit_daily_times")) ?: ""

        val explicitTimes = if (explicitTimesRaw.isBlank()) {
            emptyList()
        } else {
            explicitTimesRaw.split(",").map { LocalTime.parse(it.trim()) }
        }

        val creationZone = if (c.isNull(zoneIdx)) {
            ZoneId.of("Asia/Baghdad")
        } else {
            ZoneId.of(c.getString(zoneIdx))
        }

        return MedicineScheduleSpec(
            id = c.getString(c.getColumnIndexOrThrow("id")),
            name = c.getString(c.getColumnIndexOrThrow("name")),
            doseAmount = c.getString(c.getColumnIndexOrThrow("dose_amount")),
            dosageForm = DosageForm.valueOf(c.getString(c.getColumnIndexOrThrow("dosage_form"))),
            timingInstructions = c.getString(c.getColumnIndexOrThrow("timing_instructions")),
            startDate = LocalDate.parse(c.getString(c.getColumnIndexOrThrow("start_date"))),
            endDate = if (c.isNull(endDateIdx)) null else LocalDate.parse(c.getString(endDateIdx)),
            scheduleType = ScheduleType.valueOf(c.getString(c.getColumnIndexOrThrow("schedule_type"))),
            intervalMinutes = if (c.isNull(intervalIdx)) null else c.getInt(intervalIdx),
            fixedIntervalAnchorTime = if (c.isNull(anchorIdx)) null else LocalTime.parse(c.getString(anchorIdx)),
            creationZoneId = creationZone,
            fixedIntervalAnchorInstant = if (c.isNull(anchorInstantIdx)) null else Instant.ofEpochSecond(c.getLong(anchorInstantIdx)),
            dosesPerDayCount = if (c.isNull(countIdx)) null else c.getInt(countIdx),
            explicitDailyTimes = explicitTimes,
            wakingWindowStart = LocalTime.parse(c.getString(c.getColumnIndexOrThrow("waking_start"))),
            wakingWindowEnd = LocalTime.parse(c.getString(c.getColumnIndexOrThrow("waking_end"))),
            minimumIntervalMinutes = c.getInt(c.getColumnIndexOrThrow("minimum_interval_minutes")),
            allowsWakeAdaptation = c.getInt(c.getColumnIndexOrThrow("allows_wake_adaptation")) == 1,
            wakeAdaptationEnabledByUser = c.getInt(c.getColumnIndexOrThrow("wake_adaptation_enabled")) == 1,
            isActive = c.getInt(c.getColumnIndexOrThrow("is_active")) == 1
        )
    }

    private fun readReminderFromCursor(c: Cursor): ScheduledReminder {
        return ScheduledReminder(
            reminderId = c.getString(c.getColumnIndexOrThrow("reminder_id")),
            medicineId = c.getString(c.getColumnIndexOrThrow("medicine_id")),
            medicineName = c.getString(c.getColumnIndexOrThrow("medicine_name")),
            doseAmount = c.getString(c.getColumnIndexOrThrow("dose_amount")),
            plannedDoseTime = ZonedDateTime.parse(
                c.getString(c.getColumnIndexOrThrow("planned_dose_iso")),
                DateTimeFormatter.ISO_OFFSET_DATE_TIME
            ),
            effectiveTriggerTime = ZonedDateTime.parse(
                c.getString(c.getColumnIndexOrThrow("effective_trigger_iso")),
                DateTimeFormatter.ISO_OFFSET_DATE_TIME
            ),
            status = ReminderStatus.valueOf(c.getString(c.getColumnIndexOrThrow("status"))),
            snoozeCount = c.getInt(c.getColumnIndexOrThrow("snooze_count")),
            scheduleType = ScheduleType.valueOf(c.getString(c.getColumnIndexOrThrow("schedule_type"))),
            modeLabel = ScheduleModeLabel.valueOf(c.getString(c.getColumnIndexOrThrow("mode_label"))),
            modeExplanationKey = c.getString(c.getColumnIndexOrThrow("mode_explanation_key"))
        )
    }
}
