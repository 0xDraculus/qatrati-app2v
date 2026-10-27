package com.tabibak.reminders.domain.scheduling

import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.max

/**
 * Pure Kotlin scheduling engine with zero Android dependencies.
 * All time-sensitive operations take [ClockProvider] or an explicit [ZonedDateTime] parameter.
 */
object MedicationScheduler {

    const val DEFAULT_ROLLING_WINDOW_DAYS: Long = 7L
    const val DEFAULT_SNOOZE_MINUTES: Int = 15

    const val CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY: String =
        "warning_consult_doctor_pharmacist_min_interval"
    const val EXPLANATION_FIXED_SCHEDULE_KEY: String =
        "schedule_explanation_fixed_default"
    const val EXPLANATION_ADAPTIVE_WAKE_KEY: String =
        "schedule_explanation_adaptive_wake"
    const val EXPLANATION_ADAPTIVE_BLOCKED_CONFLICT_KEY: String =
        "schedule_explanation_adaptive_blocked_conflict"

    /**
     * Generates a rolling window of upcoming reminders from [windowStart] to
     * [windowStart] + [windowDays] days.
     *
     * Rules enforced:
     * 1. FIXED_INTERVAL, TIMES_PER_DAY, and WAKING_HOURS_ONLY are handled by separate algorithms;
     *    "4 times daily" is NEVER converted into "every 6 hours".
     * 2. Fixed-interval medicines keep their 24-hour schedule even during sleep, anchored to an
     *    immutable absolute Instant ([MedicineScheduleSpec.resolvedFixedAnchorInstant]) so changing
     *    time zones never shifts the physical interval grid.
     * 3. Start date in the future produces no reminders before [MedicineScheduleSpec.startDate].
     * 4. End date of the course produces no reminders after the end of [MedicineScheduleSpec.endDate].
     */
    fun generateRollingWindow(
        medicine: MedicineScheduleSpec,
        windowStart: ZonedDateTime,
        windowDays: Long = DEFAULT_ROLLING_WINDOW_DAYS,
        confirmedWakeTimesByDate: Map<LocalDate, ZonedDateTime> = emptyMap(),
        lastRecordedDoseTime: ZonedDateTime? = null
    ): List<ScheduledReminder> {
        if (!medicine.isActive || windowDays <= 0L) {
            return emptyList()
        }

        val windowEnd: ZonedDateTime = windowStart.plusDays(windowDays)
        val boundaryZone: ZoneId = if (medicine.scheduleType == ScheduleType.FIXED_INTERVAL) {
            medicine.creationZoneId
        } else {
            windowStart.zone
        }

        val courseStartInstant = medicine.startDate
            .atStartOfDay(boundaryZone)
            .toInstant()
        val courseEndExclusiveInstant = medicine.endDate
            ?.plusDays(1)
            ?.atStartOfDay(boundaryZone)
            ?.toInstant()

        if (windowEnd.toInstant().isBefore(courseStartInstant)) {
            return emptyList()
        }
        if (courseEndExclusiveInstant != null && !windowStart.toInstant().isBefore(courseEndExclusiveInstant)) {
            return emptyList()
        }

        return when (medicine.scheduleType) {
            ScheduleType.FIXED_INTERVAL -> generateFixedIntervalWindow(
                medicine = medicine,
                windowStart = windowStart,
                windowEnd = windowEnd
            )
            ScheduleType.TIMES_PER_DAY -> generateTimesPerDayWindow(
                medicine = medicine,
                windowStart = windowStart,
                windowEnd = windowEnd
            )
            ScheduleType.WAKING_HOURS_ONLY -> generateWakingHoursWindow(
                medicine = medicine,
                windowStart = windowStart,
                windowEnd = windowEnd,
                confirmedWakeTimesByDate = confirmedWakeTimesByDate,
                lastRecordedDoseTime = lastRecordedDoseTime
            )
        }
    }

    /**
     * Pure function used when the rolling window is refilled:
     * - Preserves existing reminders (keeping their [ScheduledReminder.status],
     *   [ScheduledReminder.snoozeCount], and snoozed [ScheduledReminder.effectiveTriggerTime]).
     * - Never recreates a reminder whose ID is in [completedReminderIds] (already has a dose record).
     */
    fun mergeRefill(
        existingReminders: List<ScheduledReminder>,
        regenerated: List<ScheduledReminder>,
        completedReminderIds: Set<String>
    ): List<ScheduledReminder> {
        val existingById = existingReminders.associateBy { it.reminderId }
        val merged = mutableListOf<ScheduledReminder>()

        merged.addAll(existingReminders)

        for (candidate in regenerated) {
            if (candidate.reminderId in existingById) {
                continue
            }
            if (candidate.reminderId in completedReminderIds) {
                continue
            }
            merged.add(candidate)
        }

        return merged.sortedBy { it.effectiveTriggerTime.toInstant() }
    }

    /**
     * Evaluates an optional wake-time adaptive schedule for a single local date.
     *
     * Medical safety rules enforced:
     * - Wake-time scheduling is OPTIONAL, off by default, and offered ONLY for non-FIXED_INTERVAL
     *   medicines where [MedicineScheduleSpec.allowsWakeAdaptation] is true AND
     *   [MedicineScheduleSpec.wakeAdaptationEnabledByUser] is true.
     * - Example: waking at 08:00 AM with a 6-hour (360-minute) interval suggests
     *   08:00 AM, 02:00 PM (14:00), and 08:00 PM (20:00) within waking hours.
     * - Never shortens the required interval or [MedicineScheduleSpec.minimumIntervalMinutes].
     * - Checks conflicts against:
     *   (a) [lastRecordedDoseTime],
     *   (b) [previousDayLastDoseTime] (or the previous day's last scheduled dose), and
     *   (c) [nextScheduledDoseTime] (or the next day's first scheduled dose).
     *   If any gap is shorter than [MedicineScheduleSpec.minimumIntervalMinutes], returns
     *   [IntervalConflictCheckResult.hasConflict] = true with [CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY].
     */
    fun evaluateWakeTimeAdaptation(
        medicine: MedicineScheduleSpec,
        confirmedWakeTime: ZonedDateTime,
        lastRecordedDoseTime: ZonedDateTime?,
        previousDayLastDoseTime: ZonedDateTime? = null,
        nextScheduledDoseTime: ZonedDateTime? = null
    ): WakeScheduleSuggestion {
        val targetDate: LocalDate = confirmedWakeTime.toLocalDate()
        val zone: ZoneId = confirmedWakeTime.zone

        if (!medicine.isActive ||
            targetDate.isBefore(medicine.startDate) ||
            (medicine.endDate != null && targetDate.isAfter(medicine.endDate))
        ) {
            val noConflict = IntervalConflictCheckResult(
                hasConflict = false,
                requiredMinimumMinutes = medicine.minimumIntervalMinutes
            )
            return WakeScheduleSuggestion(
                medicineId = medicine.id,
                isEligibleForAdaptive = false,
                modeLabel = ScheduleModeLabel.FIXED,
                explanationKey = EXPLANATION_FIXED_SCHEDULE_KEY,
                explanationArgs = emptyMap(),
                conflictCheck = noConflict,
                suggestedRemindersForDay = emptyList()
            )
        }

        val canAdapt = medicine.scheduleType != ScheduleType.FIXED_INTERVAL &&
            medicine.allowsWakeAdaptation &&
            medicine.wakeAdaptationEnabledByUser &&
            medicine.intervalMinutes != null

        if (!canAdapt) {
            val dayStart = targetDate.atStartOfDay(zone)
            val fixedForDay = generateRollingWindow(
                medicine = medicine,
                windowStart = dayStart,
                windowDays = 1L
            ).filter { it.plannedDoseTime.toLocalDate() == targetDate }

            return WakeScheduleSuggestion(
                medicineId = medicine.id,
                isEligibleForAdaptive = false,
                modeLabel = ScheduleModeLabel.FIXED,
                explanationKey = EXPLANATION_FIXED_SCHEDULE_KEY,
                explanationArgs = emptyMap(),
                conflictCheck = IntervalConflictCheckResult(
                    hasConflict = false,
                    requiredMinimumMinutes = medicine.minimumIntervalMinutes
                ),
                suggestedRemindersForDay = fixedForDay
            )
        }

        val safeIntervalMinutes = max(
            medicine.intervalMinutes ?: medicine.minimumIntervalMinutes,
            medicine.minimumIntervalMinutes
        )

        val candidateTimes = buildAdaptiveTimesForDay(
            targetDate = targetDate,
            wakeTime = confirmedWakeTime,
            wakingEnd = medicine.wakingWindowEnd,
            safeIntervalMinutes = safeIntervalMinutes,
            zone = zone
        )

        val nonAdaptiveBaseSpec = medicine.copy(wakeAdaptationEnabledByUser = false)

        val effectivePreviousDayLastDose: ZonedDateTime? = previousDayLastDoseTime ?: run {
            val prevDate = targetDate.minusDays(1)
            if (!prevDate.isBefore(medicine.startDate)) {
                generateRollingWindow(
                    medicine = nonAdaptiveBaseSpec,
                    windowStart = prevDate.atStartOfDay(zone),
                    windowDays = 1L
                ).filter { it.plannedDoseTime.toLocalDate() == prevDate }
                    .maxByOrNull { it.plannedDoseTime.toInstant() }
                    ?.plannedDoseTime
            } else {
                null
            }
        }

        val effectiveNextDayFirstDose: ZonedDateTime? = nextScheduledDoseTime ?: run {
            val nextDate = targetDate.plusDays(1)
            if (medicine.endDate == null || !nextDate.isAfter(medicine.endDate)) {
                generateRollingWindow(
                    medicine = nonAdaptiveBaseSpec,
                    windowStart = nextDate.atStartOfDay(zone),
                    windowDays = 1L
                ).filter { it.plannedDoseTime.toLocalDate() == nextDate }
                    .minByOrNull { it.plannedDoseTime.toInstant() }
                    ?.plannedDoseTime
            } else {
                null
            }
        }

        val conflictResult = checkMinimumIntervalConflict(
            medicine = medicine,
            lastRecordedDoseTime = lastRecordedDoseTime,
            proposedDoseTimes = candidateTimes,
            previousDayLastDoseTime = effectivePreviousDayLastDose,
            nextScheduledDoseTime = effectiveNextDayFirstDose
        )

        if (conflictResult.hasConflict) {
            val dayStart = targetDate.atStartOfDay(zone)
            val fallbackFixed = generateRollingWindow(
                medicine = nonAdaptiveBaseSpec,
                windowStart = dayStart,
                windowDays = 1L
            ).filter { it.plannedDoseTime.toLocalDate() == targetDate }

            return WakeScheduleSuggestion(
                medicineId = medicine.id,
                isEligibleForAdaptive = true,
                modeLabel = ScheduleModeLabel.FIXED,
                explanationKey = EXPLANATION_ADAPTIVE_BLOCKED_CONFLICT_KEY,
                explanationArgs = mapOf(
                    "minIntervalMinutes" to medicine.minimumIntervalMinutes.toString(),
                    "warningKey" to CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY
                ),
                conflictCheck = conflictResult,
                suggestedRemindersForDay = fallbackFixed
            )
        }

        val wakeTimeFormatted = formatHourMinute(confirmedWakeTime.toLocalTime())
        val intervalHoursText = if (safeIntervalMinutes % 60 == 0) {
            (safeIntervalMinutes / 60).toString()
        } else {
            safeIntervalMinutes.toString()
        }

        val adaptiveReminders = candidateTimes.map { doseTime ->
            ScheduledReminder(
                reminderId = buildReminderId(medicine.id, doseTime),
                medicineId = medicine.id,
                medicineName = medicine.name,
                doseAmount = medicine.doseAmount,
                plannedDoseTime = doseTime,
                effectiveTriggerTime = doseTime,
                status = ReminderStatus.PENDING,
                snoozeCount = 0,
                scheduleType = medicine.scheduleType,
                modeLabel = ScheduleModeLabel.ADAPTIVE,
                modeExplanationKey = EXPLANATION_ADAPTIVE_WAKE_KEY,
                modeExplanationArgs = mapOf(
                    "wakeTime" to wakeTimeFormatted,
                    "intervalHours" to intervalHoursText,
                    "intervalMinutes" to safeIntervalMinutes.toString()
                )
            )
        }

        return WakeScheduleSuggestion(
            medicineId = medicine.id,
            isEligibleForAdaptive = true,
            modeLabel = ScheduleModeLabel.ADAPTIVE,
            explanationKey = EXPLANATION_ADAPTIVE_WAKE_KEY,
            explanationArgs = mapOf(
                "wakeTime" to wakeTimeFormatted,
                "intervalHours" to intervalHoursText,
                "intervalMinutes" to safeIntervalMinutes.toString()
            ),
            conflictCheck = conflictResult,
            suggestedRemindersForDay = adaptiveReminders
        )
    }

    /**
     * Checks whether any proposed dose time violates [MedicineScheduleSpec.minimumIntervalMinutes]
     * relative to:
     * 1. [lastRecordedDoseTime]
     * 2. [previousDayLastDoseTime] (previous day's last dose)
     * 3. Adjacent proposed doses within [proposedDoseTimes]
     * 4. [nextScheduledDoseTime] (next scheduled dose, e.g., next day's first dose)
     *
     * If a conflict is detected, returns [IntervalConflictCheckResult.hasConflict] = true and
     * [CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY] telling the user to check with their doctor or pharmacist.
     */
    fun checkMinimumIntervalConflict(
        medicine: MedicineScheduleSpec,
        lastRecordedDoseTime: ZonedDateTime?,
        proposedDoseTimes: List<ZonedDateTime>,
        previousDayLastDoseTime: ZonedDateTime? = null,
        nextScheduledDoseTime: ZonedDateTime? = null
    ): IntervalConflictCheckResult {
        val minMinutes = medicine.minimumIntervalMinutes.toLong()
        val sortedProposed = proposedDoseTimes.sortedBy { it.toInstant() }

        if (lastRecordedDoseTime != null) {
            for (proposed in sortedProposed) {
                val gapMinutes = Duration.between(
                    lastRecordedDoseTime.toInstant(),
                    proposed.toInstant()
                ).toMinutes()
                if (gapMinutes < minMinutes) {
                    return IntervalConflictCheckResult(
                        hasConflict = true,
                        conflictWarningKey = CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY,
                        referenceDoseTime = lastRecordedDoseTime,
                        offendingProposedTime = proposed,
                        actualGapMinutes = gapMinutes,
                        requiredMinimumMinutes = medicine.minimumIntervalMinutes
                    )
                }
            }
        }

        if (previousDayLastDoseTime != null && sortedProposed.isNotEmpty()) {
            val firstProposed = sortedProposed.first()
            val gapFromPrevDay = Duration.between(
                previousDayLastDoseTime.toInstant(),
                firstProposed.toInstant()
            ).toMinutes()
            if (gapFromPrevDay < minMinutes) {
                return IntervalConflictCheckResult(
                    hasConflict = true,
                    conflictWarningKey = CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY,
                    referenceDoseTime = previousDayLastDoseTime,
                    offendingProposedTime = firstProposed,
                    actualGapMinutes = gapFromPrevDay,
                    requiredMinimumMinutes = medicine.minimumIntervalMinutes
                )
            }
        }

        for (i in 1 until sortedProposed.size) {
            val prev = sortedProposed[i - 1]
            val curr = sortedProposed[i]
            val gapMinutes = Duration.between(prev.toInstant(), curr.toInstant()).toMinutes()
            if (gapMinutes < minMinutes) {
                return IntervalConflictCheckResult(
                    hasConflict = true,
                    conflictWarningKey = CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY,
                    referenceDoseTime = prev,
                    offendingProposedTime = curr,
                    actualGapMinutes = gapMinutes,
                    requiredMinimumMinutes = medicine.minimumIntervalMinutes
                )
            }
        }

        if (nextScheduledDoseTime != null && sortedProposed.isNotEmpty()) {
            val lastProposed = sortedProposed.last()
            val gapToNextDose = Duration.between(
                lastProposed.toInstant(),
                nextScheduledDoseTime.toInstant()
            ).toMinutes()
            if (gapToNextDose < minMinutes) {
                return IntervalConflictCheckResult(
                    hasConflict = true,
                    conflictWarningKey = CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY,
                    referenceDoseTime = nextScheduledDoseTime,
                    offendingProposedTime = lastProposed,
                    actualGapMinutes = gapToNextDose,
                    requiredMinimumMinutes = medicine.minimumIntervalMinutes
                )
            }
        }

        return IntervalConflictCheckResult(
            hasConflict = false,
            conflictWarningKey = null,
            requiredMinimumMinutes = medicine.minimumIntervalMinutes
        )
    }

    /**
     * Handles the three notification/dashboard actions:
     * - Acts ONLY on [ReminderStatus.PENDING] reminders. If the target reminder is already
     *   [ReminderStatus.TAKEN] or [ReminderStatus.SKIPPED], returns the state unchanged with
     *   `recordedDose = null`.
     * - [DoseActionType.DOSE_TAKEN]: Marks the reminder as TAKEN and logs a single [DoseRecord].
     * - [DoseActionType.REMIND_ME_LATER] (Snooze): Changes ONLY [ScheduledReminder.effectiveTriggerTime].
     *   Never marks the dose as TAKEN and never alters [ScheduledReminder.plannedDoseTime] or future doses.
     * - [DoseActionType.SKIPPED]: Marks the reminder as SKIPPED and logs a [DoseRecord].
     */
    fun applyNotificationAction(
        targetReminderId: String,
        action: DoseActionType,
        actionTime: ZonedDateTime,
        currentWindowReminders: List<ScheduledReminder>,
        snoozeMinutes: Int = DEFAULT_SNOOZE_MINUTES
    ): DoseActionOutcome {
        require(snoozeMinutes > 0) { "Snooze minutes must be positive." }

        val targetIndex = currentWindowReminders.indexOfFirst { it.reminderId == targetReminderId }
        require(targetIndex >= 0) { "Reminder with ID $targetReminderId not found." }

        val target = currentWindowReminders[targetIndex]

        // Medical safety & idempotency guard: only PENDING reminders may transition or snooze.
        if (target.status != ReminderStatus.PENDING) {
            return DoseActionOutcome(
                updatedReminder = target,
                recordedDose = null,
                allRemindersInWindow = currentWindowReminders
            )
        }

        return when (action) {
            DoseActionType.REMIND_ME_LATER -> {
                val snoozedReminder = target.copy(
                    effectiveTriggerTime = actionTime.plusMinutes(snoozeMinutes.toLong()),
                    status = ReminderStatus.PENDING,
                    snoozeCount = target.snoozeCount + 1
                )
                val updatedList = currentWindowReminders.toMutableList().apply {
                    this[targetIndex] = snoozedReminder
                }
                DoseActionOutcome(
                    updatedReminder = snoozedReminder,
                    recordedDose = null,
                    allRemindersInWindow = updatedList
                )
            }

            DoseActionType.DOSE_TAKEN -> {
                val takenReminder = target.copy(
                    status = ReminderStatus.TAKEN
                )
                val record = DoseRecord(
                    recordId = "dose_${target.reminderId}_${actionTime.toInstant().toEpochMilli()}",
                    reminderId = target.reminderId,
                    medicineId = target.medicineId,
                    plannedDoseTime = target.plannedDoseTime,
                    actionTimestamp = actionTime,
                    status = ReminderStatus.TAKEN,
                    doseAmountRecorded = target.doseAmount,
                    isDoubledDose = false
                )
                val updatedList = currentWindowReminders.toMutableList().apply {
                    this[targetIndex] = takenReminder
                }
                DoseActionOutcome(
                    updatedReminder = takenReminder,
                    recordedDose = record,
                    allRemindersInWindow = updatedList
                )
            }

            DoseActionType.SKIPPED -> {
                val skippedReminder = target.copy(
                    status = ReminderStatus.SKIPPED
                )
                val record = DoseRecord(
                    recordId = "dose_${target.reminderId}_${actionTime.toInstant().toEpochMilli()}",
                    reminderId = target.reminderId,
                    medicineId = target.medicineId,
                    plannedDoseTime = target.plannedDoseTime,
                    actionTimestamp = actionTime,
                    status = ReminderStatus.SKIPPED,
                    doseAmountRecorded = target.doseAmount,
                    isDoubledDose = false
                )
                val updatedList = currentWindowReminders.toMutableList().apply {
                    this[targetIndex] = skippedReminder
                }
                DoseActionOutcome(
                    updatedReminder = skippedReminder,
                    recordedDose = record,
                    allRemindersInWindow = updatedList
                )
            }
        }
    }

    /**
     * Reconciles the rolling window when a medicine is edited or deleted:
     * - Immediately removes all PENDING reminders belonging to [changedMedicineId].
     * - Preserves any already-completed (TAKEN / SKIPPED) reminders in the list.
     * - Checks any newly generated reminder against [lastRecordedDoseTime] (and the latest TAKEN
     *   reminder for [changedMedicineId]) vs [MedicineScheduleSpec.minimumIntervalMinutes].
     * - If any new reminder violates [MedicineScheduleSpec.minimumIntervalMinutes], sets
     *   [ScheduleReconciliationResult.hasConflict] = true with [CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY]
     *   and does NOT silently schedule the conflicting reminder.
     */
    fun reconcileMedicineEditOrDelete(
        changedMedicineId: String,
        updatedMedicine: MedicineScheduleSpec?,
        existingReminders: List<ScheduledReminder>,
        now: ZonedDateTime,
        windowDays: Long = DEFAULT_ROLLING_WINDOW_DAYS,
        confirmedWakeTimesByDate: Map<LocalDate, ZonedDateTime> = emptyMap(),
        lastRecordedDoseTime: ZonedDateTime? = null
    ): ScheduleReconciliationResult {
        val retainedReminders = existingReminders.filter { reminder ->
            reminder.medicineId != changedMedicineId || reminder.status != ReminderStatus.PENDING
        }

        if (updatedMedicine == null || !updatedMedicine.isActive) {
            return ScheduleReconciliationResult(
                reminders = retainedReminders.sortedBy { it.effectiveTriggerTime.toInstant() },
                hasConflict = false,
                conflictWarningKey = null,
                conflictingRemindersDropped = emptyList()
            )
        }

        val latestTakenFromWindow = retainedReminders
            .filter { it.medicineId == changedMedicineId && it.status == ReminderStatus.TAKEN }
            .maxByOrNull { it.plannedDoseTime.toInstant() }
            ?.plannedDoseTime

        val effectiveLastTaken = maxInstantZoned(lastRecordedDoseTime, latestTakenFromWindow)

        val completedIdsForMed = retainedReminders
            .filter { it.medicineId == changedMedicineId && it.status != ReminderStatus.PENDING }
            .map { it.reminderId }
            .toSet()

        val rawRegenerated = generateRollingWindow(
            medicine = updatedMedicine,
            windowStart = now,
            windowDays = windowDays,
            confirmedWakeTimesByDate = confirmedWakeTimesByDate,
            lastRecordedDoseTime = effectiveLastTaken
        ).filter { it.reminderId !in completedIdsForMed }

        val safeRegenerated = mutableListOf<ScheduledReminder>()
        val droppedConflicts = mutableListOf<ScheduledReminder>()

        for (candidate in rawRegenerated) {
            if (effectiveLastTaken != null) {
                val gapMinutes = Duration.between(
                    effectiveLastTaken.toInstant(),
                    candidate.plannedDoseTime.toInstant()
                ).toMinutes()
                if (gapMinutes < updatedMedicine.minimumIntervalMinutes.toLong()) {
                    droppedConflicts.add(candidate)
                    continue
                }
            }
            safeRegenerated.add(candidate)
        }

        val hasConflict = droppedConflicts.isNotEmpty()
        return ScheduleReconciliationResult(
            reminders = (retainedReminders + safeRegenerated)
                .sortedBy { it.effectiveTriggerTime.toInstant() },
            hasConflict = hasConflict,
            conflictWarningKey = if (hasConflict) CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY else null,
            conflictingRemindersDropped = droppedConflicts
        )
    }

    /**
     * Recomputes the rolling window when the device's time zone changes:
     * - Converts completed (TAKEN / SKIPPED) reminders to [nowInNewZone]'s zone.
     * - Regenerates future PENDING reminders in the new zone.
     * - Checks each medicine's regenerated reminders against [lastRecordedDoseTimesByMedicine]
     *   (and any TAKEN reminder in [existingReminders]) vs [MedicineScheduleSpec.minimumIntervalMinutes].
     * - If any new reminder violates the minimum interval, returns
     *   [ScheduleReconciliationResult.hasConflict] = true with [CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY]
     *   and does NOT silently schedule the conflicting reminder.
     */
    fun recalculateForTimeZoneChange(
        medicines: List<MedicineScheduleSpec>,
        existingReminders: List<ScheduledReminder>,
        nowInNewZone: ZonedDateTime,
        windowDays: Long = DEFAULT_ROLLING_WINDOW_DAYS,
        lastRecordedDoseTimesByMedicine: Map<String, ZonedDateTime> = emptyMap()
    ): ScheduleReconciliationResult {
        val completedReminders = existingReminders
            .filter { it.status != ReminderStatus.PENDING }
            .map {
                it.copy(
                    plannedDoseTime = it.plannedDoseTime.withZoneSameInstant(nowInNewZone.zone),
                    effectiveTriggerTime = it.effectiveTriggerTime.withZoneSameInstant(nowInNewZone.zone)
                )
            }

        val completedIds = completedReminders.map { it.reminderId }.toSet()
        val safePending = mutableListOf<ScheduledReminder>()
        val droppedConflicts = mutableListOf<ScheduledReminder>()

        for (medicine in medicines.filter { it.isActive }) {
            val latestTakenFromWindow = completedReminders
                .filter { it.medicineId == medicine.id && it.status == ReminderStatus.TAKEN }
                .maxByOrNull { it.plannedDoseTime.toInstant() }
                ?.plannedDoseTime

            val effectiveLastTaken = maxInstantZoned(
                lastRecordedDoseTimesByMedicine[medicine.id],
                latestTakenFromWindow
            )

            val candidates = generateRollingWindow(
                medicine = medicine,
                windowStart = nowInNewZone,
                windowDays = windowDays,
                lastRecordedDoseTime = effectiveLastTaken
            ).filter { it.reminderId !in completedIds }

            for (candidate in candidates) {
                if (effectiveLastTaken != null) {
                    val gapMinutes = Duration.between(
                        effectiveLastTaken.toInstant(),
                        candidate.plannedDoseTime.toInstant()
                    ).toMinutes()
                    if (gapMinutes < medicine.minimumIntervalMinutes.toLong()) {
                        droppedConflicts.add(candidate)
                        continue
                    }
                }
                safePending.add(candidate)
            }
        }

        val hasConflict = droppedConflicts.isNotEmpty()
        return ScheduleReconciliationResult(
            reminders = (completedReminders + safePending)
                .sortedBy { it.effectiveTriggerTime.toInstant() },
            hasConflict = hasConflict,
            conflictWarningKey = if (hasConflict) CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY else null,
            conflictingRemindersDropped = droppedConflicts
        )
    }

    // ---- Internal Schedule Generators ----

    private fun generateFixedIntervalWindow(
        medicine: MedicineScheduleSpec,
        windowStart: ZonedDateTime,
        windowEnd: ZonedDateTime
    ): List<ScheduledReminder> {
        val displayZone = windowStart.zone
        val intervalMinutes = requireNotNull(medicine.intervalMinutes).toLong()

        // Anchored to the immutable creation Instant so a time-zone change never shifts the grid
        val firstCourseInstant = medicine.resolvedFixedAnchorInstant()
        val windowStartInstant = windowStart.toInstant()
        val windowEndInstant = windowEnd.toInstant()

        val courseEndExclusiveInstant = medicine.endDate
            ?.plusDays(1)
            ?.atStartOfDay(medicine.creationZoneId)
            ?.toInstant()

        val stepDuration = Duration.ofMinutes(intervalMinutes)

        var currentInstant = if (windowStartInstant.isAfter(firstCourseInstant)) {
            val elapsedMillis = Duration.between(firstCourseInstant, windowStartInstant).toMillis()
            val stepMillis = stepDuration.toMillis()
            val stepsElapsed = elapsedMillis / stepMillis
            val candidate = firstCourseInstant.plusMillis(stepsElapsed * stepMillis)
            if (candidate.isBefore(windowStartInstant)) {
                candidate.plus(stepDuration)
            } else {
                candidate
            }
        } else {
            firstCourseInstant
        }

        val fixedReminders = mutableListOf<ScheduledReminder>()
        while (!currentInstant.isAfter(windowEndInstant)) {
            if (courseEndExclusiveInstant != null && !currentInstant.isBefore(courseEndExclusiveInstant)) {
                break
            }
            val doseZoned = ZonedDateTime.ofInstant(currentInstant, displayZone)
            fixedReminders.add(
                ScheduledReminder(
                    reminderId = buildReminderId(medicine.id, doseZoned),
                    medicineId = medicine.id,
                    medicineName = medicine.name,
                    doseAmount = medicine.doseAmount,
                    plannedDoseTime = doseZoned,
                    effectiveTriggerTime = doseZoned,
                    status = ReminderStatus.PENDING,
                    snoozeCount = 0,
                    scheduleType = ScheduleType.FIXED_INTERVAL,
                    modeLabel = ScheduleModeLabel.FIXED,
                    modeExplanationKey = EXPLANATION_FIXED_SCHEDULE_KEY
                )
            )
            currentInstant = currentInstant.plus(stepDuration)
        }

        return fixedReminders
    }

    private fun generateTimesPerDayWindow(
        medicine: MedicineScheduleSpec,
        windowStart: ZonedDateTime,
        windowEnd: ZonedDateTime
    ): List<ScheduledReminder> {
        val zone = windowStart.zone
        val sortedDailyTimes = medicine.explicitDailyTimes.sorted()
        val windowStartInstant = windowStart.toInstant()
        val windowEndInstant = windowEnd.toInstant()

        var currentDate = maxOf(medicine.startDate, windowStart.toLocalDate())
        val lastDate = if (medicine.endDate != null) {
            minOf(medicine.endDate, windowEnd.toLocalDate())
        } else {
            windowEnd.toLocalDate()
        }

        val reminders = mutableListOf<ScheduledReminder>()
        while (!currentDate.isAfter(lastDate)) {
            for (localTime in sortedDailyTimes) {
                val doseZoned = currentDate.atTime(localTime).atZone(zone)
                val inst = doseZoned.toInstant()
                if (!inst.isBefore(windowStartInstant) && !inst.isAfter(windowEndInstant)) {
                    reminders.add(
                        ScheduledReminder(
                            reminderId = buildReminderId(medicine.id, doseZoned),
                            medicineId = medicine.id,
                            medicineName = medicine.name,
                            doseAmount = medicine.doseAmount,
                            plannedDoseTime = doseZoned,
                            effectiveTriggerTime = doseZoned,
                            status = ReminderStatus.PENDING,
                            snoozeCount = 0,
                            scheduleType = ScheduleType.TIMES_PER_DAY,
                            modeLabel = ScheduleModeLabel.FIXED,
                            modeExplanationKey = EXPLANATION_FIXED_SCHEDULE_KEY
                        )
                    )
                }
            }
            currentDate = currentDate.plusDays(1)
        }

        return reminders.sortedBy { it.plannedDoseTime.toInstant() }
    }

    private fun generateWakingHoursWindow(
        medicine: MedicineScheduleSpec,
        windowStart: ZonedDateTime,
        windowEnd: ZonedDateTime,
        confirmedWakeTimesByDate: Map<LocalDate, ZonedDateTime>,
        lastRecordedDoseTime: ZonedDateTime?
    ): List<ScheduledReminder> {
        val zone = windowStart.zone
        val intervalMinutes = max(
            requireNotNull(medicine.intervalMinutes),
            medicine.minimumIntervalMinutes
        )
        val windowStartInstant = windowStart.toInstant()
        val windowEndInstant = windowEnd.toInstant()

        var currentDate = maxOf(medicine.startDate, windowStart.toLocalDate())
        val lastDate = if (medicine.endDate != null) {
            minOf(medicine.endDate, windowEnd.toLocalDate())
        } else {
            windowEnd.toLocalDate()
        }

        val reminders = mutableListOf<ScheduledReminder>()
        while (!currentDate.isAfter(lastDate)) {
            val confirmedWake = confirmedWakeTimesByDate[currentDate]
            if (confirmedWake != null && medicine.allowsWakeAdaptation && medicine.wakeAdaptationEnabledByUser) {
                val suggestion = evaluateWakeTimeAdaptation(
                    medicine = medicine,
                    confirmedWakeTime = confirmedWake,
                    lastRecordedDoseTime = lastRecordedDoseTime
                )
                if (suggestion.isEligibleForAdaptive && !suggestion.conflictCheck.hasConflict) {
                    reminders.addAll(
                        suggestion.suggestedRemindersForDay.filter {
                            val inst = it.plannedDoseTime.toInstant()
                            !inst.isBefore(windowStartInstant) && !inst.isAfter(windowEndInstant)
                        }
                    )
                    currentDate = currentDate.plusDays(1)
                    continue
                }
            }

            var slotTime: LocalTime = medicine.wakingWindowStart
            while (!slotTime.isAfter(medicine.wakingWindowEnd)) {
                val doseZoned = currentDate.atTime(slotTime).atZone(zone)
                val inst = doseZoned.toInstant()
                if (!inst.isBefore(windowStartInstant) && !inst.isAfter(windowEndInstant)) {
                    reminders.add(
                        ScheduledReminder(
                            reminderId = buildReminderId(medicine.id, doseZoned),
                            medicineId = medicine.id,
                            medicineName = medicine.name,
                            doseAmount = medicine.doseAmount,
                            plannedDoseTime = doseZoned,
                            effectiveTriggerTime = doseZoned,
                            status = ReminderStatus.PENDING,
                            snoozeCount = 0,
                            scheduleType = ScheduleType.WAKING_HOURS_ONLY,
                            modeLabel = ScheduleModeLabel.FIXED,
                            modeExplanationKey = EXPLANATION_FIXED_SCHEDULE_KEY
                        )
                    )
                }
                val nextSlot = slotTime.plusMinutes(intervalMinutes.toLong())
                if (nextSlot.isBefore(slotTime)) {
                    break
                }
                slotTime = nextSlot
            }

            currentDate = currentDate.plusDays(1)
        }

        return reminders.sortedBy { it.plannedDoseTime.toInstant() }
    }

    private fun buildAdaptiveTimesForDay(
        targetDate: LocalDate,
        wakeTime: ZonedDateTime,
        wakingEnd: LocalTime,
        safeIntervalMinutes: Int,
        zone: ZoneId
    ): List<ZonedDateTime> {
        val result = mutableListOf<ZonedDateTime>()
        var currentTime: LocalTime = wakeTime.toLocalTime()
        while (!currentTime.isAfter(wakingEnd)) {
            result.add(targetDate.atTime(currentTime).atZone(zone))
            val nextTime = currentTime.plusMinutes(safeIntervalMinutes.toLong())
            if (nextTime.isBefore(currentTime)) {
                break
            }
            currentTime = nextTime
        }
        return result
    }

    private fun maxInstantZoned(a: ZonedDateTime?, b: ZonedDateTime?): ZonedDateTime? {
        if (a == null) return b
        if (b == null) return a
        return if (a.toInstant().isAfter(b.toInstant())) a else b
    }

    private fun buildReminderId(medicineId: String, plannedDoseTime: ZonedDateTime): String {
        return "${medicineId}_${plannedDoseTime.toInstant().epochSecond}"
    }

    private fun formatHourMinute(time: LocalTime): String {
        val hh = time.hour.toString().padStart(2, '0')
        val mm = time.minute.toString().padStart(2, '0')
        return "$hh:$mm"
    }
}
