package org.symphonykernel.steps;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.symphonykernel.ChatResponse;
import org.symphonykernel.ExecutionContext;
import org.symphonykernel.FlowItem;
import org.symphonykernel.FlowJson;
import org.symphonykernel.Knowledge;
import org.symphonykernel.LLMRequest;
import org.symphonykernel.ai.AnswerFormat;
import org.symphonykernel.ai.KnowledgeExecuterFactory;
import org.symphonykernel.core.IAIClient;
import org.symphonykernel.core.IPluginLoader;
import org.symphonykernel.core.IStep;
import org.symphonykernel.transformer.JsonTransformer;
import org.symphonykernel.transformer.PlatformHelper;
import org.symphonykernel.transformer.TemplateResolver;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jayway.jsonpath.JsonPath;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Symphony is a step implementation for handling various execution contexts.
 * It integrates multiple helpers and provides methods for query execution and response generation.
 */
@Service
public class Symphony extends BaseStep {

    private static final Logger logger = LoggerFactory.getLogger(Symphony.class);

    @Autowired
    IPluginLoader pluginLoader;
    
    @Autowired
    TemplateResolver templateResolver;
    

    @Autowired
    PlatformHelper platformHelper;

    @Autowired
    private KnowledgeExecuterFactory knowledgeExecuterFactory;
    
    @Autowired
    IAIClient azureOpenAIHelper;

    @Autowired
    WorkflowCheckpointStore workflowCheckpointStore;

    private static final String AWAITING_INPUT_STATUS = "AWAITING_INPUT";
    

    @Override
    public ChatResponse getResponse(ExecutionContext ctx) {
        JsonNode input = ctx.getVariables();
        Knowledge _symphony = ctx.getKnowledge();
        ArrayNode jsonArray = objectMapper.createArrayNode();
        logger.info("Executing Symphony {} with {}", _symphony.getName(), input);
        ConcurrentHashMap<String, JsonNode> resolvedValues = new ConcurrentHashMap<>(ctx.getResolvedValues());
        resolvedValues.putIfAbsent("input", input == null ? objectMapper.createObjectNode() : input);
        try {
            FlowJson parsed = objectMapper.readValue(_symphony.getData(), FlowJson.class);
            processFlowItemsByOrder(parsed, ctx, resolvedValues)
            .then()
            .block();
            processFinalResponse(parsed, ctx, _symphony, resolvedValues, jsonArray);
        } catch (WorkflowPausedException paused) {
            jsonArray.removeAll();
            if (paused.getAwaitingInputNode() != null) {
                jsonArray.add(paused.getAwaitingInputNode());
            }
            saveStepData(ctx, jsonArray);
        } catch (JsonProcessingException e) {
            handleJsonProcessingException(e, jsonArray);
        }
        logger.info("Data {}", jsonArray); // Consider removing if sensitive
        ChatResponse a = new ChatResponse();
        a.setData(jsonArray);
        saveStepData(ctx, jsonArray);
        return a;
    }
    @Override
    public Flux<String> getResponseStream(ExecutionContext ctx) {       
        Knowledge _symphony = ctx.getKnowledge();       
        ConcurrentHashMap<String, JsonNode> resolvedValues = new ConcurrentHashMap<>(ctx.getResolvedValues());
        resolvedValues.putIfAbsent("input", ctx.getVariables() == null ? objectMapper.createObjectNode() : ctx.getVariables());
        logger.info("Executing Symphony {} with {}", _symphony.getName(), ctx.getVariables());
        try {
            FlowJson parsed = objectMapper.readValue(_symphony.getData(), FlowJson.class);
            // If Result references a flow item, defer its processing to the final response phase
            String resultKey = deferredResultKey(parsed);
            StringBuilder responseAccumulator = new StringBuilder();
            AtomicLong sequence = new AtomicLong(0);
            AtomicReference<ObjectNode> pausedNode = new AtomicReference<>();
            java.util.concurrent.atomic.AtomicBoolean flowFailed = new java.util.concurrent.atomic.AtomicBoolean();
            logger.info("stream.start requestId={} conversationId={} stage=symphony", ctx.getRequestId(),
                    ctx.getRequest() != null ? ctx.getRequest().getConversationId() : "");
            return Flux.just(streamStatus(ctx, "symphony", "Gathering information...", sequence.incrementAndGet()))
                .concatWith(
                    // Stream progress items immediately as they arrive
                    processFlowItemsByOrder(parsed, ctx, resolvedValues, resultKey, sequence)
                        .onErrorResume(e -> {
                            if (e instanceof WorkflowPausedException paused) {
                                pausedNode.set(paused.getAwaitingInputNode());
                                return buildPauseStream(ctx, paused.getAwaitingInputNode(), sequence);
                            }
                            flowFailed.set(true);
                            logger.error("Error in processFlowItemsByOrder: {}", e.getMessage());
                            return Flux.just(streamError(ctx, "flow_items", "Error: " + e.getMessage(), sequence.incrementAndGet()));
                        })
                )
                .concatWith(
                    // After all flow items complete, stream the final response
                    Flux.defer(() -> {
                        if (pausedNode.get() != null || flowFailed.get()) {
                            return Flux.empty();
                        }
                        logger.info("Completed processing flow items, now processing final response as stream");
                        return processFinalResponseAsStream(parsed, ctx, _symphony, resolvedValues, sequence)
                            .onErrorResume(e -> {
                                logger.error("Error in processFinalResponseAsStream: {}", e.getMessage());
                                return Flux.just(streamError(ctx, "final_response", "Error: " + e.getMessage(), sequence.incrementAndGet()));
                            });
                    })
                )
                .doOnNext(chunk -> responseAccumulator.append(extractContentFromEnvelope(chunk)))
                .doFinally(signalType -> {
                    if (pausedNode.get() == null) {
                        saveStepData(ctx, responseAccumulator.toString());
                    }
                    logger.info("stream.complete requestId={} conversationId={} stage=symphony signal={}",
                            ctx.getRequestId(),
                            ctx.getRequest() != null ? ctx.getRequest().getConversationId() : "",
                            signalType);
                });
        } catch (Exception e) {
            saveStepData(ctx, e.getMessage());
            return Flux.just(streamError(ctx, "symphony", "Error processing Symphony: " + e.getMessage(), 1));
        }
    }

    // ==================== FLOW PROCESSING ====================
    private String deferredResultKey(FlowJson flow) {
        if (flow.Result == null || (flow.SystemPrompt != null && !flow.SystemPrompt.isBlank())) {
            return null;
        }
        for (FlowItem item : flow.Flow) {
            if (flow.Result.equalsIgnoreCase(item.getKey())) {
                Knowledge knowledge = findFlowKnowledge(item.getName());
                if (knowledge != null && (knowledge.getType() == org.symphonykernel.QueryType.MCP
                    || knowledge.getType() == org.symphonykernel.QueryType.HUMANLOOP
                    || knowledge.getType() == org.symphonykernel.QueryType.AGENTIC)) {
                    return null;
                }
            }
        }
        return flow.Result;
    }

    private Flux<String> processFlowItemsByOrder(FlowJson parsed, ExecutionContext ctx, ConcurrentHashMap<String, JsonNode> resolvedValues) {
        return processFlowItemsByOrder(parsed, ctx, resolvedValues, null, new AtomicLong(0));
    }

    private Flux<String> processFlowItemsByOrder(FlowJson parsed, ExecutionContext ctx, ConcurrentHashMap<String, JsonNode> resolvedValues, String skipResultKey, AtomicLong sequence) {
        Map<Integer, List<FlowItem>> flowItemsByOrder = new TreeMap<>();
        for (FlowItem item : parsed.Flow) {
            if (skipResultKey != null && item.getKey() != null && item.getKey().equalsIgnoreCase(skipResultKey)) {
                logger.info("Deferring flow item '{}' to final response (matches Result field)", item.getKey());
                continue;
            }
            int order = item.getOrder() != null ? item.getOrder().intValue() : 0;
            flowItemsByOrder.computeIfAbsent(order, k -> new ArrayList<>()).add(item);
        }

        return Flux.fromIterable(flowItemsByOrder.entrySet())
            .concatMap(entry -> {
                Integer order = entry.getKey();
                List<FlowItem> items = entry.getValue();

                if (order == 0 || items.size() == 1 || items.stream().anyMatch(this::isHumanInputItem)) {
                    // SEQUENTIAL PROCESSING
                    return Flux.fromIterable(items)
                        .concatMap(item -> executeWithStatus(item, ctx, resolvedValues, sequence));
                } else {
                    // PARALLEL PROCESSING (for items within the same order group)
                    return Flux.fromIterable(items)
                        .flatMap(item -> executeWithStatus(item, ctx, resolvedValues, sequence), 8);
                }
            });
    }

    private boolean isHumanInputItem(FlowItem item) {
        Knowledge knowledge = findFlowKnowledge(item.getName());
        return knowledge != null && knowledge.getType() == org.symphonykernel.QueryType.HUMANLOOP;
    }

    private Flux<String> executeWithStatus(FlowItem item, ExecutionContext ctx, ConcurrentHashMap<String, JsonNode> resolvedValues, AtomicLong sequence) {
        String itemName = item.getKey() != null ? item.getKey() : "Unknown Item";

        return Flux.defer(() -> {
            // 1. Start with the status message
            return Flux.just(streamStatus(ctx, "flow_item", knowledgeBase.getKnowledgeDescriptions(itemName) != null ? knowledgeBase.getKnowledgeDescriptions(itemName) : itemName, sequence.incrementAndGet()))
                .concatWith(
                    // 2. Perform work and directly emit COMPLETED as the Mono's value
                    Mono.fromCallable(() -> {
                        logger.info("Actually starting work for: {}", itemName);
                        long startTime = System.currentTimeMillis();
                        ObjectNode awaitingNode = processFlowItem(item, ctx, resolvedValues);
                        if (awaitingNode != null) {
                            throw new WorkflowPausedException(awaitingNode);
                        }
                        long elapsedMs = System.currentTimeMillis() - startTime;
                        return streamEnvelope(ctx, "complete", "flow_item", itemName +" completed in " + elapsedMs + " ms", null, sequence.incrementAndGet(), elapsedMs);
                    })
                    .subscribeOn(Schedulers.boundedElastic()) // Offload blocking I/O
                )
                .doOnNext(msg -> logger.info("Flux emitting: {}", msg))
                .doOnComplete(() -> logger.info("Stream sequence finished for: {}", itemName))
                .onErrorResume(e -> {
                    if (e instanceof WorkflowPausedException || isHumanInputItem(item)) {
                        return Flux.error(e);
                    }
                    logger.error("Error in {}: {}", itemName, e.getMessage());
                    return Flux.just(streamError(ctx, "flow_item", "ERROR: " + itemName + " - " + e.getMessage(), sequence.incrementAndGet()));
                });
        });
    }

    private ObjectNode processFlowItem(FlowItem item, ExecutionContext ctx, ConcurrentHashMap<String, JsonNode> resolvedValues) {
        String itemKey = item.getKey() != null ? item.getKey().toLowerCase() : null;
        if (itemKey != null && resolvedValues.containsKey(itemKey)) {
            logger.info("Skipping already resolved step {}", item.getKey());
            return null;
        }
        if (shouldSkipItem(item, resolvedValues)) {
            return null;
        }
        
        Knowledge kb = findFlowKnowledge(item.getName());
        if (kb == null) {
            throw new IllegalStateException("Configured flow step is unavailable: " + item.getName());
        }
        logger.info("Executing Symphony: {} with Payload: {}", item.getName(), item.getPayload());
        
        JsonNode resolverPayload = resolvePayload(item, resolvedValues);
        boolean agentic = kb.getType() == org.symphonykernel.QueryType.AGENTIC;
        if (item.getPayload() == null && (agentic || kb.getType() == org.symphonykernel.QueryType.MCP
            || kb.getType() == org.symphonykernel.QueryType.HUMANLOOP)) {
            resolverPayload = agentic ? resolvedValues.get("input") : objectMapper.createObjectNode();
        }
        if (resolverPayload != null) {
            ExecutionContext itemContext = new ExecutionContext(ctx);
            itemContext.getResolvedValues().putAll(resolvedValues);
            JsonNode result = processPayload(item, itemContext, kb, resolverPayload);
            if (itemContext.getHttpHeaderProvider() != null) {
                ctx.setHttpHeaderProvider(itemContext.getHttpHeaderProvider());
            }
            ObjectNode awaitingNode = extractAwaitingInputNode(result);
            if (awaitingNode != null) {
                saveWorkflowCheckpoint(ctx, item, resolvedValues);
                return awaitingNode;
            }
            if (kb.getType() == org.symphonykernel.QueryType.HUMANLOOP) {
                throw new IllegalStateException("Could not save the pending approval");
            }
            addResultMap(resolvedValues, item, result);
            if (!agentic) {
                processPrompt(item.getKey().toLowerCase(), resolvedValues, item.SystemPrompt);
            }
        }
        return null;
    }

    private void saveWorkflowCheckpoint(ExecutionContext ctx, FlowItem waitingItem, Map<String, JsonNode> resolvedValues) {
        WorkflowCheckpoint checkpoint = new WorkflowCheckpoint();
        checkpoint.setRequestId(ctx.getRequestId());
        checkpoint.setKnowledgeName(ctx.getKnowledge() != null ? ctx.getKnowledge().getName() : null);
        checkpoint.setWaitingStepKey(waitingItem != null && waitingItem.getKey() != null ? waitingItem.getKey().toLowerCase() : null);
        checkpoint.setModelName(ctx.getModelName());
        checkpoint.setResolvedValues(new HashMap<>(resolvedValues));
        workflowCheckpointStore.save(checkpoint);
    }

    private ObjectNode extractAwaitingInputNode(JsonNode result) {
        if (result == null) {
            return null;
        }
        JsonNode node = result;
        if (result.isArray() && result.size() > 0) {
            node = result.get(0);
        }
        if (node != null && node.isObject() && AWAITING_INPUT_STATUS.equalsIgnoreCase(node.path("status").asText())) {
            return (ObjectNode) node.deepCopy();
        }
        return null;
    }

    private Flux<String> buildPauseStream(ExecutionContext ctx, ObjectNode awaitingNode, AtomicLong sequence) {
        String content = awaitingNode == null ? "" : awaitingNode.toString();
        return Flux.just(
                streamStatus(ctx, "human_loop", "Awaiting your input", sequence.incrementAndGet()),
                streamContent(ctx, "human_loop", content, sequence.incrementAndGet()),
                streamComplete(ctx, "human_loop", "Paused for user input", sequence.incrementAndGet()));
    }

    private boolean shouldSkipItem(FlowItem item, Map<String, JsonNode> resolvedValues) {
        if (item.getCondition() != null) {
            JsonNode conditionNode = resolvedValues.get(item.getCondition().toLowerCase());
            if (conditionNode != null && conditionNode.toString().toLowerCase().contains("false")) {
                logger.info("Skipping step {} as condition {} not met", item.getKey(), item.getCondition());
                return true;
            }
        }
        return false;
    }

    private JsonNode resolvePayload(FlowItem item, Map<String, JsonNode> resolvedValues) {
        if (item.getPayload() == null) {
            return null;
        }
        if (item.getPayload().contains(",")) {
            return resolveCommaPayload(item.getPayload(), resolvedValues);
        }
        return resolvedValues.get(item.getPayload().toLowerCase());
    }

    private JsonNode resolveCommaPayload(String payload, Map<String, JsonNode> resolvedValues) {
        String[] keys = payload.toLowerCase().split(",");
        ObjectNode combinedNode = objectMapper.createObjectNode();
        for (String key : keys) {
            key = key.trim();
            if (resolvedValues.containsKey(key)) {
                JsonNode value = resolvedValues.get(key);
                if (value.isObject()) {
                    combinedNode.setAll((ObjectNode) value);
                } else {
                    combinedNode.set(key, value);
                }
            }
        }
        return combinedNode;
    }

    private JsonNode processPayload(FlowItem item, ExecutionContext ctx, Knowledge kb, JsonNode resolverPayload) {
        String loopKey = item.getLoopKey();
        if (loopKey != null && !loopKey.isBlank()) {
            return processWithLoopKey(item, ctx, kb, resolverPayload, loopKey);
        }
        return processWithoutLoopKey(item, ctx, kb, resolverPayload);
    }

    private JsonNode processWithLoopKey(FlowItem item, ExecutionContext ctx, Knowledge kb, JsonNode resolverPayload, String loopKey) {
        if (resolverPayload.isArray()) {
            Map<String, JsonNode> resultPair = new HashMap<>();
            for (JsonNode idNode : resolverPayload) {
                JsonNode result = getResults(ctx, kb,item, idNode);
                if (result.isArray() && result.size() == 1) {
                    result = result.get(0);
                }
                String loopKeyValue = idNode.get(loopKey).asText();
                if (loopKeyValue != null && !loopKeyValue.isEmpty()) {
                    resultPair.put(loopKeyValue, result);
                } else {
                    logger.error("Error Unhandled: loopKeyValue is empty for result {} idnode {}", result, idNode);
                }
            }
            return objectMapper.valueToTree(resultPair);
        }
        return getResults(ctx, kb,item, resolverPayload);
    }

    private JsonNode processWithoutLoopKey(FlowItem item, ExecutionContext ctx, Knowledge kb, JsonNode resolverPayload) {
        if (resolverPayload.isArray() && !item.isArray()) {
            ArrayNode resultArray = objectMapper.createArrayNode();
            for (JsonNode idNode : resolverPayload) {
                JsonNode result = getResults(ctx, kb, item,idNode);
                if (result.isArray() && result.size() == 1) {
                    resultArray.add(result.get(0));
                } else {
                    resultArray.add(result);
                }
            }
            return resultArray;
        }
        return getResults(ctx, kb, item,resolverPayload);
    }

    // ==================== PROMPT HANDLING ====================
    private void processPrompt(String key, ConcurrentHashMap<String, JsonNode> resolvedValues, String prompt) {
        if (prompt != null && !prompt.isEmpty()) {
            String systemPrompt = templateResolver.resolvePlaceholders(prompt, resolvedValues);
            String result = azureOpenAIHelper.evaluatePrompt(systemPrompt);
            JsonNode resultNode = parseJson(result);
            resolvedValues.replace(key, resultNode);
        }
    }

    private void processFinalResponse(FlowJson parsed, ExecutionContext ctx, Knowledge _symphony, Map<String, JsonNode> resolvedValues, ArrayNode jsonArray) {
        if (parsed.SystemPrompt != null && !parsed.SystemPrompt.isEmpty()) {
            logger.info("Processing final response");
            String systemPrompt = templateResolver.resolvePlaceholders(parsed.SystemPrompt, resolvedValues);
            String userPrompt = parsed.UserPrompt;
            if (parsed.AdaptiveCardPrompt != null && !parsed.AdaptiveCardPrompt.trim().isEmpty()) {
                userPrompt = parsed.AdaptiveCardPrompt;
            } else if (userPrompt == null) {
                userPrompt = ctx.getUsersQuery();
            } else if (!userPrompt.trim().isEmpty() && TemplateResolver.hasPlaceholders(parsed.UserPrompt)) {
                userPrompt = templateResolver.resolvePlaceholders(parsed.UserPrompt, resolvedValues);
            }
            String result = null;
            if ((systemPrompt.indexOf(JsonTransformer.JSON) >= 0 || systemPrompt.indexOf(TemplateResolver.NO_DATA_FOUND) < 0) &&
                (userPrompt.indexOf(JsonTransformer.JSON) >= 0 || userPrompt.indexOf(TemplateResolver.NO_DATA_FOUND) < 0)) {
                if (parsed.AdaptiveCardPrompt == null || parsed.AdaptiveCardPrompt.isBlank()) {
                    systemPrompt = AnswerFormat.withMarkdownDefault(systemPrompt);
                }
                if (_symphony.getTools() != null && _symphony.getTools().length() > 0) {
                    result = azureOpenAIHelper.execute(new LLMRequest(systemPrompt, userPrompt, loadTools(_symphony.getTools()), ctx.getModelName(),true));
                } else {
                    result = azureOpenAIHelper.execute(new LLMRequest(systemPrompt, userPrompt, null, ctx.getModelName(),true));
                }
            } else {
                result = "Unable to process request, data not availabe";
                logger.warn("Missing Data, Avoid LLM Call, systemPrompt {} userPrompt {}", systemPrompt, userPrompt);
            }
            JsonNode resultNode = parseJson(result);
            jsonArray.add(resultNode);
        } else if (parsed.Result != null && !parsed.Result.isEmpty()) {
            JsonNode resultNode = resolvedValues.getOrDefault(parsed.Result.toLowerCase(), objectMapper.nullNode());
            jsonArray.add(resultNode);
        } else {
            ObjectNode objectNode = objectMapper.createObjectNode();
            for (Map.Entry<String, JsonNode> entry : resolvedValues.entrySet()) {
                objectNode.set(entry.getKey(), entry.getValue());
            }
            jsonArray.add(objectNode);
        }
    }
    private Flux<String> processFinalResponseAsStream(FlowJson parsed, ExecutionContext ctx, Knowledge _symphony, ConcurrentHashMap<String, JsonNode> resolvedValues, AtomicLong sequence) {
        if (parsed.SystemPrompt != null && !parsed.SystemPrompt.isEmpty()) {
            logger.info("Processing final response");
            String systemPrompt = templateResolver.resolvePlaceholders(parsed.SystemPrompt, resolvedValues);
            String userPrompt = parsed.UserPrompt;
            if (parsed.AdaptiveCardPrompt != null && !parsed.AdaptiveCardPrompt.trim().isEmpty()) {
                userPrompt = parsed.AdaptiveCardPrompt;
            } else if (userPrompt == null) {
                userPrompt = ctx.getUsersQuery();
            } else if (!userPrompt.trim().isEmpty() && TemplateResolver.hasPlaceholders(parsed.UserPrompt)) {
                userPrompt = templateResolver.resolvePlaceholders(parsed.UserPrompt, resolvedValues);
            }
           
            if ((systemPrompt.indexOf(JsonTransformer.JSON) >= 0 || systemPrompt.indexOf(TemplateResolver.NO_DATA_FOUND) < 0) &&
                (userPrompt.indexOf(JsonTransformer.JSON) >= 0 || userPrompt.indexOf(TemplateResolver.NO_DATA_FOUND) < 0)) {
                if (parsed.AdaptiveCardPrompt == null || parsed.AdaptiveCardPrompt.isBlank()) {
                    systemPrompt = AnswerFormat.withMarkdownDefault(systemPrompt);
                }
                Flux<String> generatingMsg = Flux.just(streamStatus(ctx, "final_response", "Generating output...", sequence.incrementAndGet()));
                if (_symphony.getTools() != null && _symphony.getTools().length() > 0) {
                    return generatingMsg.concatWith(
                        azureOpenAIHelper.streamExecute(new LLMRequest(systemPrompt, userPrompt, loadTools(_symphony.getTools()), ctx.getModelName(),true))
                                .map(chunk -> streamContent(ctx, "final_response", chunk, sequence.incrementAndGet()))
                    );
                } else {
                    return generatingMsg.concatWith(
                        azureOpenAIHelper.streamExecute(new LLMRequest(systemPrompt, userPrompt, null, ctx.getModelName(),true))
                                .map(chunk -> streamContent(ctx, "final_response", chunk, sequence.incrementAndGet()))
                    );
                }
            } else {
                 String result = "Unable to process request, data not availabe";
                logger.warn("Missing Data, Avoid LLM Call, systemPrompt {} userPrompt {}", systemPrompt, userPrompt);
                return Flux.just(streamError(ctx, "final_response", result, sequence.incrementAndGet()));
            }
        } else if (parsed.Result != null && !parsed.Result.isEmpty()) {
            JsonNode resolved = resolvedValues.get(parsed.Result.toLowerCase());
            if (resolved != null || deferredResultKey(parsed) == null) {
                JsonNode result = resolved == null ? objectMapper.nullNode() : resolved;
                return Flux.just(streamContent(ctx, "final_response", result.toString(), sequence.incrementAndGet()));
            }
            // Find the deferred flow item matching Result and stream its execution
            FlowItem resultItem = null;
            for (FlowItem fi : parsed.Flow) {
                if (fi.getKey() != null && fi.getKey().equalsIgnoreCase(parsed.Result)) {
                    resultItem = fi;
                    break;
                }
            }
            if (resultItem != null) {
                Knowledge kb = findFlowKnowledge(resultItem.getName());
                if (kb != null) {
                    JsonNode resolverPayload = resolvePayload(resultItem, resolvedValues);
                    if (resolverPayload != null) {
                        return Flux.just(streamStatus(ctx, "final_response", "Generating output...", sequence.incrementAndGet()))
                            .concatWith(getResultsStream(ctx, kb, resultItem, resolverPayload)
                                .map(chunk -> {
                                    if (isStreamEnvelope(chunk)) {
                                        return chunk;
                                    }
                                    String trimmed = chunk == null ? "" : chunk.trim();
                                    if ("Generating output:".equalsIgnoreCase(trimmed)) {
                                        return streamStatus(ctx, "final_response", "Generating output...", sequence.incrementAndGet());
                                    }
                                    if ("Gathering information...".equalsIgnoreCase(trimmed)) {
                                        return streamStatus(ctx, "final_response", "Gathering information...", sequence.incrementAndGet());
                                    }
                                    return streamContent(ctx, "final_response", chunk, sequence.incrementAndGet());
                                }));
                    }
                }
                // Fallback: execute blocking if payload/kb is null
                final FlowItem deferredItem = resultItem;
                return Flux.just(streamStatus(ctx, "final_response", "Generating output...", sequence.incrementAndGet()))
                    .concatWith(Mono.fromCallable(() -> {
                        processFlowItem(deferredItem, ctx, resolvedValues);
                        JsonNode resultNode = resolvedValues.getOrDefault(parsed.Result.toLowerCase(), objectMapper.nullNode());
                        return streamContent(ctx, "final_response", resultNode.toString(), sequence.incrementAndGet());
                    }).subscribeOn(Schedulers.boundedElastic()).flux());
            }
            // Result key doesn't match any flow item return already-resolved value
            JsonNode resultNode = resolvedValues.getOrDefault(parsed.Result.toLowerCase(), objectMapper.nullNode());
            return Flux.just(streamContent(ctx, "final_response", resultNode.toString(), sequence.incrementAndGet()));
        } else {
            ObjectNode objectNode = objectMapper.createObjectNode();
            for (Map.Entry<String, JsonNode> entry : resolvedValues.entrySet()) {
                objectNode.set(entry.getKey(), entry.getValue());
            }
            
            return Flux.just(streamContent(ctx, "final_response", objectNode.toString(), sequence.incrementAndGet()));
        }
    }
    
    // ==================== RESULT HANDLING ====================
    private void addResultMap(ConcurrentHashMap<String, JsonNode> resolvedValues, FlowItem item, JsonNode resultNode) {
        if(TemplateResolver.isJsonNodeNullorEmpty(resultNode) )
        {           
            if(item.isRequired())
            {                    
                logger.error("No data found for step: {}", item.getKey());
                throw new RuntimeException("No data found for step: " + item.getKey());
            }
            else
            {
                resultNode= objectMapper.createObjectNode();
                ((ObjectNode) resultNode).put(item.getKey(), "No data found" );
                logger.warn("No data found for step: {}", item.getKey());
            }          
        }        
        else if(item.getJsonPath()!=null&&!item.getJsonPath().isEmpty())
        {
            logger.info("Evaluating expression {} on {} " , item.getJsonPath(),resultNode);
            try {
            resultNode = objectMapper.readTree(JsonPath.read(resultNode.toString(), item.getJsonPath()).toString());            
            logger.info("Expression result : {} " ,resultNode);
            } catch (Exception e) {
            	logger.error("Error evaluating {}",e.getMessage());
               }
        }
        resolvedValues.put(item.getKey().toLowerCase(), resultNode);
    }
    private JsonNode getResult(Knowledge kb, ExecutionContext newCtx) {
       
        IStep step = knowledgeExecuterFactory.getExecuter(kb);
        if (step == null) {
            logger.error("No executer found for knowledge type: {}", kb.getType());
            throw new RuntimeException("No executer found for knowledge type: " + kb.getType());
        }
        JsonNode result = step.executeQueryByName(newCtx);       
        return result;
    }   

    /**
     * Helper method to handle JsonProcessingException and add error to response array.
     */
    private void handleJsonProcessingException(JsonProcessingException e, ArrayNode jsonArray) {
        ObjectNode err = objectMapper.createObjectNode();
        err.put("errors", e.getMessage());
        jsonArray.add(err);
    }
    
    /**
     * Loads Spring bean tools based on comma-separated tool names.
     * <p>
     * This method splits the input string by comma, trims each tool name,
     * and attempts to load the corresponding Spring bean from the application context.
     * </p>
     *
     * @param toolsNames comma-separated string of bean names to load
     * @return an array of loaded tool objects, or empty array if toolsNames is null/empty
     * @throws org.springframework.beans.BeansException if a bean cannot be found
     */
    private Object[] loadTools(String toolsNames) {
        if (toolsNames == null || toolsNames.isBlank()) {
            logger.warn("No tools specified to load");
            return new Object[0];
        }
        
        String[] toolNameArray = toolsNames.split(",");
        List<Object> tools = new ArrayList<>();
        
        for (String toolName : toolNameArray) {
            String trimmedName = toolName.trim();
            if (!trimmedName.isEmpty()) {
                try {
                    
                    Object tool =  pluginLoader.createObject(trimmedName);
                    tools.add(tool);
                    logger.info("Successfully loaded tool: {}", trimmedName);
                } catch (Exception e) {
                    logger.error("Failed to load tool: {}. Error: {}", trimmedName, e.getMessage());
                    throw new RuntimeException("Failed to load tool: " + trimmedName, e);
                }
            }
        }
        
        return tools.toArray();
    }
    
    // ==================== FLOW PROCESSING ====================
    private JsonNode getResults(ExecutionContext ctx, Knowledge kb,FlowItem item, JsonNode idNode) {
        long startTime = System.currentTimeMillis();
        JsonNode result;
        ExecutionContext newCtx = new ExecutionContext(ctx);
        newCtx.setCurrentFlowItem(item);
        newCtx.setKnowledge(kb);
        newCtx.setVariables(idNode);
        newCtx.setConvert(true);
        result = getResult(kb, newCtx);
        // Propagate header provider back so auth tokens are available to subsequent steps
        if (newCtx.getHttpHeaderProvider() != null) {
            ctx.setHttpHeaderProvider(newCtx.getHttpHeaderProvider());
        }
        long endTime = System.currentTimeMillis();
        logger.info("Processing time for {} = {} ms", kb.getName(), (endTime - startTime));
        return result;
    }
     public Flux<String> getResultsStream(ExecutionContext ctx, Knowledge kb,FlowItem item, JsonNode idNode){

        ExecutionContext newCtx = new ExecutionContext(ctx);
        newCtx.setCurrentFlowItem(item);
        newCtx.setName(kb.getName());
        newCtx.setVariables(idNode);
        newCtx.setConvert(true);
        IStep step = knowledgeExecuterFactory.getExecuter(kb);
        if (step == null) {
            logger.error("No executer found for knowledge type: {}", kb.getType());
            throw new RuntimeException("No executer found for knowledge type: " + kb.getType());
        }
        return step.streamQueryByName(newCtx);  
       
     }
    
}
