package org.symphonykernel.steps;

import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.symphonykernel.ChatResponse;
import org.symphonykernel.ExecutionContext;
import org.symphonykernel.agentic.AgenticPlanner;

import reactor.core.publisher.Flux;

/**
 * AgenticStep is a step implementation that delegates to the AgenticPlanner
 * for dynamic, LLM-driven plan-and-execute workflows. Instead of following
 * a predefined flow, the LLM decides which tools to call and in what order.
 * <p>
 * Register a Knowledge entry with QueryType.AGENTIC to use this step.
 * Tools are read-only by default; explicitly configured external writes require user approval.
 * </p>
 */
@Service
public class AgenticStep extends BaseStep {

    private static final Logger logger = LoggerFactory.getLogger(AgenticStep.class);

    @Autowired
    private AgenticPlanner agenticPlanner;

    @Autowired
    private WorkflowCheckpointStore checkpointStore;

    @Autowired
    private HumanInLoopStateStore inputStore;

    @Override
    public ChatResponse getResponse(ExecutionContext ctx) {
        logger.info("Executing AgenticStep for: {}", ctx.getName());
        ChatResponse response = agenticPlanner.execute(ctx);
        if (response instanceof AgenticPlanner.Pause pause) {
            return persistPause(ctx, pause);
        }
        saveFinalResult(ctx, response);
        return response;
    }

    private ChatResponse persistPause(ExecutionContext ctx, AgenticPlanner.Pause pause) {
        String id = ctx.getRequestId();
        var state = pause.checkpoint();
        var session = ctx.getUserSession();
        var checkpoint = new WorkflowCheckpoint();
        checkpoint.setRequestId(id);
        checkpoint.setKnowledgeName(ctx.getKnowledge().getName());
        checkpoint.setModelName(ctx.getModelName());
        checkpoint.setAgenticState(state);
        checkpoint.setResolvedValues(pause.resolved());

        var payload = objectMapper.createObjectNode().put("status", "AWAITING_INPUT")
                .put("requestId", id).put("question", state.question());
        boolean registered = false;
        try {
            inputStore.putAgenticPending(checkpoint, session.getSessionID(), session.getUserId());
            registered = true;
            checkpointStore.save(checkpoint);
                logger.info("Agentic event=checkpoint_saved requestId={} kind={} pausesUsed={}",
                    id, state.approval() == null ? "clarification" : "approval", state.pausesConsumed());
        } catch (RuntimeException ex) {
            if (registered) {
                try {
                    checkpointStore.delete(id);
                } catch (RuntimeException cleanup) {
                    logger.warn("Could not remove incomplete agent checkpoint for {}", id);
                }
                try {
                    inputStore.clearPending(id);
                } catch (RuntimeException cleanup) {
                    logger.warn("Could not remove incomplete pending agent input for {}", id);
                }
            }
                logger.warn("Agentic event=checkpoint_save_failed requestId={} pendingRegistered={} exceptionType={}",
                    id, registered, ex.getClass().getSimpleName());
            var failure = new ChatResponse("Could not save the agent clarification. Please retry the original request.");
            failure.setStatusCode("ERROR");
            return failure;
        }
        var response = new ChatResponse();
        response.setStatusCode("PROCESSING");
        response.setData(objectMapper.createArrayNode().add(payload));
        response.setMessage(state.question());
        response.setMessageType("Text");
        return response;
    }

    private void saveFinalResult(ExecutionContext ctx, ChatResponse response) {
        if (!"SUCCESS".equals(response.getStatusCode())) return;
        if (response.getData() != null) {
            saveStepData(ctx, response.getData());
        } else if (response.getMessage() != null) {
            saveStepData(ctx, response.getMessage());
        }
    }

    @Override
    public Flux<String> getResponseStream(ExecutionContext ctx) {
        logger.info("Executing AgenticStep stream for: {}", ctx.getName());
        return Flux.defer(() -> {
            var sequence = new AtomicLong();
            return agenticPlanner.streamEvents(ctx).concatMap(event -> {
                long position = sequence.incrementAndGet();
                if (event.result() == null) {
                    String message = event.message().strip();
                    return Flux.just(streamStatus(ctx, "agentic", "Generating output:".equals(message)
                            ? "Generating output..." : message, position));
                }
                ChatResponse response = event.result() instanceof AgenticPlanner.Pause pause
                        ? persistPause(ctx, pause) : event.result();
                if ("PROCESSING".equals(response.getStatusCode())) {
                    return Flux.just(streamStatus(ctx, "human_loop", "Awaiting your input", position),
                            streamContent(ctx, "human_loop", response.getData().get(0).toString(), sequence.incrementAndGet()),
                            streamComplete(ctx, "human_loop", "Paused for user input", sequence.incrementAndGet()));
                }
                saveFinalResult(ctx, response);
                if ("ERROR".equals(response.getStatusCode())) {
                    return Flux.just(streamError(ctx, "agentic", response.getMessage(), position));
                }
                return Flux.just(streamContent(ctx, "response", response.getMessage(), position));
            });
        });
    }
}
