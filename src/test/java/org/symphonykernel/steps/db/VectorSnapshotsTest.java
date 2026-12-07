package org.symphonykernel.steps.db;

import java.io.StringReader;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.Test;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.springframework.ai.embedding.EmbeddingModel;
import org.symphonykernel.steps.db.JsonSqlCatalog.VectorColumn;

import com.fasterxml.jackson.databind.ObjectMapper;

class VectorSnapshotsTest {
    @Test
    void restoresSharedPublicationAndReusesVectorsOnReconciliation() throws Exception {
        var store = mock(JdbcVectorSnapshotStore.class);
        var model = mock(EmbeddingModel.class);
        var column = new VectorColumn("description", "public-v1", "SALES.PRODUCTS", "ID", "DESCRIPTION", List.of());
        var writer = new VectorSnapshots(store, new ObjectMapper(), model, "model-v1", Duration.ofHours(1));
        var reader = new VectorSnapshots(store, new ObjectMapper(), model, "model-v1", Duration.ofHours(1));
        var fingerprint = writer.fingerprint(column, "source-v1");
        var published = new AtomicReference<JdbcVectorSnapshotStore.Snapshot>();
        when(store.acquire("description")).thenReturn("lease");
        when(store.read("description", -1)).thenAnswer(call -> published.get());
        doAnswer(call -> {
            var previous = published.get();
            published.set(new JdbcVectorSnapshotStore.Snapshot(previous == null ? 1 : previous.generation() + 1,
                    call.getArgument(2), call.getArgument(3), Instant.now(), call.getArgument(4), call.getArgument(5)));
            return null;
        }).when(store).publish(eq("description"), eq("lease"), eq(fingerprint), any(), any(), any(byte[].class));
        when(model.embed(List.of("floral", "woody"))).thenReturn(List.of(new float[]{1, 0}, new float[]{0, 1}));
        when(model.embed("flowers")).thenReturn(new float[]{1, 0});
        VectorSnapshots.Source fullScan = () -> source(List.of("A", "B"), List.of("floral", "woody"));

        assertThat(reader.ready(column, fingerprint)).isFalse();
        writer.reconcile(column, fingerprint, fullScan);
        reader.restore(column, fingerprint);
        assertThat(reader.ready(column, fingerprint)).isTrue();
        assertThat(reader.rank(column, fingerprint, "flowers", Set.of("B"), 1)).containsExactly("B");
        assertThat(reader.ready(column, reader.fingerprint(column, "source-v2"))).isFalse();

        writer.reconcile(column, fingerprint, fullScan);
        verify(store).publish(eq("description"), eq("lease"), eq(fingerprint), any(), isNull(), isNull());
        assertThat(published.get().generation()).isEqualTo(1);

        writer.reconcile(column, fingerprint, () -> source(List.of("B"), List.of("woody")));
        assertThat(published.get().generation()).isEqualTo(2);
        var restarted = new VectorSnapshots(store, new ObjectMapper(), model, "model-v1", Duration.ofHours(1));
        restarted.restore(column, fingerprint);
        assertThat(restarted.rank(column, fingerprint, "flowers", Set.of("A", "B"), 2)).containsExactly("B");
        verify(model, times(1)).embed(List.of("floral", "woody"));
    }

    private static Connection source(List<String> ids, List<String> texts) throws Exception {
        var connection = mock(Connection.class);
        var statement = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        var cursor = new java.util.concurrent.atomic.AtomicInteger(-1);
        when(connection.prepareStatement("SELECT ID,DESCRIPTION FROM SALES.PRODUCTS WHERE DESCRIPTION IS NOT NULL"))
                .thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenAnswer(call -> cursor.incrementAndGet() < ids.size());
        when(rows.getString(1)).thenAnswer(call -> ids.get(cursor.get()));
        when(rows.getCharacterStream(2)).thenAnswer(call -> new StringReader(texts.get(cursor.get())));
        return connection;
    }
}
