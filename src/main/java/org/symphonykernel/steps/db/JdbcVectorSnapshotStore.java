package org.symphonykernel.steps.db;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

import javax.sql.DataSource;

/** Oracle application-DB adapter; source databases need only ordinary SELECT support. */
final class JdbcVectorSnapshotStore {
    static final int MAX_BYTES = 16 * 1024 * 1024;
    private final DataSource database;
    private final String table;

    JdbcVectorSnapshotStore(DataSource database, String table) {
        if (!table.matches("[A-Z_][A-Z0-9_]*(\\.[A-Z_][A-Z0-9_]*)?")) {
            throw new IllegalArgumentException("Invalid vector snapshot table identifier");
        }
        this.database = database;
        this.table = table;
    }

    record Snapshot(long generation, String fingerprint, String digest, Instant checked, String hash, byte[] payload) { }

    void verifyAccess(boolean writer) throws SQLException {
        try (var connection = database.getConnection()) {
            try (var stmt = connection.prepareStatement("SELECT INDEX_ID,GENERATION,FINGERPRINT,SOURCE_DIGEST,"
                    + "CHECKED_AT,PAYLOAD_HASH,PAYLOAD FROM " + table + " WHERE 1=0")) {
                stmt.setQueryTimeout(15);
                stmt.executeQuery().close();
            }
            if (writer) {
                connection.setAutoCommit(false);
                try {
                    verifyWrite(connection, "INSERT INTO " + table + " (INDEX_ID) SELECT INDEX_ID FROM " + table + " WHERE 1=0");
                    verifyWrite(connection, "UPDATE " + table + " SET LEASE_TOKEN=NULL,LEASE_UNTIL=NULL,GENERATION=0,"
                            + "FINGERPRINT=NULL,SOURCE_DIGEST=NULL,SAVED_AT=NULL,CHECKED_AT=NULL,PAYLOAD_HASH=NULL,"
                            + "PAYLOAD=NULL WHERE 1=0");
                } finally {
                    connection.rollback();
                }
            }
        }
    }

    private static void verifyWrite(java.sql.Connection connection, String sql) throws SQLException {
        try (var stmt = connection.prepareStatement(sql)) {
            stmt.setQueryTimeout(15);
            stmt.executeUpdate();
        }
    }

    Snapshot read(String key, long knownGeneration) throws SQLException, IOException {
        String metadata = "SELECT GENERATION,FINGERPRINT,SOURCE_DIGEST,CHECKED_AT,PAYLOAD_HASH FROM "
                + table + " WHERE INDEX_ID=? AND GENERATION>0";
        String sql = metadata.replace("PAYLOAD_HASH FROM", "PAYLOAD_HASH,PAYLOAD FROM");
        if (knownGeneration >= 0) {
            try (var connection = database.getConnection(); var stmt = connection.prepareStatement(metadata)) {
                stmt.setQueryTimeout(15);
                stmt.setString(1, key);
                try (var rs = stmt.executeQuery()) {
                    if (!rs.next()) return null;
                    if (rs.getLong(1) == knownGeneration) {
                        return new Snapshot(knownGeneration, rs.getString(2), rs.getString(3),
                                rs.getObject(4, OffsetDateTime.class).toInstant(), rs.getString(5), null);
                    }
                }
            }
        }
        try (var connection = database.getConnection(); var stmt = connection.prepareStatement(sql)) {
            stmt.setQueryTimeout(15);
            stmt.setString(1, key);
            try (var rs = stmt.executeQuery()) {
                if (!rs.next()) return null;
                try (var stream = rs.getBinaryStream(6)) {
                    byte[] payload = stream == null ? null : stream.readNBytes(MAX_BYTES + 1);
                    if (payload != null && payload.length > MAX_BYTES) throw new IOException("Snapshot too large");
                    return new Snapshot(rs.getLong(1), rs.getString(2), rs.getString(3),
                            rs.getObject(4, OffsetDateTime.class).toInstant(), rs.getString(5), payload);
                }
            }
        }
    }

    String acquire(String key) throws SQLException {
        // Pre-create the lease row if necessary. Concurrent insertion is harmless.
        try {
            update("INSERT INTO " + table + " (INDEX_ID) SELECT ? FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM "
                    + table + " WHERE INDEX_ID=?)", stmt -> { stmt.setString(1, key); stmt.setString(2, key); });
        } catch (SQLException ex) {
            if (ex.getErrorCode() != 1) throw ex;
        }
        String token = UUID.randomUUID().toString();
        int claimed = update("UPDATE " + table + " SET LEASE_TOKEN=?,LEASE_UNTIL=SYSTIMESTAMP + INTERVAL '15' MINUTE"
                + " WHERE INDEX_ID=? AND (LEASE_UNTIL IS NULL OR LEASE_UNTIL <= SYSTIMESTAMP)", stmt -> {
                    stmt.setString(1, token); stmt.setString(2, key);
                });
        return claimed == 1 ? token : null;
    }

    void publish(String key, String token, String fingerprint, String digest, String hash, byte[] payload) throws SQLException {
        String checked = "CHECKED_AT=LEASE_UNTIL - INTERVAL '15' MINUTE";
        String assignments = payload == null ? checked : checked
            + ",SAVED_AT=SYSTIMESTAMP,GENERATION=GENERATION+1,FINGERPRINT=?,SOURCE_DIGEST=?,PAYLOAD_HASH=?,PAYLOAD=?";
        if (update("UPDATE " + table + " SET " + assignments
                + " WHERE INDEX_ID=? AND LEASE_TOKEN=? AND LEASE_UNTIL>SYSTIMESTAMP", stmt -> {
                    int i = 1;
                    if (payload != null) {
                        stmt.setString(i++, fingerprint); stmt.setString(i++, digest); stmt.setString(i++, hash);
                        stmt.setBinaryStream(i++, new ByteArrayInputStream(payload), payload.length);
                    }
                    stmt.setString(i++, key); stmt.setString(i, token);
                }) != 1) throw new SQLException("Vector snapshot lease lost");
    }

    void release(String key, String token) throws SQLException {
        update("UPDATE " + table + " SET LEASE_TOKEN=NULL,LEASE_UNTIL=NULL WHERE INDEX_ID=? AND LEASE_TOKEN=?",
                stmt -> { stmt.setString(1, key); stmt.setString(2, token); });
    }

    private int update(String sql, Binder binder) throws SQLException {
        try (var connection = database.getConnection(); var stmt = connection.prepareStatement(sql)) {
            // Every write is its own committed, fenced statement. No connection is held during embedding.
            if (!connection.getAutoCommit()) connection.setAutoCommit(true);
            stmt.setQueryTimeout(15);
            binder.bind(stmt);
            return stmt.executeUpdate();
        }
    }

    @FunctionalInterface
    private interface Binder { void bind(java.sql.PreparedStatement stmt) throws SQLException; }
}
