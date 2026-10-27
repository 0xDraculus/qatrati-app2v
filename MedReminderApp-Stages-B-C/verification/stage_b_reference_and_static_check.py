#!/usr/bin/env python3
"""
STAGE (b) VERIFICATION SCRIPT:
1. Static Compile-Review Audit of the Kotlin files (ScheduleModels.kt, MedicationScheduler.kt, MedicationSchedulerTest.kt)
2. Reference Model Unit Test Cross-Check (NOTE: REFERENCE MODEL ONLY, DOES NOT PROVE THE KOTLIN CODE IS CORRECT)
"""

import re
import unittest
from datetime import date, time, datetime, timedelta
from zoneinfo import ZoneInfo
from pathlib import Path

BASE_DIR = Path("/working_dir/c_5a58ee90a6876054/MedReminderApp")
MODELS_KT = BASE_DIR / "app/src/main/java/com/tabibak/reminders/domain/scheduling/ScheduleModels.kt"
SCHEDULER_KT = BASE_DIR / "app/src/main/java/com/tabibak/reminders/domain/scheduling/MedicationScheduler.kt"
TEST_KT = BASE_DIR / "app/src/test/java/com/tabibak/reminders/domain/scheduling/MedicationSchedulerTest.kt"


class KotlinStaticCompileReviewTest(unittest.TestCase):
    """Static verification of Kotlin syntax, imports, and symbol consistency for Stage (b)."""

    def test_01_files_exist_and_non_empty(self):
        for path in (MODELS_KT, SCHEDULER_KT, TEST_KT):
            self.assertTrue(path.exists(), f"Missing file: {path}")
            self.assertGreater(path.stat().st_size, 500, f"File unexpectedly small: {path}")

    def test_02_zero_android_dependencies_in_scheduling_engine(self):
        for path in (MODELS_KT, SCHEDULER_KT, TEST_KT):
            content = path.read_text(encoding="utf-8")
            android_imports = re.findall(r"^\s*import\s+android\.", content, flags=re.MULTILINE)
            androidx_imports = re.findall(r"^\s*import\s+androidx\.", content, flags=re.MULTILINE)
            self.assertEqual([], android_imports, f"Forbidden android.* import in {path.name}: {android_imports}")
            self.assertEqual([], androidx_imports, f"Forbidden androidx.* import in {path.name}: {androidx_imports}")

    def test_03_balanced_delimiters_and_package_declaration(self):
        expected_pkg = "package com.tabibak.reminders.domain.scheduling"
        for path in (MODELS_KT, SCHEDULER_KT, TEST_KT):
            content = path.read_text(encoding="utf-8")
            self.assertTrue(content.startswith(expected_pkg), f"{path.name} missing package header")
            cleaned = re.sub(r"//.*", "", content)
            cleaned = re.sub(r"/\*.*?\*/", "", cleaned, flags=re.DOTALL)
            cleaned = re.sub(r'"(?:\\.|[^"\\])*"', '""', cleaned)
            self.assertEqual(cleaned.count("{"), cleaned.count("}"), f"Unbalanced {{}} in {path.name}")
            self.assertEqual(cleaned.count("("), cleaned.count(")"), f"Unbalanced () in {path.name}")
            self.assertEqual(cleaned.count("["), cleaned.count("]"), f"Unbalanced [] in {path.name}")

    def test_04_only_verified_standard_imports_used(self):
        allowed_imports = {
            "java.time.Duration",
            "java.time.Instant",
            "java.time.LocalDate",
            "java.time.LocalTime",
            "java.time.ZoneId",
            "java.time.ZonedDateTime",
            "kotlin.math.max",
            "org.junit.Assert.assertEquals",
            "org.junit.Assert.assertFalse",
            "org.junit.Assert.assertNotNull",
            "org.junit.Assert.assertNull",
            "org.junit.Assert.assertTrue",
            "org.junit.Test",
        }
        for path in (MODELS_KT, SCHEDULER_KT, TEST_KT):
            content = path.read_text(encoding="utf-8")
            imports = re.findall(r"^\s*import\s+([\w\.]+)", content, flags=re.MULTILINE)
            for imp in imports:
                self.assertIn(imp, allowed_imports, f"Unverified import '{imp}' in {path.name}")

    def test_05_junit_test_methods_and_scheduler_api_calls_match(self):
        models_content = MODELS_KT.read_text(encoding="utf-8")
        scheduler_content = SCHEDULER_KT.read_text(encoding="utf-8")
        test_content = TEST_KT.read_text(encoding="utf-8")

        self.assertNotIn("recommendedMultiplier", models_content)
        self.assertNotIn("recommendedMultiplier", scheduler_content)
        self.assertNotIn("recommendedMultiplier", test_content)

        expected_tests = [
            "fixedInterval_keepsScheduleDuringSleep_andCrossesMidnight",
            "timesPerDay_fourTimesDaily_isNeverConvertedIntoEverySixHours",
            "wakingHoursOnly_schedulesOnlyWithinWakingBounds_neverDuringSleep",
            "wakeTimeAdaptive_wakeAt8AmWith6HourInterval_gives8Am2Pm8Pm_andIsOffByDefault",
            "fixedInterval_rejectsAllowsWakeAdaptationInInit",
            "wakeTimeAdaptive_checksConflictWithPreviousDayLastDose_andNextScheduledDose",
            "snooze_changesOnlyReminderTime_neverMarksDoseTaken_andNeverChangesTreatmentSchedule",
            "applyNotificationAction_onlyActsOnPending_snoozeAfterTaken_takenTwice_skippedThenTaken",
            "skippedAndTaken_recordedCorrectly_andDoesNotAlterSubsequentDoseAmountOrSchedule",
            "minimumIntervalConflict_triggersDoctorPharmacistWarning",
            "fixedInterval_timeZoneChangeBaghdadToLondon_preservesAbsoluteAnchorAndEveryConsecutiveGapIsAtLeastInterval",
            "dstTransition_timesPerDayKeepsWallClockTime_whileFixedIntervalKeepsElapsedDuration",
            "timeZoneChange_recalculatesPendingRemindersInNewZone_andPreservesCompletedHistory",
            "reconcileMedicineEdit_rightAfterRecordedDose_detectsMinIntervalConflict_andDoesNotScheduleUnsafeDose",
            "recalculateForTimeZoneChange_rightAfterRecordedDose_detectsMinIntervalConflict_andDoesNotScheduleUnsafeDose",
            "mergeRefill_preservesExistingStatusAndSnooze_andNeverRecreatesCompletedReminderIds",
            "midnightCrossing_timesPerDayAndWakingHoursOnly_transitionAcrossMidnightCleanly",
            "courseStartAndEndDate_includesExactLastDoseOnEndDate_andExcludesAnythingAfter",
            "editOrDeleteMedicine_removesOldPendingReminders_andPreservesTakenHistory",
        ]
        found_tests = re.findall(r"@Test\s+fun\s+(\w+)\s*\(", test_content)
        self.assertEqual(expected_tests, found_tests)

        defined_funcs = set(re.findall(r"fun\s+(\w+)\s*\(", scheduler_content))
        defined_consts = set(re.findall(r"const\s+val\s+(\w+)\s*:", scheduler_content))
        defined_members = defined_funcs | defined_consts

        called_members = set(re.findall(r"MedicationScheduler\.(\w+)", test_content))
        for member in called_members:
            self.assertIn(member, defined_members, f"Undefined MedicationScheduler.{member} called in test")


class ReferenceModelMedicationSchedulerTest(unittest.TestCase):
    """
    [REFERENCE MODEL ONLY — DOES NOT PROVE THE KOTLIN CODE IS CORRECT]
    Cross-checks the mathematical behavior of the scheduling rules in Python.
    """

    def setUp(self):
        self.baghdad = ZoneInfo("Asia/Baghdad")
        self.london = ZoneInfo("Europe/London")

    def test_ref_01_fixed_interval_timezone_baghdad_to_london_keeps_6h_gaps(self):
        # Anchor fixed at 2026-10-27 06:00 Baghdad (+03:00) -> 03:00 UTC
        anchor_instant = datetime(2026, 10, 27, 6, 0, tzinfo=self.baghdad)
        # Dose taken at 12:00 Baghdad (09:00 UTC), then switched to London at 12:30 Baghdad (09:30 London)
        doses_in_london = [(anchor_instant + timedelta(hours=6 * k)).astimezone(self.london) for k in range(1, 6)]
        # Taken dose at k=1 is 09:00 London; next pending at k=2 is 15:00 London
        self.assertEqual(time(9, 0), doses_in_london[0].time())
        self.assertEqual(time(15, 0), doses_in_london[1].time())
        for i in range(1, len(doses_in_london)):
            gap_min = (doses_in_london[i] - doses_in_london[i - 1]).total_seconds() / 60
            self.assertEqual(360.0, gap_min)

    def test_ref_02_pending_only_action_guard(self):
        status = "PENDING"
        records = []
        # 1. DOSE_TAKEN
        if status == "PENDING":
            status = "TAKEN"
            records.append("rec1")
        # 2. REMIND_ME_LATER after TAKEN -> no-op
        if status == "PENDING":
            status = "SNOOZED"
        # 3. DOSE_TAKEN again -> no-op
        if status == "PENDING":
            records.append("rec2")
        self.assertEqual("TAKEN", status)
        self.assertEqual(1, len(records))

    def test_ref_03_wake_adaptive_previous_and_next_day_conflict_checks(self):
        prev_day_late = datetime(2026, 10, 27, 23, 30, tzinfo=self.baghdad)
        early_wake = datetime(2026, 10, 28, 4, 0, tzinfo=self.baghdad)
        self.assertEqual(270.0, (early_wake - prev_day_late).total_seconds() / 60)

        last_adaptive_today = datetime(2026, 10, 28, 22, 30, tzinfo=self.baghdad)
        next_day_early = datetime(2026, 10, 29, 3, 30, tzinfo=self.baghdad)
        self.assertEqual(300.0, (next_day_early - last_adaptive_today).total_seconds() / 60)

    def test_ref_04_edit_and_tz_conflict_after_recorded_dose(self):
        taken_baghdad = datetime(2026, 10, 27, 12, 0, tzinfo=self.baghdad)  # 09:00 UTC
        london_12pm = datetime(2026, 10, 27, 12, 0, tzinfo=self.london)     # 12:00 UTC
        gap_min = (london_12pm - taken_baghdad).total_seconds() / 60
        self.assertEqual(180.0, gap_min)
        self.assertTrue(gap_min < 360.0)

    def test_ref_05_merge_refill_preserves_existing_and_skips_completed(self):
        completed_ids = {"id_06"}
        existing = {"id_14": ("TAKEN", 0), "id_22": ("PENDING", 2)}
        regenerated_ids = ["id_06", "id_14", "id_22", "id_30"]
        merged = dict(existing)
        for rid in regenerated_ids:
            if rid not in merged and rid not in completed_ids:
                merged[rid] = ("PENDING", 0)
        self.assertNotIn("id_06", merged)
        self.assertEqual(("TAKEN", 0), merged["id_14"])
        self.assertEqual(("PENDING", 2), merged["id_22"])
        self.assertEqual(("PENDING", 0), merged["id_30"])


if __name__ == "__main__":
    print("=" * 76)
    print("STAGE (b) TEST RUNNER (UPDATED WITH 19 JUNIT TESTS)")
    print("NOTE: Python Reference Model tests are a REFERENCE MODEL ONLY and")
    print("      DO NOT PROVE the Kotlin code is correct.")
    print("=" * 76)
    unittest.main(verbosity=2)
