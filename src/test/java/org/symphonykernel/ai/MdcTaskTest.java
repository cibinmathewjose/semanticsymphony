package org.symphonykernel.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class MdcTaskTest {

    @Test
    void propagatesSubmissionContextAndRestoresWorkerAfterFailure() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            worker.submit(() -> MDC.put("requestId", "worker-context")).get(5, TimeUnit.SECONDS);
            try (var ignored = MDC.putCloseable("requestId", "caller-context")) {
                var failed = worker.submit(MdcTask.capture(() -> {
                    assertEquals("caller-context", MDC.get("requestId"));
                    throw new IllegalStateException("test failure");
                }));
                assertThrows(ExecutionException.class, () -> failed.get(5, TimeUnit.SECONDS));

                assertEquals("caller-context", CompletableFuture.supplyAsync(() -> MDC.get("requestId"),
                        MdcTask.propagating(worker)).get(5, TimeUnit.SECONDS));
            }
            assertEquals("worker-context", worker.submit(() -> MDC.get("requestId")).get(5, TimeUnit.SECONDS));
        } finally {
            worker.shutdownNow();
        }
    }
}