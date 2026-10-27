package com.tabibak.reminders.domain.scheduling

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Injectable clock interface so all scheduling logic is deterministic and unit-testable
 * without any Android framework dependencies.
 */
fun interface ClockProvider {
    fun now(): ZonedDateTime
}

/**
 * The three strictly distinct schedule types required by medical safety rules.
 * "TIMES_PER_DAY" (e.g., 4 times daily) must NEVER be automatically converted
 * into "FIXED_INTERVAL" (e.g., every 6 hours).
 */
enum class ScheduleType {
    FIXED_INTERVAL,
    TIMES_PER_DAY,
    WAKING_HOURS_ONLY
}

/**
 * How the medicine is used (dosage form / route).
 */
enum class DosageForm {
    TABLET,
    CAPSULE,
    EYE_DROPS,
    SYRUP,
    INJECTION,
    INHALER,
    TOPICAL,
    OTHER
}

/**
 * Explicit badge shown on every schedule in the UI so the user always knows
 * whether a schedule is Fixed or Adaptive.
 */
enum class ScheduleModeLabel {
    FIXED,
    ADAPTIVE
}

/**
 * Status of an individual scheduled reminder instance.
 */
enum class ReminderStatus {
    PENDING,
    TAKEN,
    SKIPPED
}

/**
 * User action taken from a notification button or dashboard card.
 */
enum class DoseActionType {
    DOSE_TAKEN,
    REMIND_ME_LATER,
    SKIPPED
}

/**
 * Immutable specification of a medicine and its scheduling rules.
 */
data class MedicineScheduleSpec(
    val id: String,
    val name: String,
    val doseAmount: String,
    val dosageForm: DosageForm,
    val timingInstructions: String,
    val startDate: LocalDate,
    val endDate: LocalDate?,
    val scheduleType: ScheduleType,
    /** Required for FIXED_INTERVAL and WAKING_HOURS_ONLY (in minutes, e.g., 360 for 6 hours). */
    val intervalMinutes: Int? = null,
    /** First dose local anchor time on startDate for FIXED_INTERVAL (e.g., 06:00). */
    val fixedIntervalAnchorTime: LocalTime? = null,
    /**
     * Time zone at medicine creation time, used to lock the first dose of a FIXED_INTERVAL
     * schedule to an immutable absolute Instant so changing time zones never shifts the grid.
     */
    val creationZoneId: ZoneId = ZoneId.of("Asia/Baghdad"),
    /**
     * Absolute Instant of the first dose for FIXED_INTERVAL. If null, computed deterministically
     * once from startDate + fixedIntervalAnchorTime in creationZoneId.
     */
    val fixedIntervalAnchorInstant: Instant? = null,
    /** Required for TIMES_PER_DAY (e.g., 4 times daily). Must match explicitDailyTimes.size. */
    val dosesPerDayCount: Int? = null,
    /** Explicit daily clock times for TIMES_PER_DAY (never auto-converted to fixed interval). */
    val explicitDailyTimes: List<LocalTime> = emptyList(),
    /** Required for WAKING_HOURS_ONLY (and default waking bounds for wake-adaptive schedules). */
    val wakingWindowStart: LocalTime = LocalTime.of(8, 0),
    val wakingWindowEnd: LocalTime = LocalTime.of(22, 0),
    /** Configurable minimum safe interval between two doses in minutes. */
    val minimumIntervalMinutes: Int,
    /** True ONLY if the medicine's instructions permit shifting today's start to wake-up time. */
    val allowsWakeAdaptation: Boolean = false,
    /** Optional user opt-in; MUST be false by default per medical safety rules. */
    val wakeAdaptationEnabledByUser: Boolean = false,
    /** Whether the medicine is currently active (false if deleted/archived). */
    val isActive: Boolean = true
) {
    init {
        require(name.isNotBlank()) { "Medicine name must not be blank." }
        require(doseAmount.isNotBlank()) { "Dose amount must not be blank." }
        require(minimumIntervalMinutes > 0) { "Minimum interval must be positive." }
        if (endDate != null) {
            require(!endDate.isBefore(startDate)) { "End date cannot be before start date." }
        }
        when (scheduleType) {
            ScheduleType.FIXED_INTERVAL -> {
                val interval = requireNotNull(intervalMinutes) {
                    "FIXED_INTERVAL requires intervalMinutes."
                }
                require(interval >= minimumIntervalMinutes) {
                    "Prescribed interval ($interval min) cannot be shorter than minimumIntervalMinutes ($minimumIntervalMinutes min)."
                }
                require(fixedIntervalAnchorInstant != null || fixedIntervalAnchorTime != null) {
                    "FIXED_INTERVAL requires fixedIntervalAnchorInstant or fixedIntervalAnchorTime."
                }
                require(!allowsWakeAdaptation && !wakeAdaptationEnabledByUser) {
                    "FIXED_INTERVAL medicines keep their schedule during sleep and cannot enable wake-time adaptation."
                }
            }
            ScheduleType.TIMES_PER_DAY -> {
                val count = requireNotNull(dosesPerDayCount) {
                    "TIMES_PER_DAY requires dosesPerDayCount."
                }
                require(count > 0) { "dosesPerDayCount must be > 0." }
                require(explicitDailyTimes.size == count) {
                    "TIMES_PER_DAY requires explicitDailyTimes matching dosesPerDayCount ($count) — never auto-converted to fixed intervals."
                }
            }
            ScheduleType.WAKING_HOURS_ONLY -> {
                val interval = requireNotNull(intervalMinutes) {
                    "WAKING_HOURS_ONLY requires intervalMinutes."
                }
                require(interval >= minimumIntervalMinutes) {
                    "WAKING_HOURS_ONLY interval ($interval min) cannot be shorter than minimumIntervalMinutes ($minimumIntervalMinutes min)."
                }
                require(wakingWindowEnd.isAfter(wakingWindowStart)) {
                    "wakingWindowEnd must be after wakingWindowStart."
                }
            }
        }
    }

    /**
     * Returns the immutable absolute [Instant] of the first dose for FIXED_INTERVAL schedules.
     * Because this is anchored in [creationZoneId] (or [fixedIntervalAnchorInstant]), a device
     * time-zone change never shifts the physical interval grid.
     */
    fun resolvedFixedAnchorInstant(): Instant {
        require(scheduleType == ScheduleType.FIXED_INTERVAL) {
            "resolvedFixedAnchorInstant is only valid for FIXED_INTERVAL schedules."
        }
        return fixedIntervalAnchorInstant
            ?: startDate.atTime(requireNotNull(fixedIntervalAnchorTime)).atZone(creationZoneId).toInstant()
    }
}

/**
 * A concrete reminder instance generated within the rolling window.
 */
data class ScheduledReminder(
    val reminderId: String,
    val medicineId: String,
    val medicineName: String,
    val doseAmount: String,
    val plannedDoseTime: ZonedDateTime,
    /**
     * The time when the notification alarm should fire.
     * Equals [plannedDoseTime] initially; only changes when snoozed ("Remind me later").
     */
    val effectiveTriggerTime: ZonedDateTime,
    val status: ReminderStatus = ReminderStatus.PENDING,
    val snoozeCount: Int = 0,
    val scheduleType: ScheduleType,
    val modeLabel: ScheduleModeLabel,
    /** Translation key explaining why the schedule is Fixed or Adaptive. */
    val modeExplanationKey: String,
    val modeExplanationArgs: Map<String, String> = emptyMap()
)

/**
 * Historical log entry written when the user marks a dose as TAKEN or SKIPPED.
 */
data class DoseRecord(
    val recordId: String,
    val reminderId: String,
    val medicineId: String,
    val plannedDoseTime: ZonedDateTime,
    val actionTimestamp: ZonedDateTime,
    val status: ReminderStatus,
    val doseAmountRecorded: String,
    val isDoubledDose: Boolean = false
)

/**
 * Result of checking whether a proposed dose or wake-adapted schedule conflicts
 * with the last recorded dose, previous day's last dose, or next day's first dose
 * against the medicine's minimum safe interval.
 */
data class IntervalConflictCheckResult(
    val hasConflict: Boolean,
    val conflictWarningKey: String? = null,
    val referenceDoseTime: ZonedDateTime? = null,
    val offendingProposedTime: ZonedDateTime? = null,
    val actualGapMinutes: Long? = null,
    val requiredMinimumMinutes: Int
)

/**
 * Result of evaluating an optional wake-time schedule adjustment for today.
 */
data class WakeScheduleSuggestion(
    val medicineId: String,
    val isEligibleForAdaptive: Boolean,
    val modeLabel: ScheduleModeLabel,
    val explanationKey: String,
    val explanationArgs: Map<String, String>,
    val conflictCheck: IntervalConflictCheckResult,
    val suggestedRemindersForDay: List<ScheduledReminder>
)

/**
 * Result of processing a notification/card action (Dose Taken, Remind Me Later, Skipped).
 */
data class DoseActionOutcome(
    val updatedReminder: ScheduledReminder,
    val recordedDose: DoseRecord?,
    val allRemindersInWindow: List<ScheduledReminder>
)

/**
 * Result of reconciling the reminder rolling window after a medicine edit/delete or
 * after a device time-zone change, including minimum-interval conflict checking.
 */
data class ScheduleReconciliationResult(
    val reminders: List<ScheduledReminder>,
    val hasConflict: Boolean,
    val conflictWarningKey: String? = null,
    val conflictingRemindersDropped: List<ScheduledReminder> = emptyList()
)
