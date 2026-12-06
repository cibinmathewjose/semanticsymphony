package org.symphonykernel.steps;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Objects;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.support.SimpleTriggerContext;

class DatabaseVectorScheduleTest {

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    @Test
    void defaultsToMidnightInTheSchedulerZoneWithoutAnImmediateRun() {
        Trigger schedule = DatabaseStep.vectorWriterSchedule(new MockEnvironment());

        assertNext(schedule, "2026-12-06T04:59:00Z", "2026-12-06T05:00:00Z");
        assertNext(schedule, "2026-12-06T05:00:01Z", "2026-12-07T05:00:00Z");
    }

    @Test
    void honorsTheConfiguredTimeAcrossDaylightSavingChanges() {
        Trigger schedule = DatabaseStep.vectorWriterSchedule(new MockEnvironment()
                .withProperty("symphony.database.vector.writer-cron", "0 15 21 * * *"));

        assertNext(schedule, "2026-10-31T23:00:00Z", "2026-11-01T01:15:00Z");
        assertNext(schedule, "2026-11-01T23:00:00Z", "2026-11-02T02:15:00Z");
    }

    @Test
    void honorsWeekdayRestrictions() {
        Trigger schedule = DatabaseStep.vectorWriterSchedule(new MockEnvironment()
                .withProperty("symphony.database.vector.writer-cron", "0 0 22 * * MON-FRI"));

        assertNext(schedule, "2026-12-05T03:00:01Z", "2026-12-08T03:00:00Z");
    }

    @Test
    void rejectsFiveFieldCronExpressions() {
        var environment = new MockEnvironment()
                .withProperty("symphony.database.vector.writer-cron", "0 22 * * *");
        var error = assertThrows(IllegalArgumentException.class, () -> DatabaseStep.vectorWriterSchedule(environment));
        assertTrue(error.getMessage().contains("6 fields"));
    }

    private static void assertNext(Trigger schedule, String now, String expected) {
        var context = new SimpleTriggerContext(Objects.requireNonNull(Clock.fixed(Instant.parse(now), NEW_YORK)));
        assertEquals(Instant.parse(expected), schedule.nextExecution(context));
    }
}