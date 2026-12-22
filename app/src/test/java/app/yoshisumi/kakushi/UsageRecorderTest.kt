package app.yoshisumi.kakushi

import java.io.File
import java.time.Instant
import java.util.TimeZone
import java.util.concurrent.Executors
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UsageRecorderTest {
    @get:Rule val folder = TemporaryFolder()
    private val base get() = folder.root
    private val store get() = UsageFile(base)
    private fun total() = store.read().hours.values.fold(UsageBytes(), UsageBytes::plus)
    private fun time(iso: String, zone: String = "UTC"): UsageTime {
        val millis = Instant.parse(iso).toEpochMilli()
        return UsageTime(millis, millis, TimeZone.getTimeZone(zone))
    }
    private var now = time("2024-02-29T12:00:00Z")
    private fun recorder() = UsageRecorder(base) { now }

    @Test fun missingOrCorruptStatusNeverResetsTheRecordedBaseline() {
        val recorder = recorder()
        fun status(up: Any?, down: Any?) = JSONObject().put("upTotal", up).put("downTotal", down)
        recorder.sample(status(8, 20))
        for (bad in listOf(null, JSONObject.NULL, "0", 1.0, -1L, false)) {
            recorder.sample(status(0, bad))
            recorder.sample(status(bad, 0))
        }
        recorder.sample(status(0, 0).put("error", "timeout"))
        recorder.flush()
        assertEquals(UsageBytes(8, 20), total())
        recorder.sample(status(11, 26))
        assertEquals(UsageBytes(11, 26), total())
        recorder.sample(status(0, 0))
        recorder.sample(status(1, 2))
        assertEquals(UsageBytes(12, 28), total())
    }

    @Test fun firstPreviewAfterARecordingBoundaryStartsANewReadOnlyBaseline() {
        val recorder = recorder()
        recorder.sample(10, 20)
        assertTrue(File(base, "usage.tmp").mkdir())
        recorder.sample(12, 24) // this failed commit is now obsolete
        store.clear()
        val cleared = store.file.readBytes()
        assertEquals(0L, recorder.previewToday(50, 70))
        now = now.copy(wall = now.wall + 1000, elapsed = now.elapsed + 1000)
        assertEquals(7L, recorder.previewToday(52, 75))
        recorder.flush()
        assertArrayEquals(cleared, store.file.readBytes())
        recorder.sample(55, 77)
        assertEquals(UsageBytes(5, 7), total())
        store.recording(false)
        assertNull(recorder.previewToday(100, 200))
        store.recording(true)
        assertEquals(12L, recorder.previewToday(150, 250))
        now = now.copy(wall = now.wall + 1000, elapsed = now.elapsed + 1000)
        assertEquals(15L, recorder.previewToday(151, 252))
        assertEquals(UsageBytes(5, 7), total())
        recorder.sample(153, 254)
        assertEquals(UsageBytes(8, 11), total())
    }

    @Test fun secondBySecondPreviewNeverSamplesOrWrites() {
        val recorder = recorder()
        recorder.sample(0, 0)
        for (second in 1L..60L) {
            now = now.copy(wall = now.wall + 1000, elapsed = now.elapsed + 1000)
            assertEquals(second * 3, recorder.previewToday(second, second * 2))
        }
        recorder.flush()
        assertTrue(base.list()!!.isEmpty())
        recorder.sample(60, 120)
        val saved = store.file.readBytes()
        repeat(2) { assertEquals(180L, recorder.previewToday(60, 120)) }
        assertEquals(185L, recorder.previewToday(2, 123))
        recorder.flush()
        assertArrayEquals(saved, store.file.readBytes())
        recorder.sample(2, 123)
        assertEquals(UsageBytes(62, 123), total())
        assertEquals(185L, recorder.previewToday(2, 123))
    }

    @Test fun unavailableOrLateBaselineDoesNotRevivePausedTraffic() {
        var calls = 0
        var fresh: UsageBytes? = null
        val recorder = UsageRecorder(base, fresh = { calls++; fresh }) { now }
        recorder.sample(0, 0)
        recorder.sample(20, 7)
        assertEquals(30L, recorder.previewToday(21, 9))
        assertEquals(0, calls)
        store.clear()
        assertNull(recorder.previewToday(20, 7))
        recorder.sample(20, 7)
        recorder.sample(22, 8)
        assertTrue(store.read().hours.isEmpty())
        assertEquals(3, calls)
        fresh = UsageBytes(60, 40)
        assertEquals(0L, recorder.previewToday(23, 9))
        recorder.flush()
        assertTrue(store.read().hours.isEmpty())
        assertEquals(3L, recorder.previewToday(62, 41))
        recorder.sample(63, 45)
        assertEquals(UsageBytes(3, 5), total())
        assertEquals(4, calls)
        store.recording(false)
        recorder.sample(65, 48)
        assertEquals(4, calls)
        store.recording(true)
        fresh = UsageBytes(85, 61)
        recorder.sample(70, 50)
        assertEquals(5, calls)
        assertEquals(10L, recorder.previewToday(86, 62))
        recorder.sample(86, 62)
        assertEquals(UsageBytes(4, 6), total())
    }

    @Test fun previewRespectsExternalSettingsEvenWithIdenticalTimestampAndSize() {
        val recorder = recorder()
        recorder.sample(7, 8)
        val stamp = store.file.lastModified()
        assertEquals(20L, recorder.previewToday(10, 10))
        store.recording(false)
        store.recording(true)
        assertTrue(store.file.setLastModified(stamp))
        assertEquals(15L, recorder.previewToday(11, 11))
        assertEquals(17L, recorder.previewToday(12, 12))
        assertEquals(UsageBytes(7, 8), total())
        recorder.sample(12, 12)
        assertEquals(19L, recorder.previewToday(13, 13))
        store.recording(false)
        assertNull(recorder.previewToday(14, 14))
        recorder.sample(14, 14)
        store.recording(true)
        assertEquals(17L, recorder.previewToday(15, 15))
        store.clear()
        assertEquals(0L, recorder.previewToday(16, 16))
        recorder.sample(16, 16)
        assertEquals(3L, recorder.previewToday(17, 18))
        assertTrue(store.read().hours.isEmpty())
    }

    @Test fun previewIncludesFailedCommitWithoutReplacingRetryCounters() {
        val recorder = recorder()
        recorder.sample(7, 15)
        assertEquals(22L, recorder.previewToday(7, 15))
        assertTrue(File(base, "usage.tmp").mkdir())
        recorder.sample(12, 20)
        assertEquals(36L, recorder.previewToday(14, 22))
        recorder.flush()
        assertEquals(UsageBytes(12, 20), total())
        assertEquals(36L, recorder.previewToday(14, 22))
        store.clear()
        assertEquals(0L, recorder.previewToday(14, 22))
    }

    @Test fun previewUsesLocalDayAndOriginalIntervalAcrossMidnightAndTravel() {
        val recorder = recorder()
        now = time("2024-02-29T15:59:45Z", "Asia/Shanghai")
        recorder.sample(10, 20)
        assertEquals(32L, recorder.previewToday(11, 21))
        now = time("2024-02-29T16:00:00Z", "Asia/Shanghai")
        assertEquals(0L, recorder.previewToday(30, 40))
        now = time("2024-02-29T16:00:45Z", "Asia/Shanghai")
        assertEquals(227L, recorder.previewToday(111, 222))
        recorder.sample(111, 222)
        assertEquals(227L, recorder.previewToday(111, 222))
        now = time("2024-02-29T16:01:00Z")
        assertEquals(109L, recorder.previewToday(112, 224))
        assertEquals(106L, store.read().recordedTotal(20240229))
    }

    @Test fun previewFailsClosedOnBadCountersOverflowAndDamagedHistory() {
        val recorder = recorder()
        recorder.sample(1, 0)
        assertNull(recorder.previewToday(-1, 0))
        assertNull(recorder.previewToday(0, -1))
        assertNull(recorder.previewToday(1, Long.MAX_VALUE))
        assertNull(recorder.previewToday(Long.MAX_VALUE, Long.MAX_VALUE))
        assertEquals(3L, recorder.previewToday(2, 1))
        store.file.writeBytes(store.file.readBytes().dropLast(1).toByteArray())
        assertNull(recorder.previewToday(2, 1))
        store.file.writeBytes(byteArrayOf(1, 2))
        assertNull(recorder.previewToday(2, 1))
        assertEquals(2L, store.file.length())
        store.clear()
        assertNull(recorder.previewToday(3, 2))
    }

    @Test fun repeatedSamplesFinalFlushAndNewProcess() {
        val first = recorder()
        first.sample(0, 0)
        first.sample(10, 20)
        first.sample(10, 20)
        first.flush()
        first.sample(15, 25)
        first.flush()
        first.flush()
        assertEquals(UsageBytes(15, 25), total())
        recorder().sample(25, 30)
        assertEquals(UsageBytes(40, 55), total())
    }

    @Test fun independentCounterResetAndInvalidRead() {
        val recorder = recorder()
        recorder.sample(8, 20)
        recorder.sample(-1, 0)
        recorder.sample(1, 24)
        recorder.sample(2, 3)
        assertEquals(UsageBytes(10, 27), total())
    }

    @Test fun clearAndPauseNeverBringBackPriorCounters() {
        val recorder = recorder()
        recorder.sample(0, 0)
        store.clear()
        recorder.sample(10, 20)
        assertTrue(store.read().hours.isEmpty())
        recorder.sample(11, 22)
        store.recording(false)
        recorder.sample(30, 50)
        store.recording(true)
        recorder.sample(40, 60)
        recorder.sample(42, 63)
        assertEquals(UsageBytes(3, 5), total())
        store.recording(false)
        store.recording(true)
        recorder.sample(50, 75)
        assertEquals(UsageBytes(3, 5), total())
        store.clear()
        recorder.flush()
        recorder.sample(60, 85)
        assertTrue(store.read().hours.isEmpty())
    }

    @Test fun failedCommitLeavesOldSnapshotAndCursor() {
        val recorder = recorder()
        recorder.sample(7, 15)
        val temp = File(base, "usage.tmp")
        assertTrue(temp.mkdir())
        recorder.sample(12, 20)
        assertEquals(UsageBytes(7, 15), total())
        recorder.flush()
        recorder.flush()
        assertEquals(UsageBytes(12, 20), total())
    }

    @Test fun idleSampleAfterClearEstablishesANewBaseline() {
        val recorder = recorder()
        recorder.sample(10, 11)
        store.clear()
        recorder.sample(10, 11)
        recorder.sample(12, 14)
        assertEquals(UsageBytes(2, 3), total())
    }

    @Test fun corruptedHistoryRequiresExplicitClear() {
        store.file.writeBytes(byteArrayOf(1, 2))
        val recorder = recorder()
        recorder.sample(5, 6)
        assertEquals(2L, store.file.length())
        store.clear()
        assertFalse(store.read().recording)
        assertTrue(store.read().hours.isEmpty())
    }

    @Test fun concurrentSettingsChangesPreserveCommittedSamples() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            val samples = pool.submit {
                val recorder = recorder()
                for (i in 1L..24L) recorder.sample(i, 2 * i)
            }
            val settings = pool.submit {
                repeat(25) {
                    store.update { it.copy(chart = !it.chart) }
                    store.read()
                }
            }
            samples.get()
            settings.get()
            assertFalse(store.read().chart)
            assertEquals(UsageBytes(24, 48), total())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun calendarRangesAcrossYearLeapDayAndSunday() {
        assertEquals(listOf(20240229), UsagePeriod.DAY.days(20240301, 1))
        val week = UsagePeriod.WEEK.days(20250105, 0)
        assertEquals(20241230, week.first())
        assertEquals(20250105, week.last())
        assertEquals(week, UsagePeriod.WEEK.days(20250106, 1))
        assertEquals(29, UsagePeriod.MONTH.days(20240331, 1).size)
        assertEquals(28, UsagePeriod.MONTH.days(20230331, 1).size)
    }

    @Test fun hourlyAndDailyBarsAreDisjoint() {
        val data = UsageHistory().adding(null, time("2024-02-28T23:00:00Z"), UsageBytes(1, 2))
            .adding(null, time("2024-02-29T00:00:00Z"), UsageBytes(3, 4))
            .adding(null, time("2024-02-29T00:00:00Z"), UsageBytes(5, 6))
            .adding(null, time("2024-02-29T23:00:00Z"), UsageBytes(7, 8))
            .adding(null, time("2024-03-01T00:00:00Z"), UsageBytes(9, 10))
        val day = data.bars(listOf(20240229))
        assertEquals(24, day.size)
        assertEquals(UsageBytes(8, 10), day.first())
        assertEquals(UsageBytes(7, 8), day.last())
        val month = data.bars(UsagePeriod.MONTH.days(20240229, 0))
        assertEquals(UsageBytes(15, 18), month.last())
        assertEquals(UsageBytes(16, 20), month.fold(UsageBytes(), UsageBytes::plus))
    }

    @Test fun localMidnightSplitsByDurationAndRoundsEachDirectionExactly() {
        val recorder = recorder()
        now = time("2024-02-29T15:59:45Z", "Asia/Shanghai")
        recorder.sample(0, 0)
        now = time("2024-02-29T16:00:45Z", "Asia/Shanghai")
        recorder.sample(101, 202)
        recorder.flush()
        assertEquals(mapOf(2024022923 to UsageBytes(25, 51), 2024030100 to UsageBytes(76, 151)),
            store.read().hours)
    }

    @Test fun idleBaselineAndExactHourEndExcludeFollowingHour() {
        val recorder = recorder()
        recorder.sample(0, 0)
        now = time("2024-02-29T23:59:00Z")
        recorder.sample(0, 0)
        now = time("2024-03-01T00:00:00Z")
        recorder.sample(12, 90)
        assertEquals(mapOf(2024022923 to UsageBytes(12, 90)), store.read().hours)
    }

    @Test fun failedWriteAndDelayedFlushKeepTheSampleInterval() {
        val recorder = recorder()
        now = time("2024-03-01T10:59:30Z")
        recorder.sample(0, 0)
        assertTrue(File(base, "usage.tmp").mkdir())
        now = time("2024-03-01T11:00:30Z")
        recorder.sample(16, 2)
        now = time("2024-03-01T13:00:00Z")
        recorder.flush()
        recorder.flush()
        assertEquals(mapOf(2024030110 to UsageBytes(8, 1), 2024030111 to UsageBytes(8, 1)),
            store.read().hours)
    }

    @Test fun sleepSpanningDaysPreservesEvenExtremeAndTinyDeltas() {
        val recorder = recorder()
        now = time("2024-02-28T12:30:00Z")
        recorder.sample(0, 0)
        now = time("2024-03-01T12:30:00Z")
        recorder.sample(Long.MAX_VALUE, 1)
        val hours = store.read().hours
        assertEquals(49, hours.size)
        assertEquals(Long.MAX_VALUE / 96, hours.getValue(2024022812).up)
        assertEquals(UsageBytes(Long.MAX_VALUE, 1), total())
    }

    @Test fun springForwardOmitsMissingHour() {
        val recorder = recorder()
        now = time("2024-03-10T06:30:00Z", "America/New_York")
        recorder.sample(0, 0)
        now = time("2024-03-10T07:30:00Z", "America/New_York")
        recorder.sample(60, 120)
        assertEquals(mapOf(2024031001 to UsageBytes(30, 60), 2024031003 to UsageBytes(30, 60)),
            store.read().hours)
    }

    @Test fun fallBackCombinesBothOccurrencesOfOneHour() {
        val recorder = recorder()
        now = time("2024-11-03T04:30:00Z", "America/New_York")
        recorder.sample(0, 0)
        now = time("2024-11-03T07:30:00Z", "America/New_York")
        recorder.sample(180, 360)
        assertEquals(mapOf(2024110300 to UsageBytes(30, 60), 2024110301 to UsageBytes(120, 240),
            2024110302 to UsageBytes(30, 60)), store.read().hours)
    }

    @Test fun halfHourDstAndQuarterHourOffset() {
        val lordHowe = UsageHistory().adding(time("2024-10-05T15:00:00Z", "Australia/Lord_Howe"),
            time("2024-10-05T16:30:00Z", "Australia/Lord_Howe"), UsageBytes(90, 180))
        assertEquals(mapOf(2024100601 to UsageBytes(30, 60), 2024100602 to UsageBytes(30, 60),
            2024100603 to UsageBytes(30, 60)), lordHowe.hours)
        val nepal = UsageHistory().adding(time("2024-04-01T18:14:30Z", "Asia/Kathmandu"),
            time("2024-04-01T18:15:30Z", "Asia/Kathmandu"), UsageBytes(2, 4))
        assertEquals(mapOf(2024040123 to UsageBytes(1, 2), 2024040200 to UsageBytes(1, 2)), nepal.hours)
    }

    @Test fun manualClockChangesAndTravelDoNotInventIntermediateHours() {
        val recorder = recorder()
        recorder.sample(0, 0)
        now = time("2024-02-29T20:00:00Z").copy(elapsed = now.elapsed + 60_000)
        recorder.sample(10, 20)
        now = time("2024-02-29T10:00:00Z").copy(elapsed = now.elapsed + 60_000)
        recorder.sample(11, 22)
        now = time("2024-02-29T11:30:00Z", "Asia/Tokyo").copy(elapsed = now.elapsed + 5_400_000)
        recorder.sample(12, 23)
        assertEquals(mapOf(2024022920 to UsageBytes(11, 21), 2024022910 to UsageBytes(1, 2)),
            store.read().hours)
    }

    @Test fun veryLargeGapsAndInvalidYearsStayBounded() {
        val recorder = recorder()
        recorder.sample(0, 0)
        now = time("2140-01-01T00:00:00Z")
        recorder.sample(100, 200)
        now = now.copy(wall = Long.MAX_VALUE)
        recorder.sample(110, 220)
        now = now.copy(wall = Long.MIN_VALUE)
        recorder.sample(120, 240)
        now = time("2024-04-01T02:00:00Z")
        recorder.sample(130, 260)
        assertEquals(mapOf(2140010100 to UsageBytes(110, 220), 2024040102 to UsageBytes(20, 40)),
            store.read().hours)
    }

    @Test fun fullWeekIncludesBothPartialHoursAndLongerGapsStayInOneBucket() {
        val start = time("2024-03-01T00:30:00Z")
        val end = time("2024-03-08T00:30:00Z")
        val bytes = UsageBytes(336, Long.MAX_VALUE)
        val full = UsageHistory().adding(start, end, bytes)
        assertEquals(169, full.hours.size)
        assertEquals(1L, full.hours.getValue(2024030100).up)
        assertEquals(1L, full.hours.getValue(2024030800).up)
        assertEquals(bytes, full.hours.values.fold(UsageBytes(), UsageBytes::plus))
        val longer = time("2024-03-08T00:30:00.001Z")
        assertEquals(mapOf(2024030800 to bytes), UsageHistory().adding(start, longer, bytes).hours)
    }
}
