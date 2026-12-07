package org.symphonykernel.steps.db;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.symphonykernel.steps.db.JsonSqlCatalog.VectorColumn;

import com.fasterxml.jackson.databind.ObjectMapper;

/** Background snapshot reconciliation and in-memory ranking. No request path can build an index. */
public final class VectorSnapshots {
    private static final Logger LOG = LoggerFactory.getLogger(VectorSnapshots.class);
    private static final int MAX_ROWS = 5_000;
    private static final int MAX_TEXT = 2_000;
    private static final int MAX_DIMENSIONS = 3_072;
    private static final int MAX_COMPONENTS = 750_000;
    public static final String UNAVAILABLE = "Semantic search is unavailable: no ready index for this column.";

    private final JdbcVectorSnapshotStore store;
    private final ObjectMapper mapper;
    private final EmbeddingModel model;
    private final String modelRevision;
    private final Duration maxAge;
    private final Map<String, Loaded> indexes = new ConcurrentHashMap<>();
    private final Map<String, String> states = new ConcurrentHashMap<>();

    public VectorSnapshots(DataSource storage, String table, ObjectMapper mapper, EmbeddingModel model,
                           String modelRevision, Duration maxAge) {
        this(new JdbcVectorSnapshotStore(storage, table), mapper, model, modelRevision, maxAge);
    }

    VectorSnapshots(JdbcVectorSnapshotStore store, ObjectMapper mapper, EmbeddingModel model,
                    String modelRevision, Duration maxAge) {
        if (modelRevision.isBlank() || maxAge.isNegative() || maxAge.isZero()) {
            throw new IllegalArgumentException("Vector snapshots require model revision and positive max age");
        }
        this.store = store;
        this.mapper = mapper;
        this.model = model;
        this.modelRevision = modelRevision;
        this.maxAge = maxAge;
    }

    public record Row(String digest, float[] vector) { }
    private record Loaded(long generation, String fingerprint, Instant checked, String hash, Map<String, Row> rows) { }
    private record Hit(String key, double score) { }
    @FunctionalInterface
    public interface Source { Connection open() throws Exception; }

    public String fingerprint(VectorColumn column, String sourceRevision) {
        return hash(("v1\n" + modelRevision + "\n" + sourceRevision + "\n" + column).getBytes(StandardCharsets.UTF_8));
    }

    public void retain(java.util.Set<String> keys) {
        indexes.keySet().retainAll(keys);
        states.keySet().retainAll(keys);
    }

    public void restore(VectorColumn column, String fingerprint) throws Exception {
        String key = column.snapshotKey();
        Loaded previous = indexes.get(key);
        var snapshot = store.read(key, previous != null && previous.fingerprint.equals(fingerprint) ? previous.generation : -1);
        if (snapshot == null || !fingerprint.equals(snapshot.fingerprint()) || !fresh(snapshot.checked())) {
            indexes.remove(key);
            status(key, "NOT_READY", snapshot == null ? 0 : snapshot.generation(), 0);
            return;
        }
        Map<String, Row> rows;
        if (snapshot.payload() == null && previous != null && previous.generation == snapshot.generation()
            && previous.hash.equals(snapshot.hash())) {
            rows = previous.rows;
        } else {
            status(key, "LOADING", snapshot.generation(), 0);
            rows = decode(snapshot);
        }
        indexes.put(key, new Loaded(snapshot.generation(), fingerprint, snapshot.checked(), snapshot.hash(), rows));
        status(key, "READY", snapshot.generation(), rows.size());
    }

    public void reconcile(VectorColumn column, String fingerprint, Source source) throws Exception {
        String key = column.snapshotKey();
        String lease = store.acquire(key);
        if (lease == null) {
            status(key, "LEASE_BUSY", 0, 0);
            return;
        }
        try {
            status(key, "BUILDING", 0, 0);
            var existing = store.read(key, -1);
            Map<String, Row> old = Map.of();
            boolean decoded = false;
            if (existing != null && fingerprint.equals(existing.fingerprint())) {
                try {
                    old = decode(existing);
                    decoded = true;
                } catch (IOException ex) {
                    status(key, "INVALID_SNAPSHOT", existing.generation(), 0);
                }
            }
            // Single consistent SELECT detects hard deletes and late commits on the next scan.
            Map<String, String> current = new TreeMap<>();
            try (Connection connection = source.open()) {
                connection.setReadOnly(true);
                try (var stmt = connection.prepareStatement("SELECT " + column.rowKey() + "," + column.column()
                        + " FROM " + column.view() + " WHERE " + column.column() + " IS NOT NULL")) {
                    stmt.setQueryTimeout(30);
                    stmt.setMaxRows(MAX_ROWS + 1);
                    stmt.setFetchSize(200);
                    try (var rows = stmt.executeQuery()) {
                        int count = 0;
                        while (rows.next()) {
                            String id = rows.getString(1);
                            if (++count > MAX_ROWS || id == null || id.length() > 200 || current.containsKey(id)) {
                                throw new IOException("Vector source exceeds limits or row key is invalid");
                            }
                            try (var reader = rows.getCharacterStream(2)) {
                                char[] text = new char[MAX_TEXT + 1];
                                int length = 0;
                                for (int n; reader != null && length < text.length
                                        && (n = reader.read(text, length, text.length - length)) > 0; length += n) { }
                                if (length > MAX_TEXT) throw new IOException("Vector source text exceeds limit");
                                current.put(id, new String(text, 0, length));
                            }
                        }
                    }
                }
            }
            Map<String, Row> next = new TreeMap<>();
            List<String> changed = new ArrayList<>();
            Map<String, String> digests = new TreeMap<>();
            for (var entry : current.entrySet()) {
                if (entry.getValue().isBlank()) continue;
                String digest = hash(entry.getValue().getBytes(StandardCharsets.UTF_8));
                digests.put(entry.getKey(), digest);
                Row existingRow = old.get(entry.getKey());
                if (existingRow != null && digest.equals(existingRow.digest())) next.put(entry.getKey(), existingRow);
                else changed.add(entry.getKey());
            }
            String digest = hash(mapper.writeValueAsBytes(digests));
                    if (existing != null && decoded && digest.equals(existing.digest())
                        && old.size() == digests.size() && changed.isEmpty()) {
                store.publish(key, lease, fingerprint, digest, null, null);
                status(key, "UNCHANGED", existing.generation(), next.size());
                return;
            }
            for (int offset = 0; offset < changed.size(); offset += 32) {
                var batch = changed.subList(offset, Math.min(offset + 32, changed.size()));
                var vectors = model.embed(batch.stream().map(current::get).toList());
                if (vectors.size() != batch.size()) throw new IOException("Embedding batch size mismatch");
                for (int i = 0; i < batch.size(); i++) {
                    String id = batch.get(i);
                    float[] vector = normalize(vectors.get(i));
                    if ((long) vector.length * digests.size() > MAX_COMPONENTS) throw new IOException("Snapshot vector budget exceeded");
                    next.put(id, new Row(digests.get(id), vector));
                }
            }
            validateRows(next);
            byte[] payload = mapper.writeValueAsBytes(next);
            if (payload.length > JdbcVectorSnapshotStore.MAX_BYTES) throw new IOException("Snapshot too large");
            store.publish(key, lease, fingerprint, digest, hash(payload), payload);
            status(key, "PUBLISHED", existing == null ? 1 : existing.generation() + 1, next.size());
        } finally {
            store.release(key, lease);
        }
    }

    public boolean ready(VectorColumn column, String fingerprint) {
        return usable(indexes.get(column.snapshotKey()), fingerprint);
    }

    public List<String> rank(VectorColumn column, String fingerprint, String phrase, java.util.Set<String> eligible, int limit)
            throws IOException {
        Loaded loaded = indexes.get(column.snapshotKey());
        if (!usable(loaded, fingerprint)) throw new IOException(UNAVAILABLE);
        if (eligible.isEmpty() || loaded.rows.isEmpty()) return List.of();
        float[] query = normalize(model.embed(phrase));
        List<Hit> hits = new ArrayList<>();
        for (String id : eligible) {
            Row row = loaded.rows.get(id);
            if (row == null) continue;
            if (query.length != row.vector.length) throw new IOException("Embedding dimension mismatch");
            double score = 0;
            for (int i = 0; i < query.length; i++) score += (double) query[i] * row.vector[i];
            hits.add(new Hit(id, score));
        }
        return hits.stream().sorted(Comparator.comparingDouble(Hit::score).reversed().thenComparing(Hit::key))
                .limit(limit).map(Hit::key).toList();
    }

    public void failure(String key, long elapsedMillis, Exception exception) {
        Loaded index = indexes.get(key);
        LOG.warn("vector_index state=FAILED index={} elapsedMs={} reason={} ready={}", key, elapsedMillis,
                exception.getClass().getSimpleName(), index != null && fresh(index.checked));
        states.put(key, "FAILED");
    }

    private boolean usable(Loaded index, String fingerprint) {
        return index != null && fingerprint.equals(index.fingerprint) && fresh(index.checked);
    }

    private boolean fresh(Instant checked) { return checked.plus(maxAge).isAfter(Instant.now()); }

    private Map<String, Row> decode(JdbcVectorSnapshotStore.Snapshot snapshot) throws IOException {
        if (snapshot.payload() == null || !hash(snapshot.payload()).equals(snapshot.hash())) throw new IOException("Invalid snapshot checksum");
        Map<String, Row> rows = mapper.readValue(snapshot.payload(), new com.fasterxml.jackson.core.type.TypeReference<HashMap<String, Row>>() { });
        validateRows(rows);
        return Map.copyOf(rows);
    }

    private static void validateRows(Map<String, Row> rows) throws IOException {
        if (rows.size() > MAX_ROWS) throw new IOException("Snapshot row limit exceeded");
        int dimensions = -1;
        for (var entry : rows.entrySet()) {
            Row row = entry.getValue();
            if (entry.getKey().length() > 200 || row == null || row.digest() == null || !row.digest().matches("[a-f0-9]{64}")) {
                throw new IOException("Invalid index entry");
            }
            magnitude(row.vector());
            if (dimensions != -1 && dimensions != row.vector().length) throw new IOException("Inconsistent vector dimensions");
            dimensions = row.vector().length;
            if ((long) dimensions * rows.size() > MAX_COMPONENTS) throw new IOException("Snapshot vector budget exceeded");
        }
    }

    private static double magnitude(float[] vector) throws IOException {
        if (vector == null || vector.length == 0 || vector.length > MAX_DIMENSIONS) throw new IOException("Invalid vector dimensions");
        double sum = 0;
        for (float value : vector) sum += (double) value * value;
        if (!Double.isFinite(sum) || sum == 0) throw new IOException("Invalid embedding");
        return Math.sqrt(sum);
    }

    private static float[] normalize(float[] vector) throws IOException {
        double magnitude = magnitude(vector);
        float[] result = vector.clone();
        for (int i = 0; i < result.length; i++) result[i] /= magnitude;
        return result;
    }

    private void status(String key, String state, long generation, int rows) {
        String previous = states.put(key, state);
        if (!state.equals(previous)) LOG.info("vector_index state={} index={} generation={} rows={}", state, key, generation, rows);
    }

    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
}
