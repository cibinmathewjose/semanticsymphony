package org.symphonykernel.ai;

import java.util.List;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.embedding.EmbeddingModel;
import org.symphonykernel.providers.SessionProvider;

import io.micrometer.context.ContextRegistry;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Hooks;

/** Attribution for a persisted turn, independent of conversation IDs and logging. */
public final class RequestTokenUsage {
    private static final Logger logger = LoggerFactory.getLogger(RequestTokenUsage.class);
    private static final String KEY = RequestTokenUsage.class.getName();
    private static final ThreadLocal<RequestTokenUsage> CURRENT = new ThreadLocal<>();

    static {
        ContextRegistry.getInstance().registerThreadLocalAccessor(KEY, CURRENT);
        Hooks.enableAutomaticContextPropagation();
    }

    private final SessionProvider sessions;
    private String requestId;
    private Counts pending;

    RequestTokenUsage(SessionProvider sessions, String requestId) {
        this.sessions = sessions;
        this.requestId = requestId;
    }

    static RequestTokenUsage current() {
        return CURRENT.get();
    }

    static <T> T with(RequestTokenUsage scope, Supplier<T> action) {
        RequestTokenUsage previous = current();
        if (scope == null) CURRENT.remove(); else CURRENT.set(scope);
        try {
            return action.get();
        } finally {
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
        }
    }

    <T> Flux<T> propagate(Flux<T> flux) {
        return flux.contextWrite(context -> context.put(KEY, this));
    }

    synchronized boolean hasUnboundUsage() {
        return requestId == null && pending != null;
    }

    synchronized boolean isBoundTo(String id) {
        return id != null && id.equals(requestId);
    }

    synchronized void bindNewTurn(String id) {
        if (id == null || requestId != null) return;
        requestId = id;
        try {
            sessions.startTokenUsage(id);
        } catch (RuntimeException ex) {
            logger.warn("Unable to initialize token accounting for requestId={}", id, ex);
        }
        if (pending != null) {
            persist(pending);
            pending = null;
        }
    }

    static boolean hasChatCounts(Usage usage) {
        return usage != null && (positive(usage.getPromptTokens()) || positive(usage.getCompletionTokens())
                || positive(usage.getTotalTokens()));
    }

    private static boolean positive(Integer value) {
        return value != null && value > 0;
    }

    private static Long count(Integer value) {
        return value == null || value < 0 ? null : value.longValue();
    }

    void chat(Usage usage, boolean partial) {
        if (!hasChatCounts(usage)) {
            add(new Counts(null, null, null, null, true));
            return;
        }
        Long prompt = count(usage.getPromptTokens());
        Long completion = count(usage.getCompletionTokens());
        Long total = count(usage.getTotalTokens());
        add(new Counts(prompt, completion, total, null, partial || prompt == null || completion == null || total == null));
    }

    public static void recordEmbedding(Integer tokens) {
        RequestTokenUsage scope = current();
        if (scope != null) scope.add(new Counts(null, null, null, count(tokens), !positive(tokens)));
    }

    public static float[] embedQuery(EmbeddingModel model, String query) {
        if (current() == null) return model.embed(query);
        Integer tokens = null;
        try {
            var response = model.embedForResponse(List.of(query));
            Usage usage = response.getMetadata() == null ? null : response.getMetadata().getUsage();
            if (hasChatCounts(usage)) {
                tokens = positive(usage.getTotalTokens()) ? usage.getTotalTokens() : usage.getPromptTokens();
            }
            return response.getResult().getOutput();
        } finally {
            recordEmbedding(tokens);
        }
    }

    public static void recordChat(Long prompt, Long completion, Long total) {
        RequestTokenUsage scope = current();
        if (scope != null) scope.add(new Counts(prompt, completion, total, null,
                prompt == null || completion == null || total == null));
    }

    public static void markMissing() {
        RequestTokenUsage scope = current();
        if (scope != null) scope.add(new Counts(null, null, null, null, true));
    }

    private synchronized void add(Counts counts) {
        if (requestId == null) pending = pending == null ? counts : pending.plus(counts);
        else persist(counts);
    }

    private void persist(Counts counts) {
        try {
            sessions.appendTokenUsage(requestId, counts.prompt(), counts.completion(), counts.total(),
                    counts.embedding(), counts.missing());
        } catch (RuntimeException ex) {
            // An ambiguous commit must not be retried as an increment.
            logger.warn("Unable to persist token usage for requestId={}", requestId, ex);
            try {
                sessions.appendTokenUsage(requestId, null, null, null, null, true);
            } catch (RuntimeException missingFlagFailure) {
                logger.warn("Unable to flag missing token usage for requestId={}", requestId, missingFlagFailure);
            }
        }
    }

    private record Counts(Long prompt, Long completion, Long total, Long embedding, boolean missing) {
        Counts plus(Counts other) {
            return new Counts(sum(prompt, other.prompt), sum(completion, other.completion),
                    sum(total, other.total), sum(embedding, other.embedding), missing || other.missing);
        }

        private static Long sum(Long left, Long right) {
            if (left == null) return right;
            if (right == null) return left;
            return left + right;
        }
    }
}