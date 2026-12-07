package org.symphonykernel.agentic;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

/** State saved at an agent clarification boundary, excluding model reasoning. */
public record AgenticCheckpoint(String originalQuery, String question, JsonNode variables,
        List<String> observations, int remainingIterations, int remainingActions, long remainingNanos,
        int pausesConsumed, List<Exchange> exchanges, Approval approval) {

    public static final int MAX_ANSWER_LENGTH = 2_000;

    public AgenticCheckpoint {
        exchanges = exchanges == null ? List.of() : List.copyOf(exchanges);
        pausesConsumed = Math.max(1, pausesConsumed);
    }

    public AgenticCheckpoint(String originalQuery, String question, JsonNode variables, List<String> observations,
            int remainingIterations, int remainingActions, long remainingNanos) {
        this(originalQuery, question, variables, observations, remainingIterations, remainingActions, remainingNanos,
                1, List.of(), null);
    }

    public record Exchange(String question, String answer) { }

    public record Approval(String tool, JsonNode arguments, String destinationId, String token) { }

    /** A claimed human answer. This is not deserialized from a chat request. */
    public record Reply(AgenticCheckpoint checkpoint, String answer) { }

    public static boolean validAnswer(String answer) {
        return answer != null && !answer.isBlank() && answer.length() <= MAX_ANSWER_LENGTH;
    }
}