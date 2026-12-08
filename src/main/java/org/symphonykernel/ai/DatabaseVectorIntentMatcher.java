package org.symphonykernel.ai;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.symphonykernel.core.IknowledgeBase;
import org.symphonykernel.steps.db.VectorSnapshots;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PreDestroy;

/** Persists Knowledge description embeddings in the application database and ranks restored vectors locally. */
@Component
@ConditionalOnProperty(name = {"symphony.intent.vector.enabled", "symphony.intent.vector.database.enabled"}, havingValue = "true")
public class DatabaseVectorIntentMatcher implements VectorIntentMatcher {
    private static final Logger LOG = LoggerFactory.getLogger(DatabaseVectorIntentMatcher.class);
    private static final String DB_PREFIX = "symphony.intent.vector.database.";
    private final IknowledgeBase knowledgeBase;
    private final VectorSnapshots snapshots;
    private final String key;
    private final String fingerprint;
    private final boolean writer;
    private final long refreshSeconds;
    private final double threshold;
    private final int topK;
    private final AtomicReference<Map<String, String>> currentDigests = new AtomicReference<>(Map.of());
    private ScheduledExecutorService worker;

    public DatabaseVectorIntentMatcher(DataSource dataSource, ObjectMapper mapper, EmbeddingModel model,
                                       IknowledgeBase knowledgeBase, Environment environment) {
        this.knowledgeBase = knowledgeBase;
        String catalog = environment.getProperty(DB_PREFIX + "catalog", "default");
        if (!catalog.matches("[A-Za-z0-9_.-]{1,90}")) {
            throw new IllegalArgumentException("Invalid intent vector database catalog identifier");
        }
        key = "intent:" + catalog;
        writer = environment.getProperty(DB_PREFIX + "writer", Boolean.class, false);
        snapshots = VectorSnapshots.open(environment, DB_PREFIX, dataSource, mapper, model, writer);
        fingerprint = snapshots.textFingerprint(key);
        refreshSeconds = environment.getProperty(DB_PREFIX + "refresh-seconds", Long.class, 300L);
        threshold = environment.getProperty("symphony.intent.vector.similarity-threshold", Double.class, 0.78);
        topK = environment.getProperty("symphony.intent.vector.top-k", Integer.class, 3);
        if (refreshSeconds < 1 || topK < 1 || !Double.isFinite(threshold) || threshold < -1 || threshold > 1) {
            throw new IllegalArgumentException("Invalid intent vector refresh interval, score threshold, or top-k");
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (worker != null) {
            return;
        }
        worker = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "intent-vector-snapshots");
            thread.setDaemon(true);
            return thread;
        });
        worker.scheduleWithFixedDelay(this::restore, 0, 30, TimeUnit.SECONDS);
        if (writer) {
            worker.scheduleWithFixedDelay(this::reconcile, 0, refreshSeconds, TimeUnit.SECONDS);
        }
    }

    @PreDestroy
    synchronized void stop() {
        if (worker != null) {
            worker.shutdownNow();
        }
    }

    void reconcile() {
        long start = System.nanoTime();
        try {
            snapshots.reconcileText(key, fingerprint, () -> embeddingTexts(knowledgeBase.getActiveKnowledgeDescriptions()));
            restore();
        } catch (Exception ex) {
            snapshots.failure(key, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), ex);
        }
    }

    void restore() {
        long start = System.nanoTime();
        try {
            snapshots.restore(key, fingerprint);
        } catch (Exception ex) {
            snapshots.failure(key, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), ex);
        }
    }

    @Override
    public void refreshIndex(Map<String, String> descriptions) {
        Map<String, String> digests = embeddingTexts(descriptions);
        digests.replaceAll((name, text) -> VectorSnapshots.textDigest(text));
        currentDigests.set(Map.copyOf(digests));
    }

    private static Map<String, String> embeddingTexts(Map<String, String> descriptions) {
        Map<String, String> texts = new HashMap<>();
        descriptions.forEach((name, description) -> {
            if (name != null && description != null && !description.isBlank()) {
                texts.put(name, name + ": " + description);
            }
        });
        return texts;
    }

    @Override
    public List<MatchResult> findMatches(String query) {
        if (query == null || query.isBlank() || !isIndexReady()) {
            return List.of();
        }
        try {
            return snapshots.rankText(key, fingerprint, query, currentDigests.get(), threshold, topK).stream()
                    .map(hit -> new MatchResult(hit.key(), hit.score())).toList();
        } catch (IOException | RuntimeException ex) {
                LOG.atWarn().setMessage("Persisted intent vector lookup unavailable: {}")
                    .addArgument(() -> ex.getClass().getSimpleName()).log();
            return List.of();
        }
    }

    @Override
    public boolean isIndexReady() {
        return snapshots.ready(key, fingerprint);
    }
}