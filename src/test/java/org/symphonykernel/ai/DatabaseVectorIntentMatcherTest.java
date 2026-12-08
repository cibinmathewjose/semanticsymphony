package org.symphonykernel.ai;

import java.io.ByteArrayInputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.Test;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;
import org.symphonykernel.core.IknowledgeBase;
import org.symphonykernel.steps.db.VectorSnapshots;

import com.fasterxml.jackson.databind.ObjectMapper;

class DatabaseVectorIntentMatcherTest {
    private static final String TABLE = "TEST_SCHEMA.TEST_SNAPSHOTS";
    private static final String TABLE_PROPERTY = "symphony.intent.vector.database.table";

    @Test
    void usesMemoryByDefaultAndRequiresAccessibleTableForDatabaseBackend() throws Exception {
        var database = mock(DataSource.class);
        var connection = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        when(database.getConnection()).thenThrow(new SQLException("connection unavailable", "08001", 17002))
                .thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(mock(ResultSet.class));
        var context = new ApplicationContextRunner()
                .withBean(EmbeddingModel.class, () -> mock(EmbeddingModel.class))
                .withBean(DataSource.class, () -> database)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean(IknowledgeBase.class, () -> mock(IknowledgeBase.class))
                .withUserConfiguration(InMemoryVectorIntentMatcher.class, DatabaseVectorIntentMatcher.class);
        context.run(ctx -> assertThat(ctx).doesNotHaveBean(VectorIntentMatcher.class));
        var enabled = context.withPropertyValues("symphony.intent.vector.enabled=true");
        enabled.run(ctx -> {
            assertThat(ctx).hasSingleBean(VectorIntentMatcher.class);
            assertThat(ctx.getBean(VectorIntentMatcher.class)).isInstanceOf(InMemoryVectorIntentMatcher.class);
        });
        var persisted = enabled.withPropertyValues("symphony.intent.vector.database.enabled=true",
            "symphony.intent.vector.database.model-revision=test-v1");
        persisted.run(ctx -> assertThat(ctx.getStartupFailure()).hasStackTraceContaining(TABLE_PROPERTY));
        verifyNoInteractions(database);
        var configured = persisted.withPropertyValues(TABLE_PROPERTY + "=" + TABLE);
        configured.run(ctx -> assertThat(ctx.getStartupFailure()).hasStackTraceContaining("SQLState=08001, code=17002"));
        configured.run(ctx -> {
                    assertThat(ctx).hasSingleBean(VectorIntentMatcher.class);
                    assertThat(ctx.getBean(VectorIntentMatcher.class)).isInstanceOf(DatabaseVectorIntentMatcher.class);
                });
    }

    @Test
    void restoresPersistedVectorsAndRejectsChangedOrRemovedEntries() throws Exception {
        var database = mock(DataSource.class);
        var model = mock(EmbeddingModel.class);
        var mapper = new ObjectMapper();
        var repository = mock(IknowledgeBase.class);
        var environment = new MockEnvironment().withProperty("symphony.intent.vector.database.model-revision", "test-v1")
            .withProperty(TABLE_PROPERTY, TABLE);

        byte[] payload = mapper.writeValueAsBytes(Map.of(
                "stock", new VectorSnapshots.Row(VectorSnapshots.textDigest("stock: Inventory"), new float[]{1, 0}),
                "orders", new VectorSnapshots.Row(VectorSnapshots.textDigest("orders: Order history"), new float[]{0, 1})));
        var connection = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        var row = mock(ResultSet.class);
        when(database.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(row);
        when(row.next()).thenReturn(true);
        when(row.getLong(1)).thenReturn(1L);
        var writer = new VectorSnapshots(database, TABLE, mapper, model,
            "test-v1", Duration.ofHours(1));
        when(row.getString(2)).thenReturn(writer.textFingerprint("intent:default"));
        when(row.getObject(4, OffsetDateTime.class)).thenReturn(OffsetDateTime.now());
        when(row.getString(5)).thenReturn(java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(payload)));
        when(row.getBinaryStream(6)).thenReturn(new ByteArrayInputStream(payload));
        when(model.embed("inventory")).thenReturn(new float[]{1, 0});

        var matcher = new DatabaseVectorIntentMatcher(database, mapper, model, repository, environment);
        matcher.refreshIndex(Map.of("stock", "Inventory", "orders", "Order history"));
        assertThat(matcher.findMatches("inventory")).isEmpty();
        verifyNoInteractions(model);
        matcher.restore();
        assertThat(matcher.isIndexReady()).isTrue();
        assertThat(matcher.findMatches("inventory")).containsExactly(new VectorIntentMatcher.MatchResult("stock", 1));
        matcher.refreshIndex(Map.of("stock", "Changed inventory description"));
        assertThat(matcher.findMatches("inventory")).isEmpty();
        verify(model, times(1)).embed("inventory");
        verify(database, times(2)).getConnection();
        verify(statement).setString(1, "intent:default");
        verifyNoInteractions(repository);
    }
}