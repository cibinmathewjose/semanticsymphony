package org.symphonykernel.ai;

import java.util.List;
import java.util.Map;

/** Ranks currently active Knowledge descriptions by semantic similarity. */
public interface VectorIntentMatcher {
    /** Supplies the current active catalog. Persistent backends may reconcile it separately. */
    void refreshIndex(Map<String, String> knowledgeDescriptions);

    /** Returns eligible matches in descending score order. */
    List<MatchResult> findMatches(String query);

    boolean isIndexReady();

    record MatchResult(String knowledgeName, double score) {
        public String getKnowledgeName() { return knowledgeName; }
        public double getScore() { return score; }
    }
}