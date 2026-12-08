package org.symphonykernel.steps;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Objects;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.support.SimpleTriggerContext;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.databind.ObjectMapper;

class DatabaseVectorScheduleTest {

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

        @Test
        @SuppressWarnings("unchecked")
        void checksStorageOnlyWhenEnabledAndRejectsMissingWriteGrant() throws Exception {
        var database = mock(DataSource.class);
        var step = new DatabaseStep();
        var environment = new MockEnvironment();
        var embeddings = (ObjectProvider<EmbeddingModel>) mock(ObjectProvider.class);
        when(embeddings.getIfUnique()).thenReturn(mock(EmbeddingModel.class));
        ReflectionTestUtils.setField(step, "environment", environment);
        ReflectionTestUtils.setField(step, "dataSource", database);
        ReflectionTestUtils.setField(step, "embeddings", embeddings);
        ReflectionTestUtils.setField(step, "objectMapper", new ObjectMapper());
        step.initializeVectorStorage();
        verifyNoInteractions(database);

        environment.withProperty("symphony.database.vector.knowledge", "catalog")
            .withProperty("symphony.database.vector.model-revision", "test-v1");
        var missing = assertThrows(IllegalStateException.class, step::initializeVectorStorage);
        assertTrue(missing.getMessage().contains("symphony.database.vector.table"));
        verifyNoInteractions(database);

        environment.withProperty("symphony.database.vector.table", "TEST_SCHEMA.TEST_SNAPSHOTS")
            .withProperty("symphony.database.vector.writer", "true");
        var connection = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        when(database.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(mock(ResultSet.class));
        when(connection.prepareStatement(startsWith("UPDATE TEST_SCHEMA.TEST_SNAPSHOTS")))
            .thenThrow(new SQLException("insufficient privileges", "42000", 1031));
        var denied = assertThrows(IllegalStateException.class, step::initializeVectorStorage);
        assertTrue(denied.getMessage().contains("SQLState=42000, code=1031"));
        verify(connection).rollback();
        }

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