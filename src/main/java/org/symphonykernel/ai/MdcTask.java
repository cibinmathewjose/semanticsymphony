package org.symphonykernel.ai;

import java.util.Map;
import java.util.concurrent.Executor;

import org.slf4j.MDC;

final class MdcTask {
    private MdcTask() {
    }

    static Executor propagating(Executor executor) {
        return task -> executor.execute(capture(task));
    }

    static Runnable capture(Runnable task) {
        Map<String, String> submitted = MDC.getCopyOfContextMap();
        RequestTokenUsage usage = RequestTokenUsage.current();
        return () -> {
            Map<String, String> previous = MDC.getCopyOfContextMap();
            try {
                MDC.setContextMap(submitted);
                RequestTokenUsage.with(usage, () -> {
                    task.run();
                    return null;
                });
            } finally {
                MDC.setContextMap(previous);
            }
        };
    }
}