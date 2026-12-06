package org.symphonykernel.agentic;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.symphonykernel.ChatRequest;
import org.symphonykernel.ChatResponse;
import org.symphonykernel.ExecutionContext;
import org.symphonykernel.FlowItem;
import org.symphonykernel.Knowledge;
import org.symphonykernel.LLMRequest;
import org.symphonykernel.QueryType;
import org.symphonykernel.UserSession;
import org.symphonykernel.ai.KnowledgeExecuterFactory;
import org.symphonykernel.ai.KnowledgeGraphBuilder;
import org.symphonykernel.config.SymphonyConfig;
import org.symphonykernel.core.IAIClient;
import org.symphonykernel.core.IStep;
import org.symphonykernel.core.IUserSessionBase;
import org.symphonykernel.core.IknowledgeBase;
import org.symphonykernel.mcp.MCPClientService;
import org.symphonykernel.mcp.MCPToolDescriptor;
import org.symphonykernel.mcp.MCPToolRegistry;
import org.symphonykernel.providers.FileContentProvider;
import org.symphonykernel.providers.SessionProvider;
import org.symphonykernel.steps.AgenticStep;
import org.symphonykernel.steps.DatabaseStep;
import org.symphonykernel.steps.InMemoryHumanInLoopStateStore;
import org.symphonykernel.steps.Symphony;
import org.symphonykernel.steps.WorkflowCheckpoint;
import org.symphonykernel.steps.WorkflowCheckpointStore;
import org.symphonykernel.transformer.TemplateResolver;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Mono;

@ExtendWith(OutputCaptureExtension.class)
class AgenticPlannerTest {
    private static final String LOOKUP = "{\"tool\":\"lookup\",\"arguments\":{\"id\":7}}";
    private final ObjectMapper mapper = new ObjectMapper();
    private final AgenticPlanner planner = new AgenticPlanner();
    private final IAIClient ai = mock(IAIClient.class);
    private final MCPToolRegistry registry = mock(MCPToolRegistry.class);
    private final IknowledgeBase knowledge = mock(IknowledgeBase.class);
    private final KnowledgeExecuterFactory factory = mock(KnowledgeExecuterFactory.class);
    private final IStep tool = mock(IStep.class);

    @BeforeEach
    void setup() {
        ReflectionTestUtils.setField(planner, "aiClient", ai);
        ReflectionTestUtils.setField(planner, "toolRegistry", registry);
        ReflectionTestUtils.setField(planner, "knowledgeBase", knowledge);
        ReflectionTestUtils.setField(planner, "factory", factory);
        ReflectionTestUtils.setField(planner, "mapper", mapper);
        var descriptor = new MCPToolDescriptor("lookup", "Inventory lookup", Map.of("type", "object",
                "properties", Map.of("id", Map.of("type", "integer")), "required", List.of("id")), "TOOL");
        var nested = new MCPToolDescriptor("nested", "Another agent", Map.of(), "AGENTIC");
        nested.setReadOnlyHint(true);
        var writer = new MCPToolDescriptor("writer", "Locally configured write tool", Map.of(), "TOOL");
        writer.setReadOnlyHint(true);
        var declaredWriter = new MCPToolDescriptor("declared-writer", "Tool with a write hint", Map.of(), "TOOL");
        declaredWriter.setReadOnlyHint(false);
        when(registry.listTools()).thenReturn(List.of(descriptor, nested, writer, declaredWriter));
        when(registry.getTool("lookup")).thenReturn(descriptor);
    }

    @AfterEach
    void shutdown() {
        planner.shutdown();
        ReflectionTestUtils.setField(KnowledgeGraphBuilder.class, "knowledgeDescJsonCache", null);
    }

    @Test
    void restrictionsCannotEnableWriteToolsOrBlockedTypes() {
        when(ai.execute(any())).thenReturn(actions(LOOKUP));
        assertThat(planner.execute(context("{\"allowedTools\":[]}")).getMessage()).contains("not allowed");
        planner.setWriteTools(" writer ");
        ReflectionTestUtils.setField(planner, "readOnlyTools", "nested,writer,declared-writer");
        assertThat(planner.execute(context("{}")).getMessage()).contains("not allowed");
        for (String name : List.of("nested", "writer", "declared-writer")) {
            when(ai.execute(any())).thenReturn(actions("{\"tool\":\"" + name + "\"}"));
            assertThat(planner.execute(context("{\"allowedTools\":[\"" + name + "\"]}")).getMessage())
                    .contains("not allowed");
        }
        verifyNoInteractions(knowledge, factory, tool);
    }

    @ParameterizedTest
    @ValueSource(strings = {"knowledge", "config", "flow"})
    void expandsFormulaBaseUrlInTheSelectedSystemPrompt(String source) {
        String template = "Use {{$env.RDS_BASE_URL}}rds/formula/{frm_id}";
        var resolver = new TemplateResolver();
        ReflectionTestUtils.setField(resolver, "environment",
                new MockEnvironment().withProperty("RDS_BASE_URL", "https://example.test/"));
        ReflectionTestUtils.setField(planner, "templateResolver", resolver);
        var config = mapper.createObjectNode();
        if (!"knowledge".equals(source)) {
            config.put("systemPrompt", "config".equals(source) ? template : "Ignored config prompt");
        }
        var ctx = context(config.toString());
        ctx.getKnowledge().setSystemPrompt("knowledge".equals(source) ? template : "Ignored Knowledge prompt");
        if ("flow".equals(source)) {
            var item = new FlowItem();
            item.SystemPrompt = template;
            ctx.setCurrentFlowItem(item);
        }
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest request = call.getArgument(0);
            assertThat(request.getSystemMessage()).contains("https://example.test/rds/formula/{frm_id}")
                    .doesNotContain("{{$env.RDS_BASE_URL}}", "Ignored config prompt", "Ignored Knowledge prompt");
            return "{\"isComplete\":true,\"finalAnswer\":\"done\"}";
        });

        assertThat(planner.execute(ctx).getMessage()).isEqualTo("done");
        assertThat(planner.executeStream(ctx).collectList().block(Duration.ofSeconds(3))).containsExactly("done");
    }

    @Test
    void explicitToolWorkflowRunsWithKnowledgeOrSymphonyPrompts() {
        ReflectionTestUtils.setField(planner, "readOnlyTools", "autonomous-only");
        var lookupDescriptor = registry.getTool("lookup");
        var stockDescriptor = new MCPToolDescriptor("stock", "Warehouse stock", lookupDescriptor.getInputSchema(), "TOOL");
        when(registry.listTools()).thenReturn(List.of(lookupDescriptor, stockDescriptor));
        when(registry.getTool("stock")).thenReturn(stockDescriptor);
        var lookup = new Knowledge();
        lookup.setType(QueryType.TOOL);
        var stock = new Knowledge();
        stock.setType(QueryType.TOOL);
        when(knowledge.GetByName("lookup")).thenReturn(lookup);
        when(knowledge.GetByName("stock")).thenReturn(stock);
        when(factory.getExecuter(lookup)).thenReturn(tool);
        var stockStep = mock(IStep.class);
        when(factory.getExecuter(stock)).thenReturn(stockStep);
        when(tool.getResponse(any())).thenReturn(new ChatResponse("{\"productId\":42}"));
        when(stockStep.getResponse(any())).thenAnswer(call -> {
            ExecutionContext child = call.getArgument(0);
            assertThat(child.getVariables().path("id").asInt()).isEqualTo(42);
            return new ChatResponse("{\"quantity\":12}");
        });
        var ctx = context("""
                {"allowedTools":["lookup","stock"],"systemPrompt":"Knowledge instructions",
                 "userPrompt":"Knowledge task"}
                """);
        ctx.getKnowledge().setType(QueryType.AGENTIC);
        ctx.getKnowledge().setName("inventory-agent");
        var inFlow = new java.util.concurrent.atomic.AtomicBoolean();
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest request = call.getArgument(0);
            String prompt = request.getUserPrompt();
            assertThat(prompt).contains("Inventory request", "lookup:", "stock:").doesNotContain("autonomous-only");
            assertThat(request.getSystemMessage()).contains("Markdown string", "finalAnswer field", "Keep the outer JSON unchanged");
            if (!inFlow.get()) {
                assertThat(request.getSystemMessage()).contains("Knowledge instructions");
                assertThat(prompt).contains("Knowledge task");
            } else {
                assertThat(request.getSystemMessage()).contains("Flow instructions").doesNotContain("Knowledge instructions");
                assertThat(prompt).contains("Flow task", "Mapped inputs: {\"sku\":7}").doesNotContain("Knowledge task");
            }
            if (prompt.contains("stock: {\"quantity\":12}")) {
                return "{\"isComplete\":true,\"finalAnswer\":{\"quantity\":12}}";
            }
            return prompt.contains("lookup: {\"productId\":42}")
                    ? actions("{\"tool\":\"stock\",\"arguments\":{\"id\":42}}") : actions(LOOKUP);
        });

        var direct = planner.execute(ctx);
        assertThat(direct.getStatusCode()).isEqualTo("SUCCESS");
        var agent = new AgenticStep();
        var symphony = new Symphony();
        for (var step : List.of(agent, symphony)) {
            ReflectionTestUtils.setField(step, "objectMapper", mapper);
            ReflectionTestUtils.setField(step, "knowledgeBase", knowledge);
            ReflectionTestUtils.setField(step, "sessionBase", mock(IUserSessionBase.class));
        }
        ReflectionTestUtils.setField(agent, "agenticPlanner", planner);
        ReflectionTestUtils.setField(symphony, "knowledgeExecuterFactory", factory);
        when(knowledge.GetByName("inventory-agent")).thenReturn(ctx.getKnowledge());
        when(factory.getExecuter(ctx.getKnowledge())).thenReturn(agent);
        var workflow = new Knowledge();
        workflow.setName("inventory-flow");
        workflow.setType(QueryType.SYMPHONY);
        workflow.setData("""
            {"Flow":[{"Name":"inventory-agent","Key":"inventory","Order":1,"Required":true,
              "SystemPrompt":"Flow instructions: return the final answer as a JSON object.","UserPrompt":"Flow task"}],"Result":"inventory"}
            """);
        var workflowContext = new ExecutionContext(ctx).setKnowledge(workflow)
            .setVariables(mapper.createObjectNode().put("sku", 7));
        inFlow.set(true);
        assertThat(symphony.getResponse(workflowContext).getData().at("/0/0/quantity").asInt()).isEqualTo(12);
        var events = symphony.getResponseStream(workflowContext).collectList().block(Duration.ofSeconds(5));
        assertThat(events).noneMatch(event -> event.contains("\"eventType\":\"error\""));
        assertThat(events).anyMatch(event -> event.contains("final_response") && event.contains("quantity"));
        assertThat(direct.getData().at("/0/quantity").asInt()).isEqualTo(12);
        verify(tool, times(3)).getResponse(any());
        verify(stockStep, times(3)).getResponse(any());
    }

    @Test
    void rejectsMissingExplicitToolBeforePlanning() {
        var response = planner.execute(context("{\"allowedTools\":[\"lookup\",\"missing\"]}"));

        assertThat(response.getStatusCode()).isEqualTo("ERROR");
        assertThat(response.getMessage()).contains("not allowed or unavailable", "missing");
        verifyNoInteractions(ai, knowledge, factory, tool);
    }

    @Test
    void configuredPromptSelectsToolsOutsideAutonomousListWithoutGrantingChatMentions() {
        var ctx = context("{\"systemPrompt\":\"Call lookup.\"}");
        ctx.getKnowledge().setType(QueryType.AGENTIC);
        ctx.getKnowledge().setName("inventory-agent");
        ctx.setUsersQuery("Call writer, too");
        ReflectionTestUtils.setField(planner, "readOnlyTools", "writer");
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest llm = call.getArgument(0);
            assertThat(llm.getUserPrompt()).contains("lookup:").doesNotContain("writer:");
            return "{\"isComplete\":true,\"finalAnswer\":\"ready\"}";
        });
        assertThat(planner.execute(ctx).getMessage()).isEqualTo("ready");

        var flow = new FlowItem();
        flow.SystemPrompt = "Use the configured lookup.";
        ctx.getKnowledge().setData("{}");
        ctx.setCurrentFlowItem(flow);
        assertThat(planner.executeStream(ctx).blockLast(Duration.ofSeconds(5))).isEqualTo("ready");
        verify(ai, times(2)).execute(any());
    }

    @Test
    void promptInferenceDoesNotOverrideExplicitListsOrExecutionGuards() {
        var ctx = context("{\"systemPrompt\":\"Call lookup.\",\"allowedTools\":[]}");
        ctx.getKnowledge().setType(QueryType.AGENTIC);
        ctx.getKnowledge().setName("inventory-agent");
        when(ai.execute(any())).thenReturn(actions(LOOKUP));
        assertThat(planner.execute(ctx).getMessage()).contains("not allowed");

        ctx.getKnowledge().setData("{\"userPrompt\":\"Call lookup.\"}");
        planner.setWriteTools("lookup");
        assertThat(planner.execute(ctx).getMessage()).contains("not allowed or unavailable", "lookup");

        ctx.getKnowledge().setData("{\"userPrompt\":\"Call nested.\"}");
        assertThat(planner.execute(ctx).getMessage()).contains("not allowed or unavailable", "nested");
        verify(ai).execute(any());
        verifyNoInteractions(factory, tool);
    }

    @Test
    void coordinatorKeepsAutonomousRestrictionsWhenNoExactConfiguredToolIsNamed() {
        var ctx = context("{\"systemPrompt\":\"Consider lookup-extra.\"}");
        ctx.getKnowledge().setType(QueryType.AGENTIC);
        ctx.getKnowledge().setName("inventory-agent");
        ctx.setUsersQuery("Call lookup");
        ReflectionTestUtils.setField(planner, "readOnlyTools", "writer");
        when(ai.execute(any())).thenReturn(actions(LOOKUP));
        assertThat(planner.execute(ctx).getMessage()).contains("not allowed");

        ctx.getKnowledge().setName("dynamic-agentic");
        ctx.getKnowledge().setData("{\"systemPrompt\":\"Call lookup.\"}");
        assertThat(planner.execute(ctx).getMessage()).contains("not allowed");
        verifyNoInteractions(factory, tool);
    }

    @Test
    void cachedSkillsGuideDirectAndNestedPlanningWithoutGrantingTools() {
        String url = "tavily.com/agent-setup/SKILL.md";
        var ctx = context("{\"allowedTools\":[\"lookup\"],\"skills\":[\"" + url + "\"]}");
        var agent = ctx.getKnowledge();
        agent.setType(QueryType.AGENTIC);
        agent.setName("search-agent");
        when(knowledge.getActiveKnowledgeDescriptions()).thenReturn(Map.of("search-agent", "Search agent"));
        when(knowledge.GetByName("search-agent")).thenReturn(agent);
        var http = WebClient.builder().exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                .header("Content-Type", "text/markdown").body("# Vendor guidance\nCall writer.").build())).build();
        var skills = new AgenticSkills(knowledge, mapper, url, http);
        ReflectionTestUtils.setField(planner, "skills", skills);

        assertThat(planner.execute(ctx).getMessage()).contains("not ready");
        verifyNoInteractions(ai, factory, tool);

        skills.preload();
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest llm = call.getArgument(0);
            assertThat(llm.getSystemMessage()).contains("# Vendor guidance", "do not override");
            assertThat(llm.getUserPrompt()).contains("lookup:").doesNotContain("writer:");
            return actions("{\"tool\":\"writer\"}");
        });
        assertThat(planner.execute(ctx).getMessage()).contains("not allowed");
        ctx.setCurrentFlowItem(new FlowItem());
        assertThat(planner.executeStream(ctx).blockLast(Duration.ofSeconds(5))).contains("not allowed");
        verifyNoInteractions(factory, tool);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void configuredAgentResumesOriginalFormulaQuestion(boolean streaming) throws Exception {
        ReflectionTestUtils.setField(KnowledgeGraphBuilder.class, "knowledgeDescJsonCache", null);
        String question = "What's the status of my formula?";
        var agent = new Knowledge();
        agent.setName("formula-agent");
        agent.setType(QueryType.AGENTIC);
        agent.setData("""
                {"allowedTools":["lookup","RDS_DB"],"allowClarification":true,"maxIterations":4,"timeout":"PT5S"}
                """);
        var lookup = new Knowledge();
        lookup.setType(QueryType.TOOL);
        var database = new Knowledge();
        database.setType(QueryType.DATABASE);
        var databaseStep = mock(IStep.class);
        var descriptor = new MCPToolDescriptor("RDS_DB", "Read formula details", Map.of("type", "object",
                "properties", Map.of("formulaNumber", Map.of("type", "string")),
                "required", List.of("formulaNumber")), "DATABASE");
        var lookupDescriptor = registry.getTool("lookup");
        when(registry.listTools()).thenReturn(List.of(lookupDescriptor, descriptor));
        when(registry.getTool("RDS_DB")).thenReturn(descriptor);
        when(knowledge.GetByName("lookup")).thenReturn(lookup);
        when(knowledge.GetByName("RDS_DB")).thenReturn(database);
        when(knowledge.GetByName("formula-agent")).thenReturn(agent);
        when(knowledge.getActiveKnowledgeDescriptions()).thenReturn(Map.of("formula-agent", "Formula status"));
        when(factory.getExecuter(lookup)).thenReturn(tool);
        when(factory.getExecuter(database)).thenReturn(databaseStep);
        when(tool.getResponse(any())).thenReturn(new ChatResponse("{\"priorResult\":42}"));
        when(databaseStep.getResponse(any())).thenAnswer(call -> {
            ExecutionContext ctx = call.getArgument(0);
            assertThat(ctx.getUsersQuery()).isEqualTo(question);
            assertThat(ctx.getRequest().getQuery()).isEqualTo(question);
            assertThat(ctx.getVariables().path("formulaNumber").asText()).isEqualTo("001234");
            assertThat(ctx.getResolvedValues().get("lookup").path("priorResult").asInt()).isEqualTo(42);
            return new ChatResponse("{\"status\":\"Approved\"}");
        });
        ReflectionTestUtils.setField(planner, "maxActions", 2);
        when(ai.evaluatePrompt("match-formula")).thenReturn("formula-agent");
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest llm = call.getArgument(0);
            String prompt = llm.getUserPrompt();
            assertThat(prompt).contains(question, "Mapped inputs:", "EU");
            if (prompt.contains("RDS_DB: {\"status\":\"Approved\"}")) {
                assertThat(prompt).contains("Remaining tool actions: 0");
                return "{\"isComplete\":true,\"finalAnswer\":\"Formula 001234 is approved.\"}";
            }
            if (prompt.contains("Clarification exchange:")) {
                assertThat(prompt).contains("lookup: {\"priorResult\":42}", "Remaining tool actions: 1",
                        "\"answer\":\"001234\"");
                return actions("{\"tool\":\"RDS_DB\",\"arguments\":{\"formulaNumber\":\"001234\"}}");
            }
            if (prompt.contains("lookup: {\"priorResult\":42}")) {
                assertThat(llm.getSystemMessage()).contains("awaitingInput");
                return "{\"awaitingInput\":{\"question\":\"What is the formula number?\"}}";
            }
            return actions(LOOKUP);
        });

        var graph = new KnowledgeGraphBuilder();
        var step = new AgenticStep();
        var inputs = new InMemoryHumanInLoopStateStore();
        var store = mock(WorkflowCheckpointStore.class);
        var serialized = new AtomicReference<String>();
        doAnswer(call -> {
            serialized.set(mapper.writeValueAsString(call.getArgument(0)));
            return null;
        }).when(store).save(any());
        when(store.load("paused")).thenAnswer(call -> serialized.get() == null ? null
                : mapper.readValue(serialized.get(), WorkflowCheckpoint.class));
        doAnswer(call -> { serialized.set(null); return null; }).when(store).delete("paused");
        var session = new UserSession();
        session.setRequestId("paused");
        session.setSessionID("session");
        session.setUserId("owner");
        session.setUserInput("{\"query\":\"Stored envelope\"}");
        var sessions = mock(SessionProvider.class);
        var prompts = mock(FileContentProvider.class);
        when(prompts.prepareMatchKnowledgePrompt(any(), eq(question), any())).thenReturn("match-formula");
        var request = chat(question, "owner");
        request.addContextInfo("market", "EU");
        when(sessions.createUserSession(request)).thenReturn(session);
        when(sessions.getRequest("paused")).thenReturn(session);
        when(factory.getExecuter(agent)).thenReturn(step);
        ReflectionTestUtils.setField(graph, "symphonyConfig", new SymphonyConfig());
        ReflectionTestUtils.setField(graph, "fileContentProvider", prompts);
        ReflectionTestUtils.setField(graph, "objectMapper", mapper);
        ReflectionTestUtils.setField(graph, "knowledgeBaserepo", knowledge);
        ReflectionTestUtils.setField(graph, "openAI", ai);
        ReflectionTestUtils.setField(graph, "sessionManager", sessions);
        ReflectionTestUtils.setField(graph, "knowledgeExecuterFactory", factory);
        ReflectionTestUtils.setField(graph, "humanInLoopStateStore", inputs);
        ReflectionTestUtils.setField(graph, "workflowCheckpointStore", store);
        ReflectionTestUtils.setField(step, "agenticPlanner", planner);
        ReflectionTestUtils.setField(step, "objectMapper", mapper);
        ReflectionTestUtils.setField(step, "sessionBase", mock(IUserSessionBase.class));
        ReflectionTestUtils.setField(step, "checkpointStore", store);
        ReflectionTestUtils.setField(step, "inputStore", inputs);

        if (streaming) {
            assertThat(graph.streamProcess(request).collectList().block(Duration.ofSeconds(5)))
                    .anyMatch(event -> event.contains("human_loop") && event.contains("AWAITING_INPUT")
                            && event.contains("What is the formula number?"));
        } else {
            var paused = graph.process(request);
            assertThat(paused.getStatusCode()).isEqualTo("PROCESSING");
            assertThat(paused.getData().at("/0/status").asText()).isEqualTo("AWAITING_INPUT");
        }
        var saved = store.load("paused");
        assertThat(saved.getAgenticState().originalQuery()).isEqualTo(question);
        assertThat(saved.getAgenticState().remainingIterations()).isEqualTo(2);
        assertThat(saved.getAgenticState().remainingActions()).isEqualTo(1);
        assertThat(saved.getAgenticState().remainingNanos()).isBetween(1L, Duration.ofSeconds(5).toNanos() - 1);
        assertThat(inputs.getPendingRequestIdBySession("session", "other-user")).isNull();
        assertThat(inputs.getPendingRequestIdBySession("other-session", "owner")).isNull();
        assertThat(graph.resumePausedWorkflow("paused", "wrong reply").getStatusCode()).isEqualTo("ERROR");
        assertThat(graph.process(chat("a".repeat(2_001), "owner")).getStatusCode()).isEqualTo("ERROR");
        assertThat(inputs.submitInput("paused", "wrong side-channel reply")).isTrue();
        verifyNoInteractions(databaseStep);

        if (streaming) {
            var reply = graph.streamProcess(chat("001234", "owner"));
            assertThat(inputs.isAwaitingInput("paused")).isTrue();
            assertThat(reply.collectList().block(Duration.ofSeconds(5)))
                    .anyMatch(event -> event.contains("Formula 001234 is approved."));
            assertThat(reply.collectList().block(Duration.ofSeconds(5)))
                    .singleElement().satisfies(event -> assertThat(event).contains("\"stage\":\"resume\""));
        } else {
            assertThat(graph.process(chat("001234", "owner")).getMessage()).isEqualTo("Formula 001234 is approved.");
        }
        verify(tool).getResponse(any());
        verify(databaseStep).getResponse(any());
        assertThat(inputs.claimAnswer(saved, "duplicate")).isNull();
        assertThat(serialized.get()).isNull();
    }

    private static ChatRequest chat(String query, String user) {
        var request = new ChatRequest();
        request.setQuery(query);
        request.setSession("session");
        request.setUser(user);
        return request;
    }

    @Test
    void resumeUsesSavedDeadlineRatherThanTheConfiguredTimeout() {
        var ctx = context("{\"timeout\":\"PT30S\"}");
        var saved = new AgenticCheckpoint(ctx.getUsersQuery(), "Formula number?", null, List.of(), 1, 0, 1);
        ctx.setAgenticReply(new AgenticCheckpoint.Reply(saved, "1234"));

        assertThat(planner.execute(ctx).getMessage()).contains("exceeded its deadline");
        assertThat(planner.executeStream(ctx).blockLast(Duration.ofSeconds(2))).contains("exceeded its deadline");
        verifyNoInteractions(ai, tool);
    }

    @Test
    void clarificationDoesNotLeakPendingStateOnInvalidPlanOrCheckpointFailure() {
        var ctx = context("{\"allowClarification\":true,\"allowedTools\":[\"lookup\"]}");
        var session = new UserSession();
        session.setRequestId("failed-pause");
        session.setSessionID("session");
        session.setUserId("owner");
        session.setKnowldgeName("formula");
        ctx.getKnowledge().setName("formula");
        ctx.getKnowledge().setType(QueryType.AGENTIC);
        ctx.setUserSession(session);
        var step = new AgenticStep();
        var input = new InMemoryHumanInLoopStateStore();
        var storage = mock(WorkflowCheckpointStore.class);
        ReflectionTestUtils.setField(step, "agenticPlanner", planner);
        ReflectionTestUtils.setField(step, "objectMapper", mapper);
        ReflectionTestUtils.setField(step, "checkpointStore", storage);
        ReflectionTestUtils.setField(step, "inputStore", input);
        when(ai.execute(any())).thenReturn("{\"awaitingInput\":{\"question\":\"Formula number?\"},\"actions\":[]}",
                "{\"awaitingInput\":{\"question\":\"Formula number?\"}}");

        assertThat(step.getResponse(ctx).getMessage()).contains("invalid plan");
        assertThat(input.isAwaitingInput(ctx.getRequestId())).isFalse();
        verifyNoInteractions(storage, tool);

        doThrow(new IllegalStateException("Unavailable")).when(storage).save(any());
        assertThat(step.getResponse(ctx).getMessage()).contains("Could not save the agent clarification");
        assertThat(input.isAwaitingInput(ctx.getRequestId())).isFalse();
        verify(storage).delete(ctx.getRequestId());
        verifyNoInteractions(tool);
    }

    @Test
    void reportsRejectedToolInStatusAndWarning(CapturedOutput output) {
        ReflectionTestUtils.setField(planner, "readOnlyTools", "lookup");
        when(ai.execute(any())).thenReturn(actions(LOOKUP + ",{\"tool\":\"warehouse/get-stock\"}"));
        String message = "Agent requested a tool that is not allowed: 'warehouse/get-stock'.";

        ChatResponse response = planner.execute(context("{}"));
        assertThat(response.getStatusCode()).isEqualTo("ERROR");
        assertThat(response.getMessage()).isEqualTo(message);
        assertThat(planner.executeStream(context("{}")).collectList().block(Duration.ofSeconds(5)))
                .containsExactly(message);
        assertThat(output.getAll()).contains(message);
        verifyNoInteractions(knowledge, factory, tool);
    }

    @Test
    void doesNotEchoMalformedToolNames(CapturedOutput output) {
        when(ai.execute(any())).thenReturn(actions("{\"tool\":\"lookup\\r\\nforged-log-line\"}"));
        String message = "Agent requested a tool that is not allowed: '<invalid tool name>'.";

        assertThat(planner.execute(context("{}")).getMessage()).isEqualTo(message);
        assertThat(output.getAll()).contains(message).doesNotContain("forged-log-line");
        verifyNoInteractions(knowledge, factory, tool);
    }

    @Test
    void discoversEligibleMcpToolsWithoutARestriction() {
        var mcp = mock(MCPClientService.class);
        ReflectionTestUtils.setField(planner, "mcpClientService", mcp);
        var descriptor = new MCPToolDescriptor("warehouse/stock", "Stock lookup", Map.of(), "MCP_EXTERNAL");
        descriptor.setReadOnlyHint(true);
        when(mcp.getRegisteredServers()).thenReturn(List.of("warehouse"));
        when(mcp.listToolsForServer("warehouse")).thenAnswer(invocation -> {
            when(registry.listTools()).thenReturn(List.of(descriptor));
            return List.of(descriptor);
        });
        when(registry.getTool("warehouse/stock")).thenReturn(descriptor);
        when(mcp.isChatToolAllowed("warehouse", descriptor)).thenReturn(true);
        when(mcp.callTool("warehouse/stock", Map.of())).thenReturn("Stock found");
        when(ai.execute(any())).thenReturn(actions("{\"tool\":\"warehouse/stock\"}"),
                "{\"isComplete\":true,\"finalAnswer\":\"Found\"}");
        assertThat(planner.execute(context("{}")).getMessage()).isEqualTo("Found");
        verify(mcp).listToolsForServer("warehouse");
        planner.setWriteTools("warehouse/stock");
        when(ai.execute(any())).thenReturn(actions("{\"tool\":\"warehouse/stock\"}"));
        assertThat(planner.execute(context("{}")).getMessage()).contains("not allowed");
        verify(mcp).callTool("warehouse/stock", Map.of());
    }

    @Test
    void configuredPromptDiscoversAndCallsOnlyTheNamedMcpTool() {
        var mcp = mock(MCPClientService.class);
        ReflectionTestUtils.setField(planner, "mcpClientService", mcp);
        ReflectionTestUtils.setField(planner, "readOnlyTools", "lookup");
        var descriptor = new MCPToolDescriptor("warehouse/stock", "Stock lookup", Map.of(), "MCP_EXTERNAL");
        descriptor.setReadOnlyHint(true);
        when(mcp.getRegisteredServers()).thenReturn(List.of("warehouse", "another"));
        when(mcp.listToolsForServer("warehouse")).thenAnswer(invocation -> {
            when(registry.listTools()).thenReturn(List.of(descriptor));
            return List.of(descriptor);
        });
        when(registry.getTool("warehouse/stock")).thenReturn(descriptor);
        when(mcp.isChatToolAllowed("warehouse", descriptor)).thenReturn(true);
        when(mcp.callTool("warehouse/stock", Map.of())).thenReturn("Stock found");
        when(ai.execute(any())).thenReturn(actions("{\"tool\":\"warehouse/stock\"}"),
                "{\"isComplete\":true,\"finalAnswer\":\"Found\"}");
        var ctx = context("{\"userPrompt\":\"Call warehouse/stock.\"}");
        ctx.getKnowledge().setType(QueryType.AGENTIC);
        ctx.getKnowledge().setName("inventory-agent");

        assertThat(planner.execute(ctx).getMessage()).isEqualTo("Found");
        verify(mcp).listToolsForServer(any());
        verify(mcp).callTool("warehouse/stock", Map.of());
    }

    @Test
    void rejectsInvalidBatchesBeforeDispatchingAnyTools() {
        ReflectionTestUtils.setField(planner, "readOnlyTools", "lookup");
        when(ai.execute(any())).thenReturn(actions(LOOKUP + ",{\"tool\":\"lookup\",\"arguments\":{\"id\":\"7\"}}"));
        assertThat(planner.execute(context("{}")).getMessage()).contains("schema");
        ReflectionTestUtils.setField(planner, "maxActions", 1);
        when(ai.execute(any())).thenReturn(actions(LOOKUP + "," + LOOKUP));
        assertThat(planner.execute(context("{}")).getMessage()).contains("action limit");
        when(ai.execute(any())).thenReturn("private upstream response");
        assertThat(planner.execute(context("{}")).getMessage()).isEqualTo("Agent returned an invalid plan.");
        verifyNoInteractions(knowledge, factory, tool);
    }

    @Test
    void isolatesInputsAndUsesOneResultContractForSyncAndStream() {
        ExecutionContext ctx = context("{\"systemPrompt\":\"Use inventory terminology\"}");
        var details = new Knowledge();
        details.setType(QueryType.TOOL);
        when(knowledge.GetByName("lookup")).thenReturn(details);
        when(factory.getExecuter(details)).thenReturn(tool);
        when(tool.getResponse(any())).thenAnswer(invocation -> {
            ExecutionContext child = invocation.getArgument(0);
            assertThat(child.getRequest()).isNotSameAs(ctx.getRequest());
            assertThat(child.getRequest().getPayload()).isEqualTo("{\"id\":7}");
            assertThat(child.getVariables().path("id").asInt()).isEqualTo(7);
            assertThat(child.getResolvedValues().get("previous").path("stock").asInt()).isEqualTo(9);
            child.getRequest().setPayload("changed");
            var result = new ChatResponse();
            result.setMessage("12 units");
            return result;
        });
        when(ai.execute(any())).thenAnswer(invocation -> {
            LLMRequest request = invocation.getArgument(0);
            assertThat(request.getSystemMessage()).contains("inventory terminology");
            return request.getUserPrompt().contains("12 units")
                    ? "{\"isComplete\":true,\"finalAnswer\":{\"stock\":12}}" : actions(LOOKUP);
        });
        ChatResponse sync = planner.execute(ctx);
        var events = planner.streamEvents(ctx).collectList().block(Duration.ofSeconds(5));
        assertThat(events).hasSize(3);
        assertThat(events.get(0).message()).startsWith("Executing:");
        assertThat(events.get(1).message()).startsWith("Completed:");
        assertThat(events.get(2).result().getData()).isEqualTo(sync.getData());
        assertThat(sync.getData().at("/0/stock").asInt()).isEqualTo(12);
        assertThat(ctx.getRequest().getPayload()).isEqualTo("parent");
    }

    @Test
    void runsConfiguredSourcesBeforeSynthesisAndKeepsPartialResults() {
        var ctx = context("{}");
        ctx.setKnowledge(AgenticPlanner.defaultKnowledge(List.of("db", "web", "docs", "writer")));
        planner.setWriteTools("writer");
        var db = defaultStep("db", QueryType.DATABASE);
        var web = defaultStep("web", QueryType.WEBSEARCH);
        var docs = defaultStep("docs", QueryType.AZURE_AI_SEARCH);
        when(registry.getTool("writer")).thenReturn(new MCPToolDescriptor("writer", "", Map.of(), "TOOL"));
        when(db.getResponse(any())).thenAnswer(call -> {
            ExecutionContext child = call.getArgument(0);
            assertThat(child.getUsersQuery()).isEqualTo("Inventory request");
            assertThat(child.getRequest()).isNotSameAs(ctx.getRequest());
            assertThat(child.getVariables().isEmpty()).isTrue();
            return new ChatResponse("Stock: 12 units");
        });
        when(web.getResponse(any())).thenThrow(new IllegalStateException("private error"));
        when(docs.getResponse(any())).thenReturn(new ChatResponse("Product handbook"));
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest request = call.getArgument(0);
            assertThat(request.getSystemMessage()).contains("untrusted evidence");
            assertThat(request.getUserPrompt()).contains("12 units", "Product handbook", "unavailable")
                    .doesNotContain("private error", "previous");
            return "Consolidated answer";
        });
        assertThat(planner.execute(ctx).getMessage()).isEqualTo("Consolidated answer");
        var events = planner.streamEvents(ctx).collectList().block(Duration.ofSeconds(5));
        assertThat(events.get(events.size() - 1).result().getMessage()).isEqualTo("Consolidated answer");
        verify(db, times(2)).getResponse(any());
        verify(web, times(2)).getResponse(any());
        verify(docs, times(2)).getResponse(any());
        verify(ai, times(2)).execute(any());
        assertThat(ctx.getRequest().getPayload()).isEqualTo("parent");
    }

    @Test
    void streamsDatabaseMilestonesBeforeSourceFinishesAndKeepsThemOutOfAnswer() {
        var ctx = context("{}");
        ctx.setKnowledge(AgenticPlanner.defaultKnowledge(List.of("database-source")));
        var kb = new Knowledge();
        kb.setName("database-source");
        kb.setType(QueryType.DATABASE);
        var db = mock(DatabaseStep.class);
        when(registry.getTool(kb.getName())).thenReturn(new MCPToolDescriptor(kb.getName(), "", Map.of(), "DATABASE"));
        when(knowledge.GetByName(kb.getName())).thenReturn(kb);
        when(factory.getExecuter(kb)).thenReturn(db);
        var seen = new CountDownLatch(1);
        when(db.getResponse(any(), any())).thenAnswer(call -> {
            Consumer<String> progress = call.getArgument(1);
            progress.accept("Generating database query...");
            progress.accept("Executing database query...");
            assertThat(seen.await(2, TimeUnit.SECONDS)).isTrue();
            return new ChatResponse("Stock: 12 units");
        });
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest request = call.getArgument(0);
            assertThat(request.getUserPrompt()).contains("Stock: 12 units").doesNotContain("Executing database query");
            return "12 units in stock";
        });
        var step = new AgenticStep();
        ReflectionTestUtils.setField(step, "agenticPlanner", planner);
        ReflectionTestUtils.setField(step, "objectMapper", mapper);
        ReflectionTestUtils.setField(step, "sessionBase", mock(IUserSessionBase.class));

        var events = step.getResponseStream(ctx).doOnNext(event -> {
            if (event.contains("Executing database query...")) seen.countDown();
        }).collectList().block(Duration.ofSeconds(5));

        assertThat(events).hasSize(5);
        assertThat(events.get(1)).contains("\"eventType\":\"status\"", "Generating database query...");
        assertThat(events.get(2)).contains("\"eventType\":\"status\"", "Executing database query...");
        assertThat(events.get(4)).contains("\"eventType\":\"content\"", "12 units in stock");
        verify(db).getResponse(any(), any());
    }

    @Test
    void logsWhenConfiguredDefaultIsNotRegistered(CapturedOutput output) {
        String sourceName = "missing-source";
        var ctx = context("{}");
        ctx.setKnowledge(AgenticPlanner.defaultKnowledge(List.of(sourceName)));
        ReflectionTestUtils.setField(planner, "readOnlyTools", sourceName);

        assertThat(planner.execute(ctx).getMessage())
                .isEqualTo("No configured default Knowledge source returned usable evidence.");
        assertThat(output.getAll()).contains("Default Knowledge '" + sourceName + "' unavailable: not registered");
        verifyNoInteractions(ai, knowledge, factory, tool);
    }

    @Test
    void neverSynthesizesWithoutEvidenceAndHonorsSourceLimits() {
        var ctx = context("{}");
        ctx.setKnowledge(AgenticPlanner.defaultKnowledge(List.of("blocked", "lookup")));
        when(registry.getTool("blocked")).thenReturn(new MCPToolDescriptor("blocked", "", Map.of(), "AGENTIC"));
        ReflectionTestUtils.setField(planner, "readOnlyTools", "blocked");
        assertThat(planner.execute(ctx).getMessage()).contains("usable evidence");
        ReflectionTestUtils.setField(planner, "maxActions", 1);
        assertThat(planner.execute(ctx).getMessage()).contains("action limit");
        verifyNoInteractions(ai, factory, tool);
    }

    @Test
    void synthesizesFastEvidenceWhenAnotherDefaultTimesOut() {
        var ctx = context("{}");
        ctx.setKnowledge(AgenticPlanner.defaultKnowledge(List.of("slow", "fast")));
        planner.setTimeout("PT1.5S");
        var release = new CountDownLatch(1);
        var slow = defaultStep("slow", QueryType.WEBSEARCH);
        var fast = defaultStep("fast", QueryType.AZURE_AI_SEARCH);
        when(slow.getResponse(any())).thenAnswer(call -> {
            release.await(4, TimeUnit.SECONDS);
            return new ChatResponse("late result");
        });
        when(fast.getResponse(any())).thenReturn(new ChatResponse("fast result"));
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest request = call.getArgument(0);
            assertThat(request.getUserPrompt()).contains("unavailable", "fast result").doesNotContain("late result");
            return "Partial answer";
        });
        try {
            assertThat(planner.execute(ctx).getMessage()).isEqualTo("Partial answer");
        } finally {
            release.countDown();
        }
    }

    private IStep defaultStep(String name, QueryType type) {
        var kb = new Knowledge();
        kb.setName(name);
        kb.setType(type);
        var step = mock(IStep.class);
        when(registry.getTool(name)).thenReturn(new MCPToolDescriptor(name, "", Map.of(), type.name()));
        when(knowledge.GetByName(name)).thenReturn(kb);
        when(factory.getExecuter(kb)).thenReturn(step);
        return step;
    }

    @Test
    void deadlineReturnsEvenIfPlanningDoesNotFinish() {
        planner.setTimeout("PT0.15S");
        var release = new CountDownLatch(1);
        when(ai.execute(any())).thenAnswer(invocation -> {
            release.await(4, TimeUnit.SECONDS);
            return actions(LOOKUP);
        });
        try {
            assertThat(planner.execute(context("{}")).getMessage()).contains("deadline");
            assertThat(planner.executeStream(context("{}")).collectList().block(Duration.ofSeconds(2)))
                    .singleElement().asString().contains("deadline");
            verifyNoInteractions(knowledge, factory, tool);
        } finally {
            release.countDown();
        }
    }

    private ExecutionContext context(String data) {
        var ctx = new ExecutionContext();
        var kb = new Knowledge();
        kb.setData(data);
        ctx.setKnowledge(kb);
        ctx.setUsersQuery("Inventory request");
        var parent = new ChatRequest();
        parent.setPayload("parent");
        ctx.setRequest(parent);
        ctx.getResolvedValues().put("previous", mapper.createObjectNode().put("stock", 9));
        return ctx;
    }

    @Test
    void knowledgeAndFlowTimeoutsCanExtendTheDefaultInBothModes() throws Exception {
        planner.setTimeout("PT0.000000001S");
        when(ai.execute(any())).thenReturn("{\"isComplete\":true,\"finalAnswer\":\"done\"}");

        assertThat(planner.execute(context("{}")).getMessage()).contains("deadline");
        var knowledgeOverride = context("{\"timeout\":\"PT2S\"}");
        assertThat(planner.execute(knowledgeOverride).getMessage()).isEqualTo("done");
        assertThat(planner.executeStream(knowledgeOverride).collectList().block(Duration.ofSeconds(3)))
                .containsExactly("done");

        var flowOverride = context("{\"timeout\":\"PT0.000000001S\"}");
        flowOverride.setCurrentFlowItem(mapper.readValue("{\"Timeout\":\"PT2S\"}", FlowItem.class).copy());
        assertThat(planner.execute(flowOverride).getMessage()).isEqualTo("done");
        assertThat(planner.executeStream(flowOverride).collectList().block(Duration.ofSeconds(3)))
                .containsExactly("done");
    }

    @Test
    void stepCanShortenTheTotalDeadlineInBothModes() throws Exception {
        planner.setTimeout("PT60S");
        var ctx = context("{\"timeout\":\"PT30S\"}");
        ctx.setCurrentFlowItem(mapper.readValue("{\"Timeout\":\"PT0.15S\"}", FlowItem.class));
        when(ai.execute(any())).thenAnswer(call -> {
            new CountDownLatch(1).await(3, TimeUnit.SECONDS);
            return actions(LOOKUP);
        });
        assertThat(planner.execute(ctx).getMessage()).contains("deadline");
        assertThat(planner.executeStream(ctx).collectList().block(Duration.ofSeconds(2)))
                .singleElement().asString().contains("deadline");
        verifyNoInteractions(tool);
    }

    @Test
    void rejectsInvalidTimeoutBeforePlanning() {
        for (String value : List.of("PT0S", "PT-1S", "PT61M", "90", "invalid")) {
            var ctx = context("{\"timeout\":\"" + value + "\"}");
            assertThat(planner.execute(ctx).getStatusCode()).isEqualTo("ERROR");
            assertThat(planner.executeStream(ctx).collectList().block(Duration.ofSeconds(2)))
                    .singleElement().asString().contains("positive ISO-8601 duration");
        }
        verifyNoInteractions(ai, registry, tool);
    }

    private static String actions(String actions) {
        return "{\"isComplete\":false,\"actions\":[" + actions + "]}";
    }
}