package org.symphonykernel.mcp;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.symphonykernel.Knowledge;
import org.symphonykernel.QueryType;
import org.symphonykernel.core.IknowledgeBase;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;

class MCPClientServiceTest {
    private final MCPClientService service = new MCPClientService();

    @Test
    void parsesOnlyExactAgenticMcpRoutes() {
        assertThat(MCPClientService.serverForQualifiedTool("Warehouse-1/stock_v2.0")).isEqualTo("Warehouse-1");
        String maxSegment = "a".repeat(128);
        assertThat(MCPClientService.serverForQualifiedTool(maxSegment + "/" + maxSegment)).isEqualTo(maxSegment);
        assertThat(MCPClientService.serverForQualifiedTool(null)).isNull();
        for (String name : List.of("warehouse", "/stock", "warehouse/", "warehouse/stock/extra", "warehouse/*",
                " warehouse/stock", "warehouse/stock\n", "Warehouse EU/stock", maxSegment + "a/stock",
                "warehouse/" + maxSegment + "a")) {
            assertThat(MCPClientService.serverForQualifiedTool(name)).as("route %s", name).isNull();
        }
        assertThat(MCPClientService.isAgenticServerName("Warehouse-1")).isTrue();
        assertThat(MCPClientService.isAgenticServerName("Warehouse-1/stock")).isFalse();
    }

        @Test
        @SuppressWarnings("unchecked")
        void disablingKnowledgeHidesDiscoveredToolsAndBlocksCachedClientsWithoutAffectingHostServers() {
        var repository = mock(IknowledgeBase.class);
        var properties = new MCPClientProperties();
        var host = new MCPClientProperties.ServerConfig();
        host.setName("host");
        host.setUrl("https://example.test/host");
        properties.setServers(List.of(host));
        var knowledge = new Knowledge();
        knowledge.setName("registration");
        knowledge.setType(QueryType.MCP);
        knowledge.setData("{\"mcpServers\":{\"remote\":{\"url\":\"https://example.test/remote\"}}}");
        when(repository.getActiveKnowledgeDescriptions()).thenReturn(Map.of("registration", "MCP registration"));
        when(repository.GetByName("registration")).thenReturn(knowledge);
        var registry = new MCPToolRegistry();
        var mapper = new ObjectMapper();
        ReflectionTestUtils.setField(registry, "knowledgeBase", repository);
        ReflectionTestUtils.setField(registry, "objectMapper", mapper);
        ReflectionTestUtils.setField(service, "toolRegistry", registry);
        ReflectionTestUtils.setField(service, "knowledgeBase", repository);
        ReflectionTestUtils.setField(service, "objectMapper", mapper);
        ReflectionTestUtils.setField(service, "clientProperties", properties);
        ReflectionTestUtils.setField(service, "lazyConnect", true);
        service.reloadRegistrations();

        var client = mock(McpSyncClient.class);
        ((Map<String, McpSyncClient>) ReflectionTestUtils.getField(service, "clients")).put("remote", client);
        when(client.listTools()).thenReturn(new McpSchema.ListToolsResult(List.of(
            new McpSchema.Tool("lookup", "Lookup", null, null, null, null, null)), null));
        service.registerDiscoveredTools("remote", client);
        registry.registerExternalTool(new MCPToolDescriptor("host/lookup", "Host lookup", Map.of(), "MCP_EXTERNAL"));
        assertThat(registry.getRegistry()).containsKeys("registration", "remote/lookup", "host/lookup");

        when(repository.getActiveKnowledgeDescriptions()).thenReturn(Map.of());
        when(repository.GetByName("registration")).thenReturn(null);
        assertThat(registry.getRegistry()).containsOnlyKeys("host/lookup");
        assertThat(registry.getTool("remote/lookup")).isNull();
        assertThat(service.getRegisteredServers()).containsExactly("host");
        assertThatThrownBy(() -> service.callTool("remote/lookup", Map.of()))
            .isInstanceOfSatisfying(MCPClientService.ToolCallFailure.class, failure ->
                assertThat(failure.getKind()).isEqualTo(MCPClientService.ToolCallFailure.Kind.NOT_CONNECTED));
        verify(client, never()).callTool(org.mockito.ArgumentMatchers.any(McpSchema.CallToolRequest.class));
        }

        @Test
        @SuppressWarnings("unchecked")
        void approvedDispatchRejectsChangedRouteCredentialsReferenceAndToolSchema() {
        var server = new MCPClientProperties.ServerConfig();
        server.setUrl("https://example.test/demo");
        server.setAuthKeyRef("demo_KEY");
        ((Map<String, MCPClientProperties.ServerConfig>) ReflectionTestUtils.getField(service, "configuredServers"))
            .put("demo", server);
        var client = mock(McpSyncClient.class);
        ((Map<String, McpSyncClient>) ReflectionTestUtils.getField(service, "clients")).put("demo", client);
        ReflectionTestUtils.setField(service, "objectMapper", new ObjectMapper());
        var registry = discoveryRegistry(new MCPClientProperties());
        String tool = "demo/create_product";
        when(registry.getTool(tool)).thenReturn(new MCPToolDescriptor(tool, "Create", Map.of("type", "object"), "MCP_EXTERNAL"));
        String approval = service.approvalDestination(tool);
        assertThat(approval).matches("[a-f0-9]{64}");

        server.setUrl("https://other.example.test/demo");
        assertThatThrownBy(() -> service.callApprovedTool(tool, Map.of(), approval))
            .isInstanceOfSatisfying(MCPClientService.ToolCallFailure.class, failure ->
                assertThat(failure.getKind()).isEqualTo(MCPClientService.ToolCallFailure.Kind.DESTINATION_UNVERIFIED));
        server.setUrl("https://example.test/demo");
        server.setAuthKeyRef("OTHER_TENANT_KEY");
        assertThatThrownBy(() -> service.callApprovedTool(tool, Map.of(), approval)).hasMessageContaining("changed");
        server.setAuthKeyRef("demo_KEY");
        when(registry.getTool(tool)).thenReturn(new MCPToolDescriptor(tool, "Create",
            Map.of("type", "object", "required", List.of("name")), "MCP_EXTERNAL"));
        assertThatThrownBy(() -> service.callApprovedTool(tool, Map.of(), approval)).hasMessageContaining("changed");
        verifyNoInteractions(client);
        }

    @Test
    @SuppressWarnings("unchecked")
    void distinguishesMcpErrorResultFromCallFailureWithoutExposingRemoteText() {
        var client = mock(McpSyncClient.class);
        ((Map<String, McpSyncClient>) ReflectionTestUtils.getField(service, "clients")).put("demo", client);
        when(client.callTool(org.mockito.ArgumentMatchers.any(McpSchema.CallToolRequest.class)))
                .thenReturn(new McpSchema.CallToolResult(List.of(new McpSchema.TextContent("private result")), true))
                .thenThrow(new IllegalStateException("private transport detail"));

        assertThatThrownBy(() -> service.callTool("demo/create_product", Map.of()))
                .isInstanceOfSatisfying(MCPClientService.ToolCallFailure.class, failure -> {
                    assertThat(failure.getKind()).isEqualTo(MCPClientService.ToolCallFailure.Kind.TOOL_REPORTED_ERROR);
                    assertThat(failure.getMessage()).doesNotContain("private result");
                    assertThat(failure.getRemoteDetail()).isNull();
                    assertThat(failure.getStreamDetail()).isNull();
                });
        assertThatThrownBy(() -> service.callTool("demo/create_product", Map.of()))
                .isInstanceOfSatisfying(MCPClientService.ToolCallFailure.class, failure -> {
                    assertThat(failure.getKind()).isEqualTo(MCPClientService.ToolCallFailure.Kind.CALL_FAILED);
                    assertThat(failure.getMessage()).doesNotContain("private transport detail");
                });
    }

    @Test
        @SuppressWarnings("unchecked")
        void capturesBoundedSingleLineRemoteErrorDetailsOnlyWhenEnabled() {
        var properties = new MCPClientProperties();
        properties.setLogToolErrorDetails(true);
        discoveryRegistry(properties);
        var client = mock(McpSyncClient.class);
        ((Map<String, McpSyncClient>) ReflectionTestUtils.getField(service, "clients")).put("demo", client);
        when(client.callTool(org.mockito.ArgumentMatchers.any(McpSchema.CallToolRequest.class)))
            .thenReturn(new McpSchema.CallToolResult(List.of(new McpSchema.TextContent(
                "Product already exists\r\n" + "x".repeat(2500) + "omitted")), true));

        assertThatThrownBy(() -> service.callTool("demo/create_product", Map.of()))
            .isInstanceOfSatisfying(MCPClientService.ToolCallFailure.class, failure -> {
                assertThat(failure.getRemoteDetail()).startsWith("Product already exists  ").endsWith("…")
                    .hasSize(2001).doesNotContain("\r", "\n", "omitted");
                assertThat(failure.getMessage()).doesNotContain("Product already exists");
                    assertThat(failure.getStreamDetail()).isNull();
            });

        properties.setLogToolErrorDetails(false);
        properties.setStreamToolErrorDetails(true);
        assertThatThrownBy(() -> service.callTool("demo/create_product", Map.of()))
                .isInstanceOfSatisfying(MCPClientService.ToolCallFailure.class, failure -> {
                    assertThat(failure.getStreamDetail()).startsWith("Product already exists").hasSize(2001);
                    assertThat(failure.getRemoteDetail()).isNull();
                });
        }

        @Test
    void resolvesCredentialByServerThenSkillAndHonorsExplicitReference() {
        var environment = new MockEnvironment()
                .withProperty("api_key_sample_tool", "server-key")
                .withProperty("SAMPLE_SKILL_API_KEY", "skill-key")
                .withProperty("CUSTOM_KEY", "explicit-key");
        ReflectionTestUtils.setField(service, "environment", environment);
        var server = new MCPClientProperties.ServerConfig();
        server.setName("sample-tool");
        server.setSkillName("sample.skill");
        server.setAuthType("bearerToken");
        assertThat(service.resolveAuthKey(server)).isEqualTo("server-key");
        environment.setProperty("api_key_sample_tool", "  ");
        assertThat(service.resolveAuthKey(server)).isEqualTo("skill-key");
        environment.setProperty("API_KEY_SAMPLE_TOOL", "uppercase-key");
        assertThat(service.resolveAuthKey(server)).isEqualTo("uppercase-key");
        server.setAuthKeyRef("CUSTOM_KEY");
        assertThat(service.resolveAuthKey(server)).isEqualTo("explicit-key");
        server.setAuthKeyRef("NO_TEST_MCP_CREDENTIAL_45F0");
        assertThat(service.resolveAuthKey(server)).isNull();
        server.setAuthKey("legacy-key");
        assertThat(service.resolveAuthKey(server)).isEqualTo("legacy-key");
        server.setAuthType("none");
        assertThat(service.resolveAuthKey(server)).isNull();
    }

    @Test
    void discoveryRejectsPaginationBeyondTheConfiguredLimit() {
        var properties = new MCPClientProperties();
        properties.setMaxToolDiscoveryPages(1);
        var registry = discoveryRegistry(properties);
        var client = mock(McpSyncClient.class);
        var tool = new McpSchema.Tool("example", "An example tool", null, null, null, null, null);
        when(client.listTools()).thenReturn(new McpSchema.ListToolsResult(List.of(tool), "next"));

        assertThatThrownBy(() -> service.registerDiscoveredTools("test", client))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("page limit");
        verify(client, never()).listTools("next");
        verifyNoInteractions(registry);
    }

    @Test
    void discoveryRejectsRepeatedCursorsAndInvalidDeadlines() {
        var properties = new MCPClientProperties();
        assertThatThrownBy(() -> properties.setRequestTimeout(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties.setInitializationTimeout(Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        var registry = discoveryRegistry(properties);
        var client = mock(McpSyncClient.class);
        var page = new McpSchema.ListToolsResult(List.of(), "next");
        when(client.listTools()).thenReturn(page);
        when(client.listTools("next")).thenReturn(page);

        assertThatThrownBy(() -> service.registerDiscoveredTools("test", client))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("repeated cursor");
        verifyNoInteractions(registry);
    }

    private MCPToolRegistry discoveryRegistry(MCPClientProperties properties) {
        var registry = mock(MCPToolRegistry.class);
        ReflectionTestUtils.setField(service, "clientProperties", properties);
        ReflectionTestUtils.setField(service, "toolRegistry", registry);
        return registry;
    }

    @Test
    void streamableIsTheDefaultAndExplicitOverridesWin() {
        MCPClientProperties.ServerConfig server = new MCPClientProperties.ServerConfig();
        assertThat(service.resolveTransportMode(server)).isEqualTo("streamable");
        ReflectionTestUtils.setField(service, "transportMode", " SSE ");
        assertThat(service.resolveTransportMode(server)).isEqualTo("sse");
        server.setTransport("auto");
        assertThat(service.resolveTransportMode(server)).isEqualTo("auto");
    }

    @Test
    void nestedRegistrationUsesMatchingKeyOrFirstEntryAndRespectsNameOverride() throws Exception {
        var config = new ObjectMapper().readTree("""
                {"mcpServers":{"fallback":{},"inventory":{"name":"inventory-demo"}}}
                """);

        assertThat(MCPClientService.resolveServerName("inventory", config)).isEqualTo("inventory-demo");
        assertThat(MCPClientService.resolveServerName("other", config)).isEqualTo("fallback");
        assertThat(MCPClientService.resolveServerNames("other", config)).containsExactly("fallback", "inventory-demo");
    }
}