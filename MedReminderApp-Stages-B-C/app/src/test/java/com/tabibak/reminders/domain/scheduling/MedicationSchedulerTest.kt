package com.tabibak.reminders.domain.scheduling

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class MedicationSchedulerTest {

    private val baghdadZone: ZoneId = ZoneId.of("Asia/Baghdad")

    @Test
    fun fixedInterval_keepsScheduleDuringSleep_andCrossesMidnight() {
        val startDate = LocalDate.of(2026, 10, 27)
        val clock = ClockProvider {
            ZonedDateTime.of(startDate, LocalTime.of(6, 0), baghdadZone)
        }

        val antibiotic = MedicineScheduleSpec(
            id = "med_amox",
            name = "Amoxicillin 500mg",
            doseAmount = "1 capsule",
            dosageForm = DosageForm.CAPSULE,
            timingInstructions = "Every 6 hours around the clock",
            startDate = startDate,
            endDate = startDate.plusDays(5),
            scheduleType = ScheduleType.FIXED_INTERVAL,
            intervalMinutes = 360,
            fixedIntervalAnchorTime = LocalTime.of(6, 0),
            creationZoneId = baghdadZone,
            minimumIntervalMinutes = 300
        )

        val window = MedicationScheduler.generateRollingWindow(
            medicine = antibiotic,
            windowStart = clock.now(),
            windowDays = 2L
        )

        // Over 48 hours inclusive of start and end (0h, 6h, 12h, 18h, 24h, 30h, 36h, 42h, 48h) -> 9 doses
        assertEquals(9, window.size)
        assertEquals(LocalTime.of(6, 0), window[0].plannedDoseTime.toLocalTime())
        assertEquals(LocalTime.of(12, 0), window[1].plannedDoseTime.toLocalTime())
        assertEquals(LocalTime.of(18, 0), window[2].plannedDoseTime.toLocalTime())
        // 00:00 (midnight / during sleep) must be preserved for FIXED_INTERVAL
        assertEquals(LocalTime.of(0, 0), window[3].plannedDoseTime.toLocalTime())
        assertEquals(startDate.plusDays(1), window[3].plannedDoseTime.toLocalDate())
        assertEquals(LocalTime.of(6, 0), window[4].plannedDoseTime.toLocalTime())

        assertTrue(window.all { it.scheduleType == ScheduleType.FIXED_INTERVAL })
        assertTrue(window.all { it.modeLabel == ScheduleModeLabel.FIXED })
    }

    @Test
    fun timesPerDay_fourTimesDaily_isNeverConvertedIntoEverySixHours() {
        val startDate = LocalDate.of(2026, 10, 27)
        val now = ZonedDateTime.of(startDate, LocalTime.of(7, 0), baghdadZone)

        // 4 times daily at non-6-hour clinical meal/bedtime slots
        val explicitSlots = listOf(
            LocalTime.of(8, 0),
            LocalTime.of(12, 30),
            LocalTime.of(17, 0),
            LocalTime.of(21, 30)
        )

        val eyeDrops = MedicineScheduleSpec(
            id = "med_drops_4x",
            name = "Lubricating Eye Drops",
            doseAmount = "1 drop each eye",
            dosageForm = DosageForm.EYE_DROPS,
            timingInstructions = "4 times daily",
            startDate = startDate,
            endDate = startDate.plusDays(7),
            scheduleType = ScheduleType.TIMES_PER_DAY,
            dosesPerDayCount = 4,
            explicitDailyTimes = explicitSlots,
            minimumIntervalMinutes = 180
        )

        val reminders = MedicationScheduler.generateRollingWindow(
            medicine = eyeDrops,
            windowStart = now,
            windowDays = 1L
        )

        assertEquals(4, reminders.size)
        assertEquals(explicitSlots, reminders.map { it.plannedDoseTime.toLocalTime() })
        assertNull(eyeDrops.intervalMinutes)
        assertTrue(reminders.all { it.scheduleType == ScheduleType.TIMES_PER_DAY })

        // Verify that creating TIMES_PER_DAY without explicit times throws rather than silently converting to 24h/4
        var threwException = false
        try {
            MedicineScheduleSpec(
                id = "invalid_4x",
                name = "Test Med",
                doseAmount = "1 tablet",
                dosageForm = DosageForm.TABLET,
                timingInstructions = "4 times daily",
                startDate = startDate,
                endDate = null,
                scheduleType = ScheduleType.TIMES_PER_DAY,
                dosesPerDayCount = 4,
                explicitDailyTimes = emptyList(),
                minimumIntervalMinutes = 180
            )
        } catch (e: IllegalArgumentException) {
            threwException = true
        }
        assertTrue("TIMES_PER_DAY must reject missing explicitDailyTimes instead of converting to every 6h", threwException)
    }

    @Test
    fun wakingHoursOnly_schedulesOnlyWithinWakingBounds_neverDuringSleep() {
        val startDate = LocalDate.of(2026, 10, 27)
        val now = ZonedDateTime.of(startDate, LocalTime.of(0, 0), baghdadZone)

        val wakingDrops = MedicineScheduleSpec(
            id = "med_waking",
            name = "Daytime Eye Drops",
            doseAmount = "2 drops",
            dosageForm = DosageForm.EYE_DROPS,
            timingInstructions = "Every 4 hours during waking hours only",
            startDate = startDate,
            endDate = startDate.plusDays(1),
            scheduleType = ScheduleType.WAKING_HOURS_ONLY,
            intervalMinutes = 240,
            wakingWindowStart = LocalTime.of(8, 0),
            wakingWindowEnd = LocalTime.of(22, 0),
            minimumIntervalMinutes = 240
        )

        val reminders = MedicationScheduler.generateRollingWindow(
            medicine = wakingDrops,
            windowStart = now,
            windowDays = 1L
        ).filter { it.plannedDoseTime.toLocalDate() == startDate }

        // 08:00, 12:00, 16:00, 20:00 (next would be 00:00 which is outside waking hours 08:00..22:00)
        assertEquals(
            listOf(
                LocalTime.of(8, 0),
                LocalTime.of(12, 0),
                LocalTime.of(16, 0),
                LocalTime.of(20, 0)
            ),
            reminders.map { it.plannedDoseTime.toLocalTime() }
        )
    }

    @Test
    fun wakeTimeAdaptive_wakeAt8AmWith6HourInterval_gives8Am2Pm8Pm_andIsOffByDefault() {
        val date = LocalDate.of(2026, 10, 27)
        val wakeAt8Am = ZonedDateTime.of(date, LocalTime.of(8, 0), baghdadZone)

        // 1. Default spec has wakeAdaptationEnabledByUser = false
        val defaultSpec = MedicineScheduleSpec(
            id = "med_wake_opt",
            name = "Refresh Tears",
            doseAmount = "1 drop",
            dosageForm = DosageForm.EYE_DROPS,
            timingInstructions = "Start at wake-up and repeat every 6 hours while awake",
            startDate = date,
            endDate = date.plusDays(10),
            scheduleType = ScheduleType.WAKING_HOURS_ONLY,
            intervalMinutes = 360,
            wakingWindowStart = LocalTime.of(7, 0),
            wakingWindowEnd = LocalTime.of(22, 0),
            minimumIntervalMinutes = 360,
            allowsWakeAdaptation = true
        )
        assertFalse("Wake-time scheduling must be OFF by default", defaultSpec.wakeAdaptationEnabledByUser)

        val disabledEval = MedicationScheduler.evaluateWakeTimeAdaptation(
            medicine = defaultSpec,
            confirmedWakeTime = wakeAt8Am,
            lastRecordedDoseTime = null
        )
        assertFalse(disabledEval.isEligibleForAdaptive)
        assertEquals(ScheduleModeLabel.FIXED, disabledEval.modeLabel)

        // 2. User explicitly enables wake adaptation for this medicine
        val enabledSpec = defaultSpec.copy(wakeAdaptationEnabledByUser = true)
        val adaptiveEval = MedicationScheduler.evaluateWakeTimeAdaptation(
            medicine = enabledSpec,
            confirmedWakeTime = wakeAt8Am,
            lastRecordedDoseTime = null
        )

        assertTrue(adaptiveEval.isEligibleForAdaptive)
        assertFalse(adaptiveEval.conflictCheck.hasConflict)
        assertEquals(ScheduleModeLabel.ADAPTIVE, adaptiveEval.modeLabel)
        assertEquals(MedicationScheduler.EXPLANATION_ADAPTIVE_WAKE_KEY, adaptiveEval.explanationKey)

        // Wake at 8:00 AM + every 6 hours -> 8:00 AM (08:00), 2:00 PM (14:00), 8:00 PM (20:00)
        assertEquals(
            listOf(
                LocalTime.of(8, 0),
                LocalTime.of(14, 0),
                LocalTime.of(20, 0)
            ),
            adaptiveEval.suggestedRemindersForDay.map { it.plannedDoseTime.toLocalTime() }
        )
        assertTrue(adaptiveEval.suggestedRemindersForDay.all { it.modeLabel == ScheduleModeLabel.ADAPTIVE })
    }

    @Test
    fun fixedInterval_rejectsAllowsWakeAdaptationInInit() {
        val date = LocalDate.of(2026, 10, 27)
        var threwForAllowsWake = false
        try {
            MedicineScheduleSpec(
                id = "med_fixed_no_wake",
                name = "Antibiotic 6h",
                doseAmount = "1 capsule",
                dosageForm = DosageForm.CAPSULE,
                timingInstructions = "Every 6 hours",
                startDate = date,
                endDate = date.plusDays(5),
                scheduleType = ScheduleType.FIXED_INTERVAL,
                intervalMinutes = 360,
                fixedIntervalAnchorTime = LocalTime.of(6, 0),
                minimumIntervalMinutes = 360,
                allowsWakeAdaptation = true
            )
        } catch (e: IllegalArgumentException) {
            threwForAllowsWake = true
        }
        assertTrue("FIXED_INTERVAL must reject allowsWakeAdaptation = true", threwForAllowsWake)
    }

    @Test
    fun wakeTimeAdaptive_checksConflictWithPreviousDayLastDose_andNextScheduledDose() {
        val date = LocalDate.of(2026, 10, 28)
        val wakingMed = MedicineScheduleSpec(
            id = "med_wake_bounds",
            name = "Gel Eye Drops",
            doseAmount = "1 drop",
            dosageForm = DosageForm.EYE_DROPS,
            timingInstructions = "Every 6 hours during waking hours",
            startDate = date.minusDays(2),
            endDate = date.plusDays(5),
            scheduleType = ScheduleType.WAKING_HOURS_ONLY,
            intervalMinutes = 360,
            wakingWindowStart = LocalTime.of(7, 0),
            wakingWindowEnd = LocalTime.of(23, 0),
            minimumIntervalMinutes = 360,
            allowsWakeAdaptation = true,
            wakeAdaptationEnabledByUser = true
        )

        // Case A: Conflict with previous day's late dose (yesterday 23:30 -> today wake at 04:00 is only 270 min < 360 min)
        val prevDayLateDose = ZonedDateTime.of(date.minusDays(1), LocalTime.of(23, 30), baghdadZone)
        val earlyWakeToday = ZonedDateTime.of(date, LocalTime.of(4, 0), baghdadZone)

        val prevConflictEval = MedicationScheduler.evaluateWakeTimeAdaptation(
            medicine = wakingMed,
            confirmedWakeTime = earlyWakeToday,
            lastRecordedDoseTime = null,
            previousDayLastDoseTime = prevDayLateDose
        )
        assertTrue(prevConflictEval.conflictCheck.hasConflict)
        assertEquals(
            MedicationScheduler.CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY,
            prevConflictEval.conflictCheck.conflictWarningKey
        )
        assertEquals(270L, prevConflictEval.conflictCheck.actualGapMinutes)

        // Case B: Conflict with next day's first scheduled dose
        // Wake at 10:30 -> 10:30, 16:30, 22:30. Next scheduled dose at 03:30 tomorrow is only 300 min (< 360 min)
        val wakeAt1030 = ZonedDateTime.of(date, LocalTime.of(10, 30), baghdadZone)
        val nextDayEarlyScheduled = ZonedDateTime.of(date.plusDays(1), LocalTime.of(3, 30), baghdadZone)

        val nextConflictEval = MedicationScheduler.evaluateWakeTimeAdaptation(
            medicine = wakingMed,
            confirmedWakeTime = wakeAt1030,
            lastRecordedDoseTime = null,
            nextScheduledDoseTime = nextDayEarlyScheduled
        )
        assertTrue(nextConflictEval.conflictCheck.hasConflict)
        assertEquals(
            MedicationScheduler.CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY,
            nextConflictEval.conflictCheck.conflictWarningKey
        )
        assertEquals(300L, nextConflictEval.conflictCheck.actualGapMinutes)
    }

    @Test
    fun snooze_changesOnlyReminderTime_neverMarksDoseTaken_andNeverChangesTreatmentSchedule() {
        val date = LocalDate.of(2026, 10, 27)
        val now = ZonedDateTime.of(date, LocalTime.of(8, 0), baghdadZone)

        val spec = MedicineScheduleSpec(
            id = "med_snooze",
            name = "Timolol Eye Drops",
            doseAmount = "1 drop",
            dosageForm = DosageForm.EYE_DROPS,
            timingInstructions = "Every 12 hours",
            startDate = date,
            endDate = date.plusDays(3),
            scheduleType = ScheduleType.FIXED_INTERVAL,
            intervalMinutes = 720,
            fixedIntervalAnchorTime = LocalTime.of(8, 0),
            creationZoneId = baghdadZone,
            minimumIntervalMinutes = 600
        )

        val initialWindow = MedicationScheduler.generateRollingWindow(spec, now, windowDays = 2L)
        val firstReminder = initialWindow[0]
        val secondReminder = initialWindow[1]

        val actionTime = now.plusMinutes(2) // User taps "Remind me later" at 08:02
        val outcome = MedicationScheduler.applyNotificationAction(
            targetReminderId = firstReminder.reminderId,
            action = DoseActionType.REMIND_ME_LATER,
            actionTime = actionTime,
            currentWindowReminders = initialWindow,
            snoozeMinutes = 15
        )

        // 1. Only effectiveTriggerTime changed to 08:17
        assertEquals(actionTime.plusMinutes(15), outcome.updatedReminder.effectiveTriggerTime)
        // 2. Planned dose time is untouched (still 08:00)
        assertEquals(firstReminder.plannedDoseTime, outcome.updatedReminder.plannedDoseTime)
        // 3. Status is still PENDING (NOT TAKEN) and no DoseRecord was written
        assertEquals(ReminderStatus.PENDING, outcome.updatedReminder.status)
        assertNull(outcome.recordedDose)
        assertEquals(1, outcome.updatedReminder.snoozeCount)
        // 4. Subsequent dose at 20:00 is completely unchanged
        assertEquals(secondReminder, outcome.allRemindersInWindow[1])
    }

    @Test
    fun applyNotificationAction_onlyActsOnPending_snoozeAfterTaken_takenTwice_skippedThenTaken() {
        val date = LocalDate.of(2026, 10, 27)
        val now = ZonedDateTime.of(date, LocalTime.of(8, 0), baghdadZone)

        val spec = MedicineScheduleSpec(
            id = "med_idempotent",
            name = "Brimonidine Drops",
            doseAmount = "1 drop",
            dosageForm = DosageForm.EYE_DROPS,
            timingInstructions = "Twice daily",
            startDate = date,
            endDate = date.plusDays(2),
            scheduleType = ScheduleType.TIMES_PER_DAY,
            dosesPerDayCount = 2,
            explicitDailyTimes = listOf(LocalTime.of(8, 0), LocalTime.of(20, 0)),
            minimumIntervalMinutes = 360
        )

        val window = MedicationScheduler.generateRollingWindow(spec, now, windowDays = 1L)
        val firstId = window[0].reminderId
        val secondId = window[1].reminderId

        // 1. First DOSE_TAKEN transitions PENDING -> TAKEN and creates 1 DoseRecord
        val firstTaken = MedicationScheduler.applyNotificationAction(
            targetReminderId = firstId,
            action = DoseActionType.DOSE_TAKEN,
            actionTime = now.plusMinutes(1),
            currentWindowReminders = window
        )
        assertEquals(ReminderStatus.TAKEN, firstTaken.updatedReminder.status)
        assertNotNull(firstTaken.recordedDose)

        // 2. Snooze (REMIND_ME_LATER) after TAKEN must stay TAKEN, not change trigger time, and return recordedDose = null
        val snoozeAfterTaken = MedicationScheduler.applyNotificationAction(
            targetReminderId = firstId,
            action = DoseActionType.REMIND_ME_LATER,
            actionTime = now.plusMinutes(5),
            currentWindowReminders = firstTaken.allRemindersInWindow
        )
        assertEquals(ReminderStatus.TAKEN, snoozeAfterTaken.updatedReminder.status)
        assertEquals(0, snoozeAfterTaken.updatedReminder.snoozeCount)
        assertEquals(firstTaken.updatedReminder.effectiveTriggerTime, snoozeAfterTaken.updatedReminder.effectiveTriggerTime)
        assertNull(snoozeAfterTaken.recordedDose)

        // 3. DOSE_TAKEN a second time on the same reminder returns recordedDose = null (exactly one DoseRecord created)
        val takenAgain = MedicationScheduler.applyNotificationAction(
            targetReminderId = firstId,
            action = DoseActionType.DOSE_TAKEN,
            actionTime = now.plusMinutes(10),
            currentWindowReminders = firstTaken.allRemindersInWindow
        )
        assertEquals(ReminderStatus.TAKEN, takenAgain.updatedReminder.status)
        assertNull(takenAgain.recordedDose)

        // 4. SKIPPED followed by DOSE_TAKEN does not overwrite SKIPPED and returns recordedDose = null
        val firstSkipped = MedicationScheduler.applyNotificationAction(
            targetReminderId = secondId,
            action = DoseActionType.SKIPPED,
            actionTime = now.plusHours(12),
            currentWindowReminders = firstTaken.allRemindersInWindow
        )
        assertEquals(ReminderStatus.SKIPPED, firstSkipped.updatedReminder.status)
        assertNotNull(firstSkipped.recordedDose)

        val takenAfterSkipped = MedicationScheduler.applyNotificationAction(
            targetReminderId = secondId,
            action = DoseActionType.DOSE_TAKEN,
            actionTime = now.plusHours(12).plusMinutes(5),
            currentWindowReminders = firstSkipped.allRemindersInWindow
        )
        assertEquals(ReminderStatus.SKIPPED, takenAfterSkipped.updatedReminder.status)
        assertNull(takenAfterSkipped.recordedDose)
    }

    @Test
    fun skippedAndTaken_recordedCorrectly_andDoesNotAlterSubsequentDoseAmountOrSchedule() {
        val date = LocalDate.of(2026, 10, 27)
        val now = ZonedDateTime.of(date, LocalTime.of(8, 0), baghdadZone)

        val spec = MedicineScheduleSpec(
            id = "med_safety",
            name = "Metformin 500mg",
            doseAmount = "1 tablet",
            dosageForm = DosageForm.TABLET,
            timingInstructions = "Twice daily",
            startDate = date,
            endDate = date.plusDays(3),
            scheduleType = ScheduleType.TIMES_PER_DAY,
            dosesPerDayCount = 2,
            explicitDailyTimes = listOf(LocalTime.of(8, 0), LocalTime.of(20, 0)),
            minimumIntervalMinutes = 480
        )

        val window = MedicationScheduler.generateRollingWindow(spec, now, windowDays = 2L)
        val morningReminder = window[0]
        val eveningReminderBeforeSkip = window[1]

        // Mark morning dose as SKIPPED
        val skipOutcome = MedicationScheduler.applyNotificationAction(
            targetReminderId = morningReminder.reminderId,
            action = DoseActionType.SKIPPED,
            actionTime = now.plusMinutes(10),
            currentWindowReminders = window
        )

        assertEquals(ReminderStatus.SKIPPED, skipOutcome.updatedReminder.status)
        assertNotNull(skipOutcome.recordedDose)
        assertEquals(ReminderStatus.SKIPPED, skipOutcome.recordedDose?.status)
        assertFalse(skipOutcome.recordedDose!!.isDoubledDose)

        // Subsequent evening dose is completely untouched in doseAmount, plannedDoseTime, and trigger time
        val eveningReminderAfterSkip = skipOutcome.allRemindersInWindow[1]
        assertEquals(eveningReminderBeforeSkip, eveningReminderAfterSkip)
        assertEquals("1 tablet", eveningReminderAfterSkip.doseAmount)

        // Mark evening dose as DOSE_TAKEN
        val takenOutcome = MedicationScheduler.applyNotificationAction(
            targetReminderId = eveningReminderAfterSkip.reminderId,
            action = DoseActionType.DOSE_TAKEN,
            actionTime = now.plusHours(12),
            currentWindowReminders = skipOutcome.allRemindersInWindow
        )

        assertEquals(ReminderStatus.TAKEN, takenOutcome.updatedReminder.status)
        assertNotNull(takenOutcome.recordedDose)
        assertEquals(ReminderStatus.TAKEN, takenOutcome.recordedDose?.status)
        assertFalse(takenOutcome.recordedDose!!.isDoubledDose)
    }

    @Test
    fun minimumIntervalConflict_triggersDoctorPharmacistWarning() {
        val date = LocalDate.of(2026, 10, 27)
        val spec = MedicineScheduleSpec(
            id = "med_conflict",
            name = "Prednisolone Eye Drops",
            doseAmount = "1 drop",
            dosageForm = DosageForm.EYE_DROPS,
            timingInstructions = "Every 6 hours while awake",
            startDate = date.minusDays(1),
            endDate = date.plusDays(5),
            scheduleType = ScheduleType.WAKING_HOURS_ONLY,
            intervalMinutes = 360,
            minimumIntervalMinutes = 360,
            allowsWakeAdaptation = true,
            wakeAdaptationEnabledByUser = true
        )

        // Last recorded dose was taken late at night at 04:00 AM
        val lastDoseAt4Am = ZonedDateTime.of(date, LocalTime.of(4, 0), baghdadZone)
        // User wakes at 08:00 AM (only 240 minutes after 04:00 AM, less than 360 min minimum interval)
        val wakeAt8Am = ZonedDateTime.of(date, LocalTime.of(8, 0), baghdadZone)

        val suggestion = MedicationScheduler.evaluateWakeTimeAdaptation(
            medicine = spec,
            confirmedWakeTime = wakeAt8Am,
            lastRecordedDoseTime = lastDoseAt4Am
        )

        assertTrue(suggestion.conflictCheck.hasConflict)
        assertEquals(
            MedicationScheduler.CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY,
            suggestion.conflictCheck.conflictWarningKey
        )
        assertEquals(240L, suggestion.conflictCheck.actualGapMinutes)
        assertEquals(360, suggestion.conflictCheck.requiredMinimumMinutes)
    }

    @Test
    fun fixedInterval_timeZoneChangeBaghdadToLondon_preservesAbsoluteAnchorAndEveryConsecutiveGapIsAtLeastInterval() {
        val date = LocalDate.of(2026, 10, 27)
        val startBaghdad = ZonedDateTime.of(date, LocalTime.of(6, 0), baghdadZone)

        val fixedMed = MedicineScheduleSpec(
            id = "med_fixed_tz",
            name = "Cephalexin 500mg",
            doseAmount = "1 capsule",
            dosageForm = DosageForm.CAPSULE,
            timingInstructions = "Every 6 hours",
            startDate = date,
            endDate = date.plusDays(3),
            scheduleType = ScheduleType.FIXED_INTERVAL,
            intervalMinutes = 360,
            fixedIntervalAnchorTime = LocalTime.of(6, 0),
            creationZoneId = baghdadZone,
            minimumIntervalMinutes = 360
        )

        val baghdadWindow = MedicationScheduler.generateRollingWindow(fixedMed, startBaghdad, windowDays = 2L)
        // Take the 12:00 Baghdad dose (09:00 UTC)
        val dose12Baghdad = baghdadWindow[1]
        assertEquals(LocalTime.of(12, 0), dose12Baghdad.plannedDoseTime.toLocalTime())

        val afterTaken = MedicationScheduler.applyNotificationAction(
            targetReminderId = dose12Baghdad.reminderId,
            action = DoseActionType.DOSE_TAKEN,
            actionTime = dose12Baghdad.plannedDoseTime,
            currentWindowReminders = baghdadWindow
        )

        // Immediately after taking the 12:00 Baghdad dose, user changes time zone to Europe/London (UTC+0 in late Oct)
        // 12:30 Baghdad == 09:30 London
        val londonZone = ZoneId.of("Europe/London")
        val nowInLondon = dose12Baghdad.plannedDoseTime.plusMinutes(30).withZoneSameInstant(londonZone)

        val recalcResult = MedicationScheduler.recalculateForTimeZoneChange(
            medicines = listOf(fixedMed),
            existingReminders = afterTaken.allRemindersInWindow,
            nowInNewZone = nowInLondon,
            windowDays = 2L,
            lastRecordedDoseTimesByMedicine = mapOf(fixedMed.id to afterTaken.recordedDose!!.actionTimestamp)
        )

        assertFalse("Fixed interval anchored to absolute Instant must not conflict on zone change", recalcResult.hasConflict)
        val allSorted = recalcResult.reminders.sortedBy { it.plannedDoseTime.toInstant() }
        assertTrue(allSorted.size >= 5)

        // Assert EVERY gap between consecutive doses (including taken -> next pending) is >= 360 minutes (and == 360 min)
        for (i in 1 until allSorted.size) {
            val gapMinutes = Duration.between(
                allSorted[i - 1].plannedDoseTime.toInstant(),
                allSorted[i].plannedDoseTime.toInstant()
            ).toMinutes()
            assertTrue("Gap ($gapMinutes min) must be >= 360 min", gapMinutes >= 360L)
            assertEquals(360L, gapMinutes)
        }
        // Taken dose at 12:00 Baghdad is 09:00 London; next pending dose 6h later is 15:00 London (NOT 12:00 London!)
        val takenInLondon = allSorted.first { it.status == ReminderStatus.TAKEN }
        val firstPendingInLondon = allSorted.first { it.status == ReminderStatus.PENDING }
        assertEquals(LocalTime.of(9, 0), takenInLondon.plannedDoseTime.toLocalTime())
        assertEquals(LocalTime.of(15, 0), firstPendingInLondon.plannedDoseTime.toLocalTime())
    }

    @Test
    fun dstTransition_timesPerDayKeepsWallClockTime_whileFixedIntervalKeepsElapsedDuration() {
        val nyZone = ZoneId.of("America/New_York")
        val dayBeforeDst = LocalDate.of(2026, 3, 7)
        val dstDay = LocalDate.of(2026, 3, 8)
        val startWindow = ZonedDateTime.of(dayBeforeDst, LocalTime.of(6, 0), nyZone)

        val timesPerDayMed = MedicineScheduleSpec(
            id = "med_dst_wallclock",
            name = "Daily Vitamin Drops",
            doseAmount = "1 drop",
            dosageForm = DosageForm.EYE_DROPS,
            timingInstructions = "Twice daily at 08:00 and 12:00",
            startDate = dayBeforeDst,
            endDate = dstDay,
            scheduleType = ScheduleType.TIMES_PER_DAY,
            dosesPerDayCount = 2,
            explicitDailyTimes = listOf(LocalTime.of(8, 0), LocalTime.of(12, 0)),
            minimumIntervalMinutes = 180
        )

        val wallClockWindow = MedicationScheduler.generateRollingWindow(
            medicine = timesPerDayMed,
            windowStart = startWindow,
            windowDays = 2L
        )
        assertEquals(4, wallClockWindow.size)
        assertEquals(dayBeforeDst, wallClockWindow[0].plannedDoseTime.toLocalDate())
        assertEquals(LocalTime.of(8, 0), wallClockWindow[0].plannedDoseTime.toLocalTime())
        assertEquals(LocalTime.of(12, 0), wallClockWindow[1].plannedDoseTime.toLocalTime())
        assertEquals(dstDay, wallClockWindow[2].plannedDoseTime.toLocalDate())
        assertEquals(LocalTime.of(8, 0), wallClockWindow[2].plannedDoseTime.toLocalTime())
        assertEquals(LocalTime.of(12, 0), wallClockWindow[3].plannedDoseTime.toLocalTime())
        assertEquals(
            1380L,
            Duration.between(
                wallClockWindow[0].plannedDoseTime.toInstant(),
                wallClockWindow[2].plannedDoseTime.toInstant()
            ).toMinutes()
        )

        val fixedIntervalMed = MedicineScheduleSpec(
            id = "med_dst_elapsed",
            name = "Antibiotic 6h",
            doseAmount = "1 tablet",
            dosageForm = DosageForm.TABLET,
            timingInstructions = "Every 6 hours",
            startDate = dstDay,
            endDate = dstDay.plusDays(1),
            scheduleType = ScheduleType.FIXED_INTERVAL,
            intervalMinutes = 360,
            fixedIntervalAnchorTime = LocalTime.of(0, 0),
            creationZoneId = nyZone,
            minimumIntervalMinutes = 360
        )
        val dstDayStart = ZonedDateTime.of(dstDay, LocalTime.of(0, 0), nyZone)
        val fixedWindow = MedicationScheduler.generateRollingWindow(
            medicine = fixedIntervalMed,
            windowStart = dstDayStart,
            windowDays = 1L
        )
        assertEquals(LocalTime.of(0, 0), fixedWindow[0].plannedDoseTime.toLocalTime())
        assertEquals(LocalTime.of(7, 0), fixedWindow[1].plannedDoseTime.toLocalTime())
        for (i in 1 until fixedWindow.size) {
            val elapsedMinutes = Duration.between(
                fixedWindow[i - 1].plannedDoseTime.toInstant(),
                fixedWindow[i].plannedDoseTime.toInstant()
            ).toMinutes()
            assertEquals(360L, elapsedMinutes)
        }
    }

    @Test
    fun timeZoneChange_recalculatesPendingRemindersInNewZone_andPreservesCompletedHistory() {
        val date = LocalDate.of(2026, 10, 27)
        val startBaghdad = ZonedDateTime.of(date, LocalTime.of(8, 0), baghdadZone)

        val med = MedicineScheduleSpec(
            id = "med_tz",
            name = "Glaucoma Drops",
            doseAmount = "1 drop",
            dosageForm = DosageForm.EYE_DROPS,
            timingInstructions = "Twice daily at 08:00 and 20:00",
            startDate = date,
            endDate = date.plusDays(2),
            scheduleType = ScheduleType.TIMES_PER_DAY,
            dosesPerDayCount = 2,
            explicitDailyTimes = listOf(LocalTime.of(8, 0), LocalTime.of(20, 0)),
            minimumIntervalMinutes = 360
        )

        val initialBaghdad = MedicationScheduler.generateRollingWindow(med, startBaghdad, windowDays = 1L)
        val takenAt8Baghdad = MedicationScheduler.applyNotificationAction(
            targetReminderId = initialBaghdad[0].reminderId,
            action = DoseActionType.DOSE_TAKEN,
            actionTime = startBaghdad.plusMinutes(5),
            currentWindowReminders = initialBaghdad
        ).allRemindersInWindow

        val londonZone = ZoneId.of("Europe/London")
        val nowInLondon = ZonedDateTime.of(date, LocalTime.of(12, 0), baghdadZone)
            .withZoneSameInstant(londonZone)

        val recalcResult = MedicationScheduler.recalculateForTimeZoneChange(
            medicines = listOf(med),
            existingReminders = takenAt8Baghdad,
            nowInNewZone = nowInLondon,
            windowDays = 1L
        )

        assertFalse(recalcResult.hasConflict)
        assertTrue(recalcResult.reminders.all { it.plannedDoseTime.zone == londonZone })
        val completed = recalcResult.reminders.first { it.status == ReminderStatus.TAKEN }
        assertEquals(LocalTime.of(5, 0), completed.plannedDoseTime.toLocalTime())
        val nextPending = recalcResult.reminders.first { it.status == ReminderStatus.PENDING }
        assertEquals(LocalTime.of(20, 0), nextPending.plannedDoseTime.toLocalTime())
    }

    @Test
    fun reconcileMedicineEdit_rightAfterRecordedDose_detectsMinIntervalConflict_andDoesNotScheduleUnsafeDose() {
        val today = LocalDate.of(2026, 10, 27)
        val now = ZonedDateTime.of(today, LocalTime.of(8, 0), baghdadZone)

        val originalMed = MedicineScheduleSpec(
            id = "med_edit_conflict",
            name = "Antibiotic 6h",
            doseAmount = "1 tablet",
            dosageForm = DosageForm.TABLET,
            timingInstructions = "Every 6 hours",
            startDate = today,
            endDate = today.plusDays(2),
            scheduleType = ScheduleType.FIXED_INTERVAL,
            intervalMinutes = 360,
            fixedIntervalAnchorTime = LocalTime.of(8, 0),
            creationZoneId = baghdadZone,
            minimumIntervalMinutes = 360
        )

        val initialWindow = MedicationScheduler.generateRollingWindow(originalMed, now, windowDays = 1L)
        // Dose taken at 08:00
        val takenAt8 = MedicationScheduler.applyNotificationAction(
            targetReminderId = initialWindow[0].reminderId,
            action = DoseActionType.DOSE_TAKEN,
            actionTime = now,
            currentWindowReminders = initialWindow
        )

        // At 08:15, user edits anchor time to 10:00 (which would schedule a dose at 10:00, only 120 min after 08:00 < 360 min)
        val editedMed = originalMed.copy(fixedIntervalAnchorTime = LocalTime.of(10, 0))
        val reconciliation = MedicationScheduler.reconcileMedicineEditOrDelete(
            changedMedicineId = originalMed.id,
            updatedMedicine = editedMed,
            existingReminders = takenAt8.allRemindersInWindow,
            now = now.plusMinutes(15),
            windowDays = 1L,
            lastRecordedDoseTime = takenAt8.recordedDose!!.actionTimestamp
        )

        assertTrue(reconciliation.hasConflict)
        assertEquals(
            MedicationScheduler.CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY,
            reconciliation.conflictWarningKey
        )
        assertTrue(reconciliation.conflictingRemindersDropped.isNotEmpty())
        assertEquals(LocalTime.of(10, 0), reconciliation.conflictingRemindersDropped.first().plannedDoseTime.toLocalTime())
        // Verify the conflicting 10:00 reminder was NOT scheduled into active reminders
        assertTrue(
            reconciliation.reminders
                .filter { it.status == ReminderStatus.PENDING }
                .none { it.plannedDoseTime.toLocalTime() == LocalTime.of(10, 0) }
        )
    }

    @Test
    fun recalculateForTimeZoneChange_rightAfterRecordedDose_detectsMinIntervalConflict_andDoesNotScheduleUnsafeDose() {
        val date = LocalDate.of(2026, 10, 27)
        val startBaghdad = ZonedDateTime.of(date, LocalTime.of(12, 0), baghdadZone)

        // TIMES_PER_DAY at 12:00 and 20:00 with 6-hour (360 min) minimum interval
        val tpdMed = MedicineScheduleSpec(
            id = "med_tz_conflict",
            name = "Steroid Eye Drops",
            doseAmount = "1 drop",
            dosageForm = DosageForm.EYE_DROPS,
            timingInstructions = "Twice daily at 12:00 and 20:00",
            startDate = date,
            endDate = date.plusDays(2),
            scheduleType = ScheduleType.TIMES_PER_DAY,
            dosesPerDayCount = 2,
            explicitDailyTimes = listOf(LocalTime.of(12, 0), LocalTime.of(20, 0)),
            minimumIntervalMinutes = 360
        )

        val baghdadWindow = MedicationScheduler.generateRollingWindow(tpdMed, startBaghdad, windowDays = 1L)
        // User takes the 12:00 Baghdad dose (09:00 UTC)
        val takenOutcome = MedicationScheduler.applyNotificationAction(
            targetReminderId = baghdadWindow[0].reminderId,
            action = DoseActionType.DOSE_TAKEN,
            actionTime = startBaghdad,
            currentWindowReminders = baghdadWindow
        )

        // 15 minutes later (09:15 UTC), user switches zone to Europe/London (09:15 local London time).
        // In London, 12:00 local is 12:00 UTC, which is only 180 minutes after the 09:00 UTC dose (< 360 min minimum interval!)
        val londonZone = ZoneId.of("Europe/London")
        val nowInLondon = startBaghdad.plusMinutes(15).withZoneSameInstant(londonZone)

        val tzResult = MedicationScheduler.recalculateForTimeZoneChange(
            medicines = listOf(tpdMed),
            existingReminders = takenOutcome.allRemindersInWindow,
            nowInNewZone = nowInLondon,
            windowDays = 1L,
            lastRecordedDoseTimesByMedicine = mapOf(tpdMed.id to takenOutcome.recordedDose!!.actionTimestamp)
        )

        assertTrue(tzResult.hasConflict)
        assertEquals(
            MedicationScheduler.CONFLICT_DOCTOR_PHARMACIST_WARNING_KEY,
            tzResult.conflictWarningKey
        )
        assertTrue(tzResult.conflictingRemindersDropped.isNotEmpty())
        assertEquals(LocalTime.of(12, 0), tzResult.conflictingRemindersDropped.first().plannedDoseTime.toLocalTime())
        // Verify the unsafe 12:00 London dose was dropped and only the safe 20:00 London dose remains PENDING
        val pendingInLondon = tzResult.reminders.filter { it.status == ReminderStatus.PENDING }
        assertTrue(pendingInLondon.none { it.plannedDoseTime.toLocalDate() == date && it.plannedDoseTime.toLocalTime() == LocalTime.of(12, 0) })
        assertEquals(LocalTime.of(20, 0), pendingInLondon.first().plannedDoseTime.toLocalTime())
    }

    @Test
    fun mergeRefill_preservesExistingStatusAndSnooze_andNeverRecreatesCompletedReminderIds() {
        val date = LocalDate.of(2026, 10, 27)
        val now = ZonedDateTime.of(date, LocalTime.of(6, 0), baghdadZone)

        val med = MedicineScheduleSpec(
            id = "med_refill",
            name = "Dorzolamide Drops",
            doseAmount = "1 drop",
            dosageForm = DosageForm.EYE_DROPS,
            timingInstructions = "Every 8 hours",
            startDate = date,
            endDate = date.plusDays(3),
            scheduleType = ScheduleType.FIXED_INTERVAL,
            intervalMinutes = 480,
            fixedIntervalAnchorTime = LocalTime.of(6, 0),
            creationZoneId = baghdadZone,
            minimumIntervalMinutes = 360
        )

        val freshGenerated = MedicationScheduler.generateRollingWindow(med, now, windowDays = 2L)
        val dose06Id = freshGenerated[0].reminderId
        val dose14Id = freshGenerated[1].reminderId
        val dose22Id = freshGenerated[2].reminderId

        // Suppose dose06 was already completed and archived in dose_history (so its ID is in completedReminderIds),
        // dose14 is currently in existingReminders as TAKEN,
        // and dose22 is currently in existingReminders as PENDING but snoozed by 20 minutes (snoozeCount = 2).
        val existingTaken14 = freshGenerated[1].copy(status = ReminderStatus.TAKEN)
        val existingSnoozed22 = freshGenerated[2].copy(
            effectiveTriggerTime = freshGenerated[2].plannedDoseTime.plusMinutes(20),
            snoozeCount = 2
        )

        val merged = MedicationScheduler.mergeRefill(
            existingReminders = listOf(existingTaken14, existingSnoozed22),
            regenerated = freshGenerated,
            completedReminderIds = setOf(dose06Id)
        )

        // 1. dose06Id must NOT be recreated because it is in completedReminderIds
        assertTrue(merged.none { it.reminderId == dose06Id })
        // 2. dose14Id keeps its TAKEN status
        val merged14 = merged.first { it.reminderId == dose14Id }
        assertEquals(ReminderStatus.TAKEN, merged14.status)
        // 3. dose22Id keeps its snoozeCount = 2 and snoozed effectiveTriggerTime
        val merged22 = merged.first { it.reminderId == dose22Id }
        assertEquals(2, merged22.snoozeCount)
        assertEquals(existingSnoozed22.effectiveTriggerTime, merged22.effectiveTriggerTime)
        // 4. Subsequent future doses from regenerated are added
        assertEquals(freshGenerated.size - 1, merged.size)
    }

    @Test
    fun midnightCrossing_timesPerDayAndWakingHoursOnly_transitionAcrossMidnightCleanly() {
        val day1 = LocalDate.of(2026, 10, 27)
        val day2 = day1.plusDays(1)
        val lateEveningStart = ZonedDateTime.of(day1, LocalTime.of(19, 0), baghdadZone)

        val timesMed = MedicineScheduleSpec(
            id = "med_midnight_tpd",
            name = "Night & Morning Drops",
            doseAmount = "1 drop",
            dosageForm = DosageForm.EYE_DROPS,
            timingInstructions = "3 times daily",
            startDate = day1,
            endDate = day2,
            scheduleType = ScheduleType.TIMES_PER_DAY,
            dosesPerDayCount = 3,
            explicitDailyTimes = listOf(LocalTime.of(7, 30), LocalTime.of(14, 0), LocalTime.of(21, 0)),
            minimumIntervalMinutes = 240
        )

        val tpdWindow = MedicationScheduler.generateRollingWindow(
            medicine = timesMed,
            windowStart = lateEveningStart,
            windowDays = 1L
        )
        assertEquals(
            listOf(
                ZonedDateTime.of(day1, LocalTime.of(21, 0), baghdadZone),
                ZonedDateTime.of(day2, LocalTime.of(7, 30), baghdadZone),
                ZonedDateTime.of(day2, LocalTime.of(14, 0), baghdadZone)
            ),
            tpdWindow.map { it.plannedDoseTime }
        )

        val wakingMed = MedicineScheduleSpec(
            id = "med_midnight_waking",
            name = "Waking Lubricant",
            doseAmount = "1 drop",
            dosageForm = DosageForm.EYE_DROPS,
            timingInstructions = "Every 5 hours while awake",
            startDate = day1,
            endDate = day2,
            scheduleType = ScheduleType.WAKING_HOURS_ONLY,
            intervalMinutes = 300,
            wakingWindowStart = LocalTime.of(8, 0),
            wakingWindowEnd = LocalTime.of(23, 30),
            minimumIntervalMinutes = 300
        )

        val wakingWindow = MedicationScheduler.generateRollingWindow(
            medicine = wakingMed,
            windowStart = lateEveningStart,
            windowDays = 1L
        )
        assertEquals(
            listOf(
                ZonedDateTime.of(day1, LocalTime.of(23, 0), baghdadZone),
                ZonedDateTime.of(day2, LocalTime.of(8, 0), baghdadZone),
                ZonedDateTime.of(day2, LocalTime.of(13, 0), baghdadZone),
                ZonedDateTime.of(day2, LocalTime.of(18, 0), baghdadZone)
            ),
            wakingWindow.map { it.plannedDoseTime }
        )
    }

    @Test
    fun courseStartAndEndDate_includesExactLastDoseOnEndDate_andExcludesAnythingAfter() {
        val today = LocalDate.of(2026, 10, 27)
        val now = ZonedDateTime.of(today, LocalTime.of(9, 0), baghdadZone)
        val futureStart = today.plusDays(1) // 2026-10-28
        val courseEnd = today.plusDays(2)   // 2026-10-29

        val courseMed = MedicineScheduleSpec(
            id = "med_course_bounds",
            name = "Course Antibiotic",
            doseAmount = "1 tablet",
            dosageForm = DosageForm.TABLET,
            timingInstructions = "Every 6 hours",
            startDate = futureStart,
            endDate = courseEnd,
            scheduleType = ScheduleType.FIXED_INTERVAL,
            intervalMinutes = 360,
            fixedIntervalAnchorTime = LocalTime.of(6, 0),
            creationZoneId = baghdadZone,
            minimumIntervalMinutes = 360
        )

        val window = MedicationScheduler.generateRollingWindow(
            medicine = courseMed,
            windowStart = now,
            windowDays = 7L
        )

        assertEquals(ZonedDateTime.of(futureStart, LocalTime.of(6, 0), baghdadZone), window.first().plannedDoseTime)
        assertEquals(ZonedDateTime.of(courseEnd, LocalTime.of(18, 0), baghdadZone), window.last().plannedDoseTime)
        assertEquals(7, window.size)
    }

    @Test
    fun editOrDeleteMedicine_removesOldPendingReminders_andPreservesTakenHistory() {
        val today = LocalDate.of(2026, 10, 27)
        val now = ZonedDateTime.of(today, LocalTime.of(8, 0), baghdadZone)

        val med = MedicineScheduleSpec(
            id = "med_edit_delete",
            name = "Eye Drops A",
            doseAmount = "1 drop",
            dosageForm = DosageForm.EYE_DROPS,
            timingInstructions = "Every 8 hours",
            startDate = today,
            endDate = today.plusDays(3),
            scheduleType = ScheduleType.FIXED_INTERVAL,
            intervalMinutes = 480,
            fixedIntervalAnchorTime = LocalTime.of(8, 0),
            creationZoneId = baghdadZone,
            minimumIntervalMinutes = 360
        )

        val window = MedicationScheduler.generateRollingWindow(med, now, windowDays = 2L)
        val takenFirst = window[0].copy(status = ReminderStatus.TAKEN)
        val mixedWindow = listOf(takenFirst) + window.drop(1)

        val editedMed = med.copy(intervalMinutes = 720)
        val afterEdit = MedicationScheduler.reconcileMedicineEditOrDelete(
            changedMedicineId = med.id,
            updatedMedicine = editedMed,
            existingReminders = mixedWindow,
            now = now.plusHours(1),
            windowDays = 2L
        )
        assertFalse(afterEdit.hasConflict)
        assertEquals(1, afterEdit.reminders.count { it.status == ReminderStatus.TAKEN })
        val newPending = afterEdit.reminders.filter { it.status == ReminderStatus.PENDING }
        assertTrue(newPending.isNotEmpty())
        assertEquals(LocalTime.of(20, 0), newPending.first().plannedDoseTime.toLocalTime())

        val afterDelete = MedicationScheduler.reconcileMedicineEditOrDelete(
            changedMedicineId = med.id,
            updatedMedicine = null,
            existingReminders = afterEdit.reminders,
            now = now.plusHours(1),
            windowDays = 2L
        )
        assertFalse(afterDelete.hasConflict)
        assertEquals(1, afterDelete.reminders.size)
        assertEquals(ReminderStatus.TAKEN, afterDelete.reminders[0].status)
    }
}
