package org.symphonykernel.steps;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Service;
import org.symphonykernel.agentic.AgenticCheckpoint;

/**
 * Default in-memory implementation for {@link HumanInLoopStateStore}.
 */
@Service
public class InMemoryHumanInLoopStateStore implements HumanInLoopStateStore {

    private static final long PENDING_INPUT_TTL_MILLIS = TimeUnit.MINUTES.toMillis(5);

    private final ConcurrentHashMap<String, CompletableFuture<String>> pendingInputs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> submittedInputs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> pendingQuestions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> agentGenerations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> pendingCreatedAt = new ConcurrentHashMap<>();
    private record SessionOwner(String session, String user) { }

    private final ConcurrentHashMap<String, SessionOwner> pendingRequestToSession = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SessionOwner, String> pendingSessionToRequest = new ConcurrentHashMap<>();

    @Override
    public void putPending(String requestId, String sessionId, String question, CompletableFuture<String> future) {
        putPending(requestId, sessionId, null, question, future);
    }

    @Override
    public synchronized void putPending(String requestId, String sessionId, String user, String question,
            CompletableFuture<String> future) {
        if (requestId == null || requestId.isBlank()) {
            return;
        }
        if (isAwaitingInput(requestId)) {
            throw new IllegalStateException("A pending input already exists for this request");
        }
        if (future != null) {
            pendingInputs.put(requestId, future);
        } else {
            pendingInputs.remove(requestId);
        }
        submittedInputs.remove(requestId);
        pendingQuestions.put(requestId, question);
        pendingCreatedAt.put(requestId, System.currentTimeMillis());
        if (sessionId != null && !sessionId.isBlank()) {
            var owner = new SessionOwner(sessionId, user);
            pendingRequestToSession.put(requestId, owner);
            pendingSessionToRequest.put(owner, requestId);
        }
    }

    @Override
    public synchronized void putAgenticPending(WorkflowCheckpoint checkpoint, String sessionId, String user) {
        String id = checkpoint.getRequestId();
        putPending(id, sessionId, user, checkpoint.getAgenticState().question(), null);
        String generation = UUID.randomUUID().toString();
        agentGenerations.put(id, generation);
        checkpoint.setGeneration(generation);
    }

    @Override
    public synchronized boolean submitInput(String requestId, String userInput) {
        if (isExpired(requestId)) {
            clearPending(requestId);
            return false;
        }
        if (!pendingQuestions.containsKey(requestId) && !pendingInputs.containsKey(requestId)) {
            return false;
        }
        submittedInputs.put(requestId, userInput);
        CompletableFuture<String> future = pendingInputs.get(requestId);
        if (future != null) {
            future.complete(userInput);
        }
        return true;
    }

    @Override
    public synchronized String getPendingQuestion(String requestId) {
        if (isExpired(requestId)) {
            clearPending(requestId);
            return null;
        }
        return pendingQuestions.get(requestId);
    }

    @Override
    public synchronized boolean isAwaitingInput(String requestId) {
        if (isExpired(requestId)) {
            clearPending(requestId);
            return false;
        }
        return pendingQuestions.containsKey(requestId);
    }

    @Override
    public String getPendingRequestIdBySession(String sessionId) {
        return getPendingRequestIdBySession(sessionId, null);
    }

    @Override
    public synchronized String getPendingRequestIdBySession(String sessionId, String user) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        String requestId = pendingSessionToRequest.get(new SessionOwner(sessionId, user));
        if (requestId == null || requestId.isBlank()) {
            return null;
        }
        if (isExpired(requestId)) {
            clearPending(requestId);
            return null;
        }
        return requestId;
    }

    @Override
    public synchronized String consumeSubmittedInput(String requestId) {
        if (isExpired(requestId)) {
            clearPending(requestId);
            return null;
        }
        return submittedInputs.remove(requestId);
    }

    @Override
    public synchronized String claimAnswer(WorkflowCheckpoint checkpoint, String answer) {
        String id = checkpoint.getRequestId();
        if (!isAwaitingInput(id)) return null;
        String generation = agentGenerations.get(id);
        if (checkpoint.getAgenticState() != null ? generation == null || !generation.equals(checkpoint.getGeneration())
            : generation != null) {
            return null;
        }
        String selected = checkpoint.getAgenticState() != null
                ? (AgenticCheckpoint.validAnswer(answer) ? answer : null)
                : (answer == null || answer.isBlank() ? consumeSubmittedInput(id) : answer);
        if (selected != null) clearPending(id);
        return selected;
    }

    @Override
    public synchronized void clearPending(String requestId) {
        pendingInputs.remove(requestId);
        submittedInputs.remove(requestId);
        pendingQuestions.remove(requestId);
        agentGenerations.remove(requestId);
        pendingCreatedAt.remove(requestId);
        SessionOwner owner = pendingRequestToSession.remove(requestId);
        if (owner != null) {
            pendingSessionToRequest.remove(owner, requestId);
        }
    }

    private boolean isExpired(String requestId) {
        if (requestId == null) {
            return true;
        }
        Long createdAt = pendingCreatedAt.get(requestId);
        if (createdAt == null) {
            return false;
        }
        return System.currentTimeMillis() - createdAt > PENDING_INPUT_TTL_MILLIS;
    }
}
