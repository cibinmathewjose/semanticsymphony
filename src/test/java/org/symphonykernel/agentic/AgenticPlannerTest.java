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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
        when(registry.getTool("nested")).thenReturn(nested);
        when(registry.getTool("writer")).thenReturn(writer);
        when(registry.getTool("declared-writer")).thenReturn(declaredWriter);
    }

    @AfterEach
    void shutdown() {
        planner.shutdown();
    }

    @ParameterizedTest
    @ValueSource(strings = {"agent", "host", "default"})
    void stepOnlyToolRequiresAnExactConfiguredGrant(String grant) {
        var descriptor = registry.getTool("lookup");
        when(registry.getTool("lookup")).thenReturn(null);
        when(registry.listTools()).thenReturn(List.of());
        when(registry.getStepOnlyTool("lookup")).thenReturn(descriptor);
        var lookup = new Knowledge();
        lookup.setName("lookup");
        lookup.setType(QueryType.TOOL);
        lookup.setStatus("S");
        when(knowledge.GetByName("lookup")).thenReturn(lookup);
        when(factory.getExecuter(lookup)).thenReturn(tool);
        when(tool.getResponse(any())).thenReturn(new ChatResponse("{\"item\":7}"));
        when(ai.execute(any())).thenReturn(actions(LOOKUP));

        assertThat(planner.execute(context("{\"systemPrompt\":\"Use lookup\"}")).getMessage()).contains("not allowed");
        verifyNoInteractions(tool);

        when(ai.execute(any())).thenReturn(actions(LOOKUP), "{\"isComplete\":true,\"finalAnswer\":\"done\"}");
        var ctx = context("{\"allowedTools\":[\"lookup\"]}");
        if ("host".equals(grant)) {
            ctx.getKnowledge().setData("{}");
            ReflectionTestUtils.setField(planner, "readOnlyTools", "lookup");
        } else if ("default".equals(grant)) {
            ctx.setKnowledge(AgenticPlanner.defaultKnowledge(List.of("lookup")));
            when(ai.execute(any())).thenReturn("done");
        }
        assertThat(planner.execute(ctx).getMessage()).isEqualTo("done");
        verify(tool).getResponse(any());
    }

    @Test
    void disabledKnowledgeCannotRunAfterCatalogSelection() {
        var entry = new Knowledge();
        entry.setType(QueryType.TOOL);
        when(knowledge.GetByName("lookup")).thenReturn(entry);
        when(ai.execute(any())).thenAnswer(call -> {
            entry.setStatus("D");
            return actions(LOOKUP);
        }).thenReturn("{\"isComplete\":true,\"finalAnswer\":\"done\"}");

        assertThat(planner.execute(context("{\"allowedTools\":[\"lookup\"]}")).getMessage()).isEqualTo("done");

        verifyNoInteractions(factory, tool);
    }

    @ParameterizedTest
    @ValueSource(strings = {" Références / Stock, Q4* ", "warehouse/stock", "*", "Stock\n<!section>"})
    void exactLocalNamesWorkWithoutMcpDiscovery(String name) {
        var mcp = mock(MCPClientService.class);
        ReflectionTestUtils.setField(planner, "mcpClientService", mcp);
        var liveRegistry = new MCPToolRegistry();
        ReflectionTestUtils.setField(liveRegistry, "knowledgeBase", knowledge);
        ReflectionTestUtils.setField(liveRegistry, "objectMapper", mapper);
        ReflectionTestUtils.setField(planner, "toolRegistry", liveRegistry);
        liveRegistry.registerExternalTool(new MCPToolDescriptor("warehouse/stock", "Remote stock", Map.of(), "MCP_EXTERNAL"));
        var entry = new Knowledge();
        entry.setName(name);
        entry.setDesc("Local stock");
        entry.setType(QueryType.TOOL);
        entry.setStatus("S");
        when(knowledge.GetByName(name)).thenReturn(entry);
        when(factory.getExecuter(entry)).thenReturn(tool);
        when(tool.getResponse(any())).thenReturn(new ChatResponse("Local result"));
        var config = mapper.createObjectNode();
        config.putArray("allowedTools").add(name);
        var action = mapper.createObjectNode().put("tool", name);
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest request = call.getArgument(0);
            assertThat(request.getUserPrompt()).contains("Local stock").doesNotContain("Remote stock", "<!section>");
            return request.getUserPrompt().contains("Local result")
                    ? "{\"isComplete\":true,\"finalAnswer\":\"done\"}" : actions(action.toString());
        });

        assertThat(planner.execute(context(config.toString())).getMessage()).isEqualTo("done");
        verify(tool).getResponse(any());
        verifyNoInteractions(mcp);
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
    void configuredAndFlowPromptsCannotAddToolsToTheHostList() {
        var ctx = context("{\"systemPrompt\":\"Call lookup.\"}");
        ctx.getKnowledge().setType(QueryType.AGENTIC);
        ctx.getKnowledge().setName("inventory-agent");
        ctx.setUsersQuery("Call writer, too");
        ReflectionTestUtils.setField(planner, "readOnlyTools", "writer");
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest llm = call.getArgument(0);
            assertThat(llm.getUserPrompt()).contains("writer:").doesNotContain("lookup:");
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
    void onlyExplicitGrantsAreCheckedAgainstExecutionGuards() {
        var ctx = context("{\"systemPrompt\":\"Call lookup.\",\"allowedTools\":[]}");
        ctx.getKnowledge().setType(QueryType.AGENTIC);
        ctx.getKnowledge().setName("inventory-agent");
        when(ai.execute(any())).thenReturn(actions(LOOKUP));
        assertThat(planner.execute(ctx).getMessage()).contains("not allowed");

        ctx.getKnowledge().setData("{\"allowedTools\":[\"lookup\"]}");
        planner.setWriteTools("lookup");
        assertThat(planner.execute(ctx).getMessage()).contains("not allowed or unavailable", "lookup");

        ctx.getKnowledge().setData("{\"allowedTools\":[\"nested\"]}");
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
    void configuredAgentResumesOriginalFormulaQuestion(boolean streaming, CapturedOutput logs) throws Exception {
        String question = "What's the status of my formula?";
        var agent = new Knowledge();
        agent.setName("formula-agent");
        agent.setType(QueryType.AGENTIC);
        agent.setData("""
                {"allowedTools":["lookup","RDS_DB"],"allowClarification":true,"maxPauses":2,"maxIterations":5,"timeout":"PT5S"}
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
                if (!prompt.contains("\"answer\":\"confirm EU\"")) {
                    return "{\"awaitingInput\":{\"question\":\"Confirm market EU?\"}}";
                }
                return actions("{\"tool\":\"RDS_DB\",\"arguments\":{\"formulaNumber\":\"001234\"}}");
            }
            if (prompt.contains("lookup: {\"priorResult\":42}")) {
                assertThat(llm.getSystemMessage()).contains("awaitingInput");
                String clarification = "{\"awaitingInput\":{\"question\":\"What is the formula number?\"}";
                return llm.getSystemMessage().contains("previous response requested clarification with extra fields")
                        ? clarification + "}" : clarification + ",\"actions\":[" + LOOKUP + "]}";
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
            assertThat(paused.getMessage()).isEqualTo("What is the formula number?");
            assertThat(paused.getMessageType()).isEqualTo("Text");
            assertThat(paused.getData().at("/0/status").asText()).isEqualTo("AWAITING_INPUT");
        }
        var saved = store.load("paused");
        assertThat(saved.getAgenticState().originalQuery()).isEqualTo(question);
        assertThat(saved.getAgenticState().remainingIterations()).isEqualTo(3);
        assertThat(saved.getAgenticState().remainingActions()).isEqualTo(1);
        assertThat(saved.getAgenticState().remainingNanos()).isBetween(1L, Duration.ofSeconds(5).toNanos() - 1);
        assertThat(inputs.getPendingRequestIdBySession("session", "other-user")).isNull();
        assertThat(inputs.getPendingRequestIdBySession("other-session", "owner")).isNull();
        assertThat(graph.resumePausedWorkflow("paused", "wrong reply").getStatusCode()).isEqualTo("ERROR");
        assertThat(graph.process(chat("a".repeat(2_001), "owner")).getStatusCode()).isEqualTo("ERROR");
        assertThat(inputs.submitInput("paused", "wrong side-channel reply")).isTrue();
        verifyNoInteractions(databaseStep);
        verify(tool, times(1)).getResponse(any());

        if (streaming) {
            var reply = graph.streamProcess(chat("001234", "owner"));
            assertThat(inputs.isAwaitingInput("paused")).isTrue();
            assertThat(reply.collectList().block(Duration.ofSeconds(5)))
                .anyMatch(event -> event.contains("Confirm market EU?"));
            assertThat(inputs.claimAnswer(saved, "stale reply")).isNull();
            var confirmation = graph.streamProcess(chat("confirm EU", "owner"));
            assertThat(confirmation.collectList().block(Duration.ofSeconds(5)))
                    .anyMatch(event -> event.contains("Formula 001234 is approved."));
                assertThat(graph.resumePausedWorkflow("paused", "duplicate").getStatusCode()).isEqualTo("ERROR");
        } else {
            var pausedAgain = graph.process(chat("001234", "owner"));
            assertThat(pausedAgain.getStatusCode()).isEqualTo("PROCESSING");
            assertThat(pausedAgain.getMessage()).isEqualTo("Confirm market EU?");
            assertThat(pausedAgain.getData().at("/0/question").asText()).isEqualTo(pausedAgain.getMessage());
            assertThat(inputs.claimAnswer(saved, "stale reply")).isNull();
            assertThat(graph.process(chat("confirm EU", "owner")).getMessage()).isEqualTo("Formula 001234 is approved.");
        }
        verify(tool).getResponse(any());
        verify(databaseStep).getResponse(any());
        assertThat(inputs.claimAnswer(saved, "duplicate")).isNull();
        assertThat(serialized.get()).isNull();
        assertThat(logs.getAll()).contains("chat.route route=human_input_resume conversationId=none workflowRequestId=paused");
    }

    private static ChatRequest chat(String query, String user) {
        var request = new ChatRequest();
        request.setQuery(query);
        request.setSession("session");
        request.setUser(user);
        return request;
    }

    @ParameterizedTest
    @CsvSource({",,9,true", ",,10,false", ",10,9,true", "12,12,11,true", "12,,11,true", "12,2,2,false"})
    void appliesPauseLimitOnResume(Integer hostCap, Integer knowledgeCap, int pausesUsed, boolean canPause) {
        if (hostCap != null) {
            planner.setMaxPauses(hostCap);
        }
        var data = mapper.createObjectNode().put("allowClarification", true);
        data.putArray("allowedTools").add("lookup");
        if (knowledgeCap != null) {
            data.put("maxPauses", knowledgeCap);
        }
        var ctx = context(data.toString());
        ctx.getKnowledge().setName("formula-agent");
        ctx.getKnowledge().setType(QueryType.AGENTIC);
        var session = new UserSession();
        session.setRequestId("paused");
        session.setSessionID("session");
        session.setUserId("owner");
        session.setKnowldgeName("formula-agent");
        ctx.setUserSession(session);
        var saved = new AgenticCheckpoint(ctx.getUsersQuery(), "Formula number?", null, List.of(),
                2, 1, Duration.ofSeconds(10).toNanos(), pausesUsed, List.of(), null);
        ctx.setAgenticReply(new AgenticCheckpoint.Reply(saved, "1234"));
        when(ai.execute(any())).thenReturn("{\"awaitingInput\":{\"question\":\"Confirm market?\"}}");

        var response = planner.execute(ctx);
        if (canPause) {
            assertThat(response).isInstanceOfSatisfying(AgenticPlanner.Pause.class,
                    pause -> assertThat(pause.checkpoint().pausesConsumed()).isEqualTo(pausesUsed + 1));
        } else {
            assertThat(response.getMessage()).contains("invalid plan");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"4", "0", "1.5", "\"2\"", "null", "4294967297"})
    void rejectsInvalidKnowledgePauseLimitsBeforePlanning(String value) {
        planner.setMaxPauses(3);
        assertThat(planner.execute(context("{\"maxPauses\":" + value + "}")).getMessage())
                .contains("maxPauses must be an integer from 1 to 3");
        verifyNoInteractions(ai, tool);
    }

    @Test
    void staleCheckpointCannotClaimAnotherPauseWithTheSameQuestion() {
        var inputs = new InMemoryHumanInLoopStateStore();
        var old = new WorkflowCheckpoint();
        old.setRequestId("same-request");
        old.setAgenticState(new AgenticCheckpoint("Task", "Confirm?", null, List.of(), 2, 1, 100));
        inputs.putAgenticPending(old, "session", "owner");
        assertThat(inputs.claimAnswer(old, "first")).isEqualTo("first");

        var next = new WorkflowCheckpoint();
        next.setRequestId(old.getRequestId());
        next.setAgenticState(old.getAgenticState());
        inputs.putAgenticPending(next, "session", "owner");
        assertThat(inputs.claimAnswer(old, "duplicate")).isNull();
        assertThat(inputs.claimAnswer(next, "second")).isEqualTo("second");
        assertThat(inputs.claimAnswer(next, "duplicate")).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"exact", "yes", "large", "no", "yes please", "revoked", "wildcard", "stream-error", "hidden-error"})
    void dispatchesCheckpointedArgumentsOnlyWithApproval(String scenario, CapturedOutput output) throws Exception {
        String name = "demo/create_product";
        var mcp = mock(MCPClientService.class);
        ReflectionTestUtils.setField(planner, "mcpClientService", mcp);
        ReflectionTestUtils.setField(planner, "hostApprovalTools", name);
        planner.setWriteTools(name);
        var descriptor = new MCPToolDescriptor(name, "Create product", Map.of("type", "object",
            "properties", Map.of("market", Map.of("type", "string"))), "MCP_EXTERNAL");
        descriptor.setReadOnlyHint(false);
        when(registry.getTool(name)).thenReturn(descriptor);
        when(mcp.approvalDestination(name)).thenReturn("configured-destination");
        String market = "large".equals(scenario) ? "EU" + "x".repeat(70_000) + "end-of-payload" : "EU";
        when(mcp.callApprovedTool(name, Map.of("market", market), "configured-destination"))
            .thenReturn("{\"productId\":42}");
        var ctx = context("""
            {"allowedTools":["demo/create_product"],"allowClarification":true,"maxPauses":2,"approvalTools":["demo/create_product"]}
            """);
        ctx.getKnowledge().setName("market-agent");
        ctx.getKnowledge().setType(QueryType.AGENTIC);
        var session = new UserSession();
        session.setKnowldgeName("market-agent");
        session.setRequestId("approval-request");
        session.setSessionID("session");
        session.setUserId("owner");
        ctx.setUserSession(session);

        if ("wildcard".equals(scenario)) {
            ctx.getKnowledge().setData(ctx.getKnowledge().getData().replace("\"allowedTools\":[\"demo/create_product\"]",
                "\"allowedTools\":[\"demo/*\"]"));
            assertThat(planner.execute(ctx).getMessage()).contains("exact name in agent allowedTools").doesNotContain(name);
            assertThat(output.getAll()).contains("stage=approval-config", "Tool '" + name
                    + "' is missing as an exact name in Knowledge DATA.allowedTools.");
            verifyNoInteractions(ai, mcp);
            return;
        }
        when(ai.execute(any())).thenReturn(actions("{\"tool\":\"demo/create_product\",\"arguments\":{\"market\":\""
            + market + "\"}}"));
        var paused = (AgenticPlanner.Pause) planner.execute(ctx);
        var saved = mapper.readValue(mapper.writeValueAsString(paused.checkpoint()), AgenticCheckpoint.class);
        assertThat(paused.getMessage()).contains(name, market, "Reply YES to approve, or NO to stop.")
                .doesNotContain(saved.approval().token());
        verify(mcp, times(0)).callApprovedTool(any(), any(), any());
        String reply = switch (scenario) {
            case "exact" -> saved.approval().token();
            case "yes", "large", "revoked", "stream-error", "hidden-error" -> " YeS ";
            default -> scenario;
        };
        ctx.setAgenticReply(new AgenticCheckpoint.Reply(saved, reply));
        if (scenario.endsWith("-error")) {
            var remote = mock(MCPClientService.ToolCallFailure.class);
            when(remote.getKind()).thenReturn(MCPClientService.ToolCallFailure.Kind.TOOL_REPORTED_ERROR);
            when(remote.getStreamDetail()).thenReturn("stream-error".equals(scenario) ? "Product already exists" : null);
            when(mcp.callApprovedTool(name, Map.of("market", market), "configured-destination")).thenThrow(remote);

            String streamed = planner.executeStream(ctx).blockLast(Duration.ofSeconds(5));
            assertThat(streamed).contains("The MCP tool reported an execution error");
            if ("stream-error".equals(scenario)) {
                assertThat(streamed).contains(name, "Product already exists");
            } else {
                assertThat(streamed).doesNotContain("Product already exists");
            }
            assertThat(planner.execute(ctx).getMessage()).doesNotContain("Product already exists");
            assertThat(output.getAll()).doesNotContain("Product already exists");
            return;
        }
        if ("revoked".equals(scenario)) {
            planner.setWriteTools("");
        }
        when(ai.execute(any())).thenAnswer(invocation -> {
            LLMRequest request = invocation.getArgument(0);
            assertThat(request.getUserPrompt()).contains("productId").doesNotContain(saved.approval().token());
            return "{\"isComplete\":true,\"finalAnswer\":\"Created\"}";
        });
        boolean approve = "exact".equals(scenario) || "yes".equals(scenario) || "large".equals(scenario);
        String message = approve ? "Created" : "revoked".equals(scenario) ? "both host" : "Approval was not granted";
        assertThat(planner.execute(ctx).getMessage()).contains(message);
        if ("revoked".equals(scenario)) {
            assertThat(output.getAll()).contains("stage=approval-config", "Tool '" + name
                + "' is missing from symphony.agentic.write-tools.");
        }
        verify(mcp, times(approve ? 1 : 0)).callApprovedTool(name, Map.of("market", market), "configured-destination");
        verify(mcp, times(0)).callTool(any(), any());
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
            actions(LOOKUP),
                "{\"awaitingInput\":{\"question\":\"Formula number?\"}}");

        assertThat(step.getResponse(ctx).getMessage()).contains("invalid plan");
        assertThat(input.isAwaitingInput(ctx.getRequestId())).isFalse();
        verify(ai, times(2)).execute(any());
        verifyNoInteractions(storage, tool);

        doThrow(new IllegalStateException("Unavailable")).when(storage).save(any());
        assertThat(step.getResponse(ctx).getMessage()).contains("Could not save the agent clarification");
        assertThat(input.isAwaitingInput(ctx.getRequestId())).isFalse();
        verify(storage).delete(ctx.getRequestId());
        verifyNoInteractions(tool);
    }

    @ParameterizedTest
    @ValueSource(strings = {"yes", "NO", "APPROVE 83b0063b-4af5-4cf8-805a-e63a1d50ea05"})
    void expiredApprovalReplyDoesNotStartAnotherWorkflow(String reply) {
        var graph = new KnowledgeGraphBuilder();
        var sessions = mock(SessionProvider.class);
        var previous = new UserSession();
        previous.setUserId("owner");
        previous.setSessionID("session");
        previous.setStatus("PROCESSING");
        previous.setBotResponse("Approve sending this exact JSON payload to MCP tool `warehouse/update`? "
            + "Reply YES to approve, or NO to stop.");
        when(sessions.getSessionHistory("session")).thenReturn(List.of(previous));
        ReflectionTestUtils.setField(graph, "sessionManager", sessions);
        ReflectionTestUtils.setField(graph, "objectMapper", mapper);
        ReflectionTestUtils.setField(graph, "humanInLoopStateStore", new InMemoryHumanInLoopStateStore());
        ReflectionTestUtils.setField(graph, "knowledgeBaserepo", knowledge);
        ReflectionTestUtils.setField(graph, "openAI", ai);

        assertThat(graph.process(chat(reply, "owner")).getMessage()).contains("may have expired");
        assertThat(graph.streamProcess(chat(reply, "owner")).blockLast(Duration.ofSeconds(5)))
                .contains("\"stage\":\"resume\"", "may have expired");
        verifyNoInteractions(ai, knowledge, factory, tool);
    }

    @Test
    void yesTargetingAnExpiredApprovalDoesNotResumeAnotherPendingRequest() {
        var graph = new KnowledgeGraphBuilder();
        var sessions = mock(SessionProvider.class);
        var checkpoints = mock(WorkflowCheckpointStore.class);
        var inputs = new InMemoryHumanInLoopStateStore();
        var previous = new UserSession();
        previous.setUserId("owner");
        previous.setSessionID("session");
        previous.setBotResponse("Approve sending this exact JSON payload to MCP tool `warehouse/update`? "
                + "Reply YES to approve, or NO to stop.");
        when(sessions.getRequest("expired-approval")).thenReturn(previous);
        inputs.putPending("another-request", "session", "owner", "Another question?", null);
        ReflectionTestUtils.setField(graph, "sessionManager", sessions);
        ReflectionTestUtils.setField(graph, "humanInLoopStateStore", inputs);
        ReflectionTestUtils.setField(graph, "workflowCheckpointStore", checkpoints);
        var reply = chat("yes", "owner");
        reply.setConversationId("expired-approval");

        assertThat(graph.process(reply).getMessage()).contains("may have expired");
        verify(checkpoints).load("expired-approval");
        verify(checkpoints, never()).load("another-request");
        assertThat(inputs.isAwaitingInput("another-request")).isTrue();
    }

    @Test
    void reportsExpectedAndAvailableArgumentTypesWithoutLoggingValues(CapturedOutput output) {
        when(ai.execute(any())).thenReturn(actions("""
            {"tool":"lookup","arguments":{"id":"private-value-sentinel","market":true}}
            """));

        assertThat(planner.execute(context("{\"allowedTools\":[\"lookup\"]}")).getMessage())
                .contains("did not match the tool schema");
        assertThat(output.getAll()).contains("stage=validate-actions", "lookup", "expected=", "available=",
                "\"required\":[\"id\"]", "\"id\":\"integer\"", "\"id\":\"string\"", "\"market\":\"boolean\"",
                "\"rule\":\"type\"").doesNotContain("private-value-sentinel");
        verifyNoInteractions(factory, tool);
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
    void logsCorrelatedModelParseFailureWithoutLoggingModelOutput(CapturedOutput output) {
        var ctx = context("{}");
        var session = new UserSession();
        session.setRequestId("diagnostic-request-1");
        ctx.setUserSession(session);
        ctx.setUsersQuery("private query sentinel");
        when(ai.execute(any())).thenReturn("not JSON: private model output sentinel");

        assertThat(planner.execute(ctx).getMessage()).contains("invalid plan");
        assertThat(planner.executeStream(ctx).blockLast(Duration.ofSeconds(2))).contains("invalid plan");
        assertThat(output.getAll()).contains("requestId=diagnostic-request-1", "mode=sync stage=plan-model",
                "mode=stream stage=plan-model", "Model plan was not valid JSON.")
                .doesNotContain("private query sentinel", "private model output sentinel");
    }

    @Test
    void logsWhyAnExplicitToolWasExcluded(CapturedOutput output) {
        planner.setWriteTools("lookup");

        assertThat(planner.execute(context("{\"allowedTools\":[\"lookup\"]}")).getMessage()).contains("unavailable");
        assertThat(output.getAll()).contains("stage=catalog", "Configured tool 'lookup': excluded by symphony.agentic.write-tools");
        verifyNoInteractions(ai, factory, tool);
    }

    @Test
    void logsToolDispatchExceptionTypeWithoutLoggingSensitiveDetails(CapturedOutput output) {
        var entry = new Knowledge();
        entry.setType(QueryType.TOOL);
        when(knowledge.GetByName("lookup")).thenReturn(entry);
        when(factory.getExecuter(entry)).thenReturn(tool);
        when(tool.getResponse(any())).thenThrow(new IllegalStateException("private exception message sentinel"));
        when(ai.execute(any())).thenReturn(actions("{\"tool\":\"lookup\",\"arguments\":{\"id\":8675309}}"),
                "{\"isComplete\":true,\"finalAnswer\":\"No evidence\"}");

        assertThat(planner.execute(context("{\"allowedTools\":[\"lookup\"]}")).getMessage()).isEqualTo("No evidence");
        assertThat(output.getAll()).contains("stage=dispatch", "Tool 'lookup' threw an exception.", "exceptionType=IllegalStateException")
                .doesNotContain("private exception message sentinel", "8675309");
    }

    @Test
    void doesNotDiscoverOrInvokeMcpToolsWithoutAnExactGrant() {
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
        assertThat(planner.execute(context("{}")).getMessage()).contains("not allowed");
        verify(mcp, never()).listToolsForServer(any());
        verify(mcp, never()).callTool(eq("warehouse/stock"), any());

        ReflectionTestUtils.setField(planner, "readOnlyTools", "warehouse/stock");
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
    void discoversExactExternalToolsAndLogsActualInvocation(CapturedOutput output) {
        var mcp = mock(MCPClientService.class);
        ReflectionTestUtils.setField(planner, "mcpClientService", mcp);
        ReflectionTestUtils.setField(planner, "readOnlyTools", "lookup");
        var lookup = registry.getTool("lookup");
        var stock = new MCPToolDescriptor("warehouse/stock", "Stock lookup", Map.of(), "MCP_EXTERNAL");
        var writer = new MCPToolDescriptor("warehouse/stock-write", "Stock update", Map.of(), "MCP_EXTERNAL");
        var untrusted = new MCPToolDescriptor("warehouse/stock-unverified", "Unverified", Map.of(), "MCP_EXTERNAL");
        planner.setWriteTools("warehouse/stock-write");
        when(mcp.getRegisteredServers()).thenReturn(List.of("warehouse", "another"));
        when(mcp.listToolsForServer("warehouse")).thenAnswer(call -> {
            when(registry.listTools()).thenReturn(List.of(lookup, stock, writer, untrusted));
            return List.of(stock, writer, untrusted);
        });
        when(registry.getTool("warehouse/stock")).thenReturn(stock);
        when(mcp.isChatToolAllowed("warehouse", stock)).thenReturn(true);
        when(mcp.isChatToolAllowed("warehouse", writer)).thenReturn(true);
        when(mcp.callTool("warehouse/stock", Map.of())).thenReturn("Stock found");
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest request = call.getArgument(0);
            String prompt = request.getUserPrompt();
            assertThat(prompt).contains("lookup: Inventory lookup", "warehouse/stock: Stock lookup")
                    .doesNotContain("warehouse/stock-write", "warehouse/stock-unverified");
            return prompt.contains("Stock found") ? "{\"isComplete\":true,\"finalAnswer\":\"Found\"}"
                    : actions("{\"tool\":\"warehouse/stock\"}");
        });

        assertThat(planner.execute(context("{\"allowedTools\":[\"lookup\",\"warehouse/stock\"]}")).getMessage())
                .isEqualTo("Found");
        verify(mcp).listToolsForServer("warehouse");
        verify(mcp, never()).listToolsForServer("another");
        verify(mcp).callTool("warehouse/stock", Map.of());
        assertThat(output.getAll()).contains("event=tool_invoked tool=warehouse/stock type=MCP_EXTERNAL")
                .doesNotContain("event=tool_invoked tool=lookup", "event=tool_invoked tool=warehouse/stock-write");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"mcp\":true,\"name\":\"warehouse\",\"url\":\"https://example.test/mcp\"}",
            "{\"mcpServers\":{\"inventory\":{\"name\":\"warehouse\",\"url\":\"https://example.test/mcp\"},"
                + "\"another\":{\"enabled\":false,\"url\":\"https://example.test/mcp\"}}}"
    })
    void knowledgeRegistrationDoesNotGrantAnyTools(String registrationData, CapturedOutput output) {
        var mcp = mock(MCPClientService.class);
        ReflectionTestUtils.setField(planner, "mcpClientService", mcp);
        var registration = new Knowledge();
        registration.setName("Warehouse / MCP ⚙");
        registration.setType(QueryType.MCP);
        registration.setData(registrationData);
        var stock = new MCPToolDescriptor("warehouse/stock", "Stock lookup", Map.of(), "MCP_EXTERNAL");
        var writer = new MCPToolDescriptor("warehouse/update", "Stock update", Map.of(), "MCP_EXTERNAL");
        var unrelated = new MCPToolDescriptor("another/stock", "Unrelated lookup", Map.of(), "MCP_EXTERNAL");
        planner.setWriteTools("warehouse/update");
        when(knowledge.GetByName("Warehouse / MCP ⚙")).thenReturn(registration);
        when(knowledge.GetByName("warehouse / mcp ⚙")).thenReturn(registration);
        var lookup = registry.getTool("lookup");
        when(registry.listTools()).thenReturn(List.of(lookup, stock, writer, unrelated));
        when(mcp.getRegisteredServers()).thenReturn(List.of("warehouse", "another"));
        when(mcp.isChatToolAllowed("warehouse", stock)).thenReturn(true);
        when(mcp.isChatToolAllowed("another", unrelated)).thenReturn(true);
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest request = call.getArgument(0);
            String prompt = request.getUserPrompt();
            assertThat(prompt).doesNotContain("Warehouse / MCP ⚙", "warehouse/update", "another/stock", "warehouse/stock");
            return actions("{\"tool\":\"warehouse/stock\"}");
        });

        assertThat(planner.execute(context("""
            {"allowedTools":["lookup"],"mcpRegistrations":["Warehouse / MCP ⚙","MCP_MISSING"]}
            """)).getMessage()).contains("not allowed");
        assertThat(planner.execute(context("""
            {"mcpRegistrations":["Warehouse / MCP ⚙"]}
            """)).getMessage()).contains("not allowed");
        assertThat(planner.execute(context("""
            {"mcpRegistrations":["warehouse / mcp ⚙"]}
            """)).getMessage()).contains("not allowed");
        verify(mcp, never()).callTool(eq("warehouse/stock"), any());
        verify(mcp, times(2)).listToolsForServer("warehouse");
        verify(mcp, never()).listToolsForServer("another");
        assertThat(output.getAll()).contains("Ignoring mcpRegistrations entry 'MCP_MISSING'");
    }

    @Test
    void missingMcpRegistrationDoesNotOpenAutonomousCatalog() {
        var mcp = mock(MCPClientService.class);
        ReflectionTestUtils.setField(planner, "mcpClientService", mcp);
        when(mcp.getRegisteredServers()).thenReturn(List.of("warehouse"));
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest request = call.getArgument(0);
            assertThat(request.getUserPrompt()).doesNotContain("lookup: Inventory lookup");
            return "{\"isComplete\":true,\"finalAnswer\":\"No tools selected\"}";
        });

        assertThat(planner.execute(context("{\"mcpRegistrations\":[\"MCP_MISSING\"]}")).getMessage())
                .isEqualTo("No tools selected");
        verify(mcp, never()).listToolsForServer(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"A", "S"})
    void rejectsMcpRegistrationEvenAlongsideAnAllowedExternalTool(String status, CapturedOutput output) {
        var mcp = mock(MCPClientService.class);
        ReflectionTestUtils.setField(planner, "mcpClientService", mcp);
        var registration = new MCPToolDescriptor("MCP_WAREHOUSE", "Server registration", Map.of(), "MCP");
        var stock = new MCPToolDescriptor("warehouse/stock", "Stock lookup", Map.of(), "MCP_EXTERNAL");
        if ("A".equals(status)) {
            when(registry.getTool("MCP_WAREHOUSE")).thenReturn(registration);
        } else {
            when(registry.getStepOnlyTool("MCP_WAREHOUSE")).thenReturn(registration);
        }
        when(registry.getTool("warehouse/stock")).thenReturn(stock);
        when(mcp.isChatToolAllowed("warehouse", stock)).thenReturn(true);
        var ctx = context("{\"allowedTools\":[\"MCP_WAREHOUSE\",\"warehouse/stock\"]}");

        assertThat(planner.execute(ctx).getMessage()).contains("not allowed or unavailable", "MCP_WAREHOUSE");
        assertThat(output.getAll()).contains("Configured tool 'MCP_WAREHOUSE': missing or blocked tool type");
        verifyNoInteractions(ai, factory, tool);
        verify(mcp, never()).callTool(any(), any());
    }

    @Test
    void promptMentionOfMcpRegistrationDoesNotEnableTools() {
        var registration = new MCPToolDescriptor("MCP_WAREHOUSE", "Server registration", Map.of(), "MCP");
        when(registry.getTool("MCP_WAREHOUSE")).thenReturn(registration);
        var lookup = registry.getTool("lookup");
        when(registry.listTools()).thenReturn(List.of(registration, lookup));
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest request = call.getArgument(0);
            assertThat(request.getUserPrompt()).doesNotContain("lookup: Inventory lookup", "MCP_WAREHOUSE: Server registration");
            return "{\"isComplete\":true,\"finalAnswer\":\"No tools selected\"}";
        });
        var ctx = context("{\"userPrompt\":\"Use MCP_WAREHOUSE.\"}");
        ctx.getKnowledge().setType(QueryType.AGENTIC);
        ctx.getKnowledge().setName("inventory-agent");

        assertThat(planner.execute(ctx).getMessage()).isEqualTo("No tools selected");
        verifyNoInteractions(knowledge, factory, tool);
    }

    @Test
    void onlyExactToolTakesTheCatalogSlot(CapturedOutput output) {
        ReflectionTestUtils.setField(planner, "maxTools", 1);
        var other = new MCPToolDescriptor("inventory", "Inventory request", Map.of(), "TOOL");
        var lookup = registry.getTool("lookup");
        when(registry.listTools()).thenReturn(List.of(other, lookup));
        var entry = new Knowledge();
        entry.setType(QueryType.TOOL);
        when(knowledge.GetByName("lookup")).thenReturn(entry);
        when(factory.getExecuter(entry)).thenReturn(tool);
        when(tool.getResponse(any())).thenReturn(new ChatResponse("Stock found"));
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest request = call.getArgument(0);
            assertThat(request.getUserPrompt()).contains("lookup: Inventory lookup").doesNotContain("inventory: Inventory request");
            return request.getUserPrompt().contains("Stock found") ? "{\"isComplete\":true,\"finalAnswer\":\"Found\"}" : actions(LOOKUP);
        });

        assertThat(planner.execute(context("{\"allowedTools\":[\"lookup\"]}")).getMessage()).isEqualTo("Found");
        assertThat(output.getAll()).contains("event=tool_invoked tool=lookup type=TOOL");
    }

    @ParameterizedTest
    @ValueSource(strings = {"*", "look*", "warehouse/*", "warehouse/st*", "*stock", "ware*house/*", "warehouse/**", "warehouse/*/stock"})
    void neverExpandsWildcardLikeNames(String pattern) {
        assertThat(planner.execute(context("{\"allowedTools\":[\"" + pattern + "\"]}")).getMessage())
                .contains("not allowed or unavailable");
        verifyNoInteractions(ai, factory, tool);
    }

    @Test
    void configuredPromptCannotDiscoverOrCallNamedMcpTool() {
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

        assertThat(planner.execute(ctx).getMessage()).contains("not allowed");
        verifyNoInteractions(mcp);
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
        ExecutionContext ctx = context("{\"systemPrompt\":\"Use inventory terminology\",\"allowedTools\":[\"lookup\"]}");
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
    void promptBudgetCanBeOverriddenIndependentlyByFlowItems() throws Exception {
        planner.setMaxPromptChars(3000);
        var ctx = context("{\"allowedTools\":[],\"maxPromptChars\":1000}");
        ctx.setUsersQuery("x".repeat(1500));
        when(ai.execute(any())).thenReturn("{\"isComplete\":true,\"finalAnswer\":\"Ready\"}");

        assertThat(planner.execute(ctx).getMessage()).contains("1000-character planning prompt limit");
        ctx.setCurrentFlowItem(mapper.readValue("{\"MaxPromptChars\":2000}", FlowItem.class).copy());
        assertThat(planner.execute(ctx).getMessage()).isEqualTo("Ready");
        ctx.setCurrentFlowItem(mapper.readValue("{\"MaxPromptChars\":1200}", FlowItem.class).copy());
        assertThat(planner.executeStream(ctx).blockLast(Duration.ofSeconds(5)))
                .contains("1200-character planning prompt limit");
        verify(ai, times(1)).execute(any());
    }

    @Test
    void hostPromptBudgetAppliesWithoutOverrideAndRejectsInvalidOverrides() throws Exception {
        planner.setMaxPromptChars(1000);
        var ctx = context("{\"allowedTools\":[]}");
        ctx.setUsersQuery("x".repeat(1500));

        assertThat(planner.execute(ctx).getMessage()).contains("1000-character planning prompt limit");
        ctx.setCurrentFlowItem(mapper.readValue("{\"MaxPromptChars\":\"800\"}", FlowItem.class));
        assertThat(planner.execute(ctx).getMessage()).contains("FlowItem MaxPromptChars must be an integer");
        assertThat(planner.execute(context("{\"maxPromptChars\":1001}")).getMessage())
                .contains("Knowledge maxPromptChars must be an integer from 1 to 1000");
        verifyNoInteractions(ai);
    }

    @Test
    void rejectsToolEvidenceThatWouldExceedTheNormalizedPromptLimit() {
        var ctx = context("{\"allowedTools\":[\"lookup\"],\"maxPromptChars\":2000}");
        var lookup = new Knowledge();
        lookup.setType(QueryType.TOOL);
        when(knowledge.GetByName("lookup")).thenReturn(lookup);
        when(factory.getExecuter(lookup)).thenReturn(tool);
        when(tool.getResponse(any())).thenReturn(new ChatResponse("<!".repeat(700)));
        when(ai.execute(any())).thenReturn(actions(LOOKUP));

        assertThat(planner.execute(ctx).getMessage())
                .contains("Tool evidence exceeds the 2000-character planning prompt limit");
        verify(tool).getResponse(any());
        verify(ai).execute(any());
    }

    @Test
    void scopesDatabaseLookupsAndDoesNotRegenerateAnIdenticalSuccessfulLookup() {
        var ctx = context("{\"allowedTools\":[\"RDS_DB\"]}");
        ctx.setUsersQuery("Perform market readiness analysis for this formula");
        ctx.setVariables(mapper.createObjectNode().put("frm_id", "123"));
        var kb = new Knowledge();
        kb.setName("RDS_DB");
        kb.setType(QueryType.DATABASE);
        var descriptor = new MCPToolDescriptor("RDS_DB", "Formula data", Map.of(), "DATABASE");
        var db = mock(DatabaseStep.class);
        when(registry.listTools()).thenReturn(List.of(descriptor));
        when(registry.getTool("RDS_DB")).thenReturn(descriptor);
        when(knowledge.GetByName("RDS_DB")).thenReturn(kb);
        when(factory.getExecuter(kb)).thenReturn(db);
        var questions = new java.util.ArrayList<String>();
        var ingredients = mapper.createArrayNode();
        for (int i = 1; i <= 61; i++) {
            ingredients.addObject().put("trade_name", "Ingredient " + i + " ".repeat(260)).put("proportion", i);
        }
        when(db.getResponseForLookup(any(), any())).thenAnswer(call -> {
            ExecutionContext child = call.getArgument(0);
            questions.add(child.getUsersQuery());
            assertThat(child.getRequest().getQuery()).isEqualTo(child.getUsersQuery());
            assertThat(child.getVariables().path("frm_id").asText()).isEqualTo("123");
            assertThat(child.getVariables().has("lookupQuestion")).isFalse();
            if (questions.size() == 1) {
                var empty = new ChatResponse();
                empty.setData(mapper.createArrayNode());
                return empty;
            }
            var rows = new ChatResponse();
            rows.setData(ingredients);
            return rows;
        });
        String product = actions("""
            {"tool":"RDS_DB","arguments":{"lookupQuestion":"Retrieve product name and market"}}
            """);
        when(ai.execute(any())).thenAnswer(call -> {
            LLMRequest request = call.getArgument(0);
            assertThat(request.getUserPrompt()).contains("lookupQuestion");
            return product;
        }).thenAnswer(call -> {
            LLMRequest request = call.getArgument(0);
            assertThat(request.getUserPrompt()).contains("Lookup returned zero rows", "Do not infer missing values");
            return product;
        }).thenReturn(actions("""
            {"tool":"RDS_DB","arguments":{"lookupQuestion":"Retrieve raw material trade names and proportions"}}
            """)).thenAnswer(call -> {
                LLMRequest request = call.getArgument(0);
                assertThat(request.getUserPrompt()).containsOnlyOnce(ingredients.toString());
                return "{\"isComplete\":true,\"finalAnswer\":\"Ready\"}";
            });

        assertThat(planner.execute(ctx).getMessage()).isEqualTo("Ready");
        assertThat(questions).containsExactly("Retrieve product name and market",
                "Retrieve raw material trade names and proportions");
        verify(db, never()).getResponse(any(), any());
    }

    @Test
    void streamsDatabaseMilestonesBeforeSourceFinishesAndKeepsThemOutOfAnswer() {
        var ctx = context("{}");
        ctx.setKnowledge(AgenticPlanner.defaultKnowledge(List.of("database-source")));
        ctx.setVariables(mapper.createObjectNode().put("frm_id", "2559364").put("semanticSearch", "ignored"));
        var kb = new Knowledge();
        kb.setName("database-source");
        kb.setType(QueryType.DATABASE);
        var db = mock(DatabaseStep.class);
        when(registry.getTool(kb.getName())).thenReturn(new MCPToolDescriptor(kb.getName(), "", Map.of(), "DATABASE"));
        when(knowledge.GetByName(kb.getName())).thenReturn(kb);
        when(factory.getExecuter(kb)).thenReturn(db);
        var seen = new CountDownLatch(1);
        when(db.getResponse(any(), any())).thenAnswer(call -> {
            ExecutionContext child = call.getArgument(0);
            assertThat(child.getVariables().path("frm_id").asText()).isEqualTo("2559364");
            assertThat(child.getVariables().has("semanticSearch")).isFalse();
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
    void deadlineReturnsEvenIfPlanningDoesNotFinish(CapturedOutput output) {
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
                assertThat(output.getAll()).contains("mode=sync stage=deadline", "mode=stream stage=deadline");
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