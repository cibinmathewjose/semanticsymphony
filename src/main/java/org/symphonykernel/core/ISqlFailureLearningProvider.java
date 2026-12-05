package org.symphonykernel.core;

import java.util.List;
import java.util.Optional;

/** Optional host-provided, shared SQL failure guidance. Implementations own scope and persistence. */
public interface ISqlFailureLearningProvider {
    /** Records structured JDBC diagnostics only, not SQL, questions, or exception messages. */
    void recordFailure(String database, int vendorCode, String sqlState);

    /** Returns bounded, trusted SQL guidance for this configured database. */
    List<String> findHints(String database, int limit);

    /** Returns private query preferences for the session owner, never shared guidance. */
    default Optional<String> findUserDirections(String database, String userId) {
        return Optional.empty();
    }

        /** Records private NL-to-SQL session history, separate from shared prompt guidance. */
        default void recordSession(String database, SessionDetail detail) { }

        /** Timing is end-to-end; nullable counters indicate unavailable measurements. */
        record SessionDetail(String requestId, String userId, String userInput, String sqlGenerated,
            Integer resultRawCount, Long executionTimeMs, Long inputTokens, Long outputTokens) { }

    /** Reports a completed generated query; the host decides whether its duration is slow enough to persist. */
    default void recordSlowQuery(String database, String requestId, long elapsedMs) {
        // Optional for hosts that do not collect query performance observations.
    }

    /** Returns authoritative column aliases, or empty Optional when not managed for this database. */
    default Optional<List<FriendlyName>> findFriendlyNames(String database) {
        return Optional.empty();
    }

    /** A business label and its schema-qualified physical column reference. */
    record FriendlyName(String friendly, String table, String column) { }
}