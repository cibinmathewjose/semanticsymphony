package org.symphonykernel.mcp;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.symphonykernel.Knowledge;
import org.symphonykernel.QueryType;
import org.symphonykernel.core.IknowledgeBase;
import org.symphonykernel.steps.RESTStep;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PostConstruct;

/**
 * Registry that discovers all Symphony knowledge entries and exposes them
 * as MCP-compatible tool descriptors. This enables any agentic framework
 * to discover and invoke Symphony steps via the MCP protocol.
 */
@Component
public class MCPToolRegistry {

    private static final Logger logger = LoggerFactory.getLogger(MCPToolRegistry.class);

    @Autowired
    private IknowledgeBase knowledgeBase;

    @Autowired
    private ObjectMapper objectMapper;

    /** Internal registry mapping tool names to descriptors. */
    private final ConcurrentHashMap<String, MCPToolDescriptor> toolRegistry = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ExternalTool> externalTools = new ConcurrentHashMap<>();

    private record ExternalTool(MCPToolDescriptor descriptor, BooleanSupplier available) { }

    /** Initializes the tool registry on application startup. */
    @PostConstruct
    public void init() {
        refreshRegistry();
    }

    /**
     * Scans all knowledge entries and builds MCP tool descriptors from them.
     */
    public void refreshRegistry() {
        toolRegistry.clear();
        Map<String, String> descriptions = activeDescriptions();
        if (descriptions.isEmpty()) {
            logger.warn("No knowledge descriptions found for MCP tool registry");
            return;
        }

        for (Map.Entry<String, String> entry : descriptions.entrySet()) {
            String name = entry.getKey();
            String description = entry.getValue();
            try {
                Knowledge kb = knowledgeBase.GetByName(name);
                if (kb != null && kb.isActive()) {
                    MCPToolDescriptor descriptor = buildToolDescriptor(kb, description);
                    toolRegistry.put(name, descriptor);
                }
            } catch (Exception e) {
                logger.warn("Failed to register tool for knowledge '{}': {}", name, e.getMessage());
            }
        }
        logger.info("MCP Tool Registry initialized with {} tools", toolRegistry.size());
    }

    private Map<String, String> activeDescriptions() {
        try {
            Map<String, String> descriptions = knowledgeBase.getActiveKnowledgeDescriptions();
            return descriptions == null ? Map.of() : descriptions;
        } catch (RuntimeException e) {
            logger.warn("Skipping MCP tool discovery because the Knowledge catalog is unavailable: {}", e.getMessage());
            return Map.of();
        }
    }

    /**
     * Returns all registered tool descriptors.
     *
     * @return list of all tool descriptors
     */
    public List<MCPToolDescriptor> listTools() {
        return new ArrayList<>(getRegistry().values());
    }

    /**
     * Returns a specific tool descriptor by name.
     *
     * @param name the tool name
     * @return the tool descriptor, or null if not found
     */
    public MCPToolDescriptor getTool(String name) {
        ExternalTool external = externalTools.get(name);
        if (external != null && external.available().getAsBoolean()) {
            return external.descriptor();
        }
        return localTool(name, false);
    }

    /** Resolves local Knowledge without letting a discovered MCP tool shadow it. */
    public MCPToolDescriptor getLocalTool(String name) {
        return localTool(name, true);
    }

    private MCPToolDescriptor localTool(String name, boolean includeStepOnly) {
        Knowledge kb = knowledgeBase.GetByName(name);
        if (kb == null || !(kb.isActive() || includeStepOnly && "S".equals(kb.getStatus()))) {
            return null;
        }
        MCPToolDescriptor cached = toolRegistry.get(name);
        return buildToolDescriptor(kb, !kb.isActive() || cached == null ? kb.getDesc() : cached.getDescription());
    }

    /** Resolves a step-only entry after an exact configured grant has been established. */
    public MCPToolDescriptor getStepOnlyTool(String name) {
        Knowledge kb = knowledgeBase.GetByName(name);
        return kb == null || !"S".equals(kb.getStatus()) ? null : buildToolDescriptor(kb, kb.getDesc());
    }

    /**
     * Returns the registry as an unmodifiable map.
     *
     * @return unmodifiable map of tool names to descriptors
     */
    public Map<String, MCPToolDescriptor> getRegistry() {
        Map<String, MCPToolDescriptor> available = new HashMap<>();
        Map<String, String> active = activeDescriptions();
        toolRegistry.keySet().removeIf(name -> !active.containsKey(name));
        active.forEach((name, description) -> {
            MCPToolDescriptor descriptor = toolRegistry.computeIfAbsent(name, key -> {
                Knowledge kb = knowledgeBase.GetByName(key);
                return kb == null || !kb.isActive() ? null : buildToolDescriptor(kb, description);
            });
            if (descriptor != null) available.put(name, descriptor);
        });
        Map<BooleanSupplier, Boolean> serverAvailability = new HashMap<>();
        externalTools.forEach((name, external) -> {
            if (serverAvailability.computeIfAbsent(external.available(), check -> check.getAsBoolean())) {
                available.put(name, external.descriptor());
            }
        });
        return Collections.unmodifiableMap(available);
    }

    /**
     * Registers an external (e.g. MCP client-discovered) tool into the registry.
     *
     * @param descriptor the tool descriptor to register
     */
    public void registerExternalTool(MCPToolDescriptor descriptor) {
        registerExternalTool(descriptor, () -> true);
    }

    void registerExternalTool(MCPToolDescriptor descriptor, BooleanSupplier available) {
        externalTools.put(descriptor.getName(), new ExternalTool(descriptor, available));
        logger.info("Registered external MCP tool: {}", descriptor.getName());
    }

    void clearExternalTools() {
        externalTools.clear();
    }

    private MCPToolDescriptor buildToolDescriptor(Knowledge kb, String description) {
        Map<String, Object> inputSchema = parseInputSchema(kb.getParams());
        String queryType = kb.getType() != null ? kb.getType().name() : "UNKNOWN";
        var descriptor = new MCPToolDescriptor(kb.getName(), description, inputSchema, queryType);
        if (kb.getType() == QueryType.REST) {
            descriptor.setReadOnlyHint(RESTStep.isPublicReadOnly(kb, objectMapper));
        }
        return descriptor;
    }

    private Map<String, Object> parseInputSchema(String params) {
        if (params == null || params.isBlank()) {
            return Collections.emptyMap();
        }
        try {
            JsonNode node = objectMapper.readTree(params);
            Map<String, Object> schema = new HashMap<>();
            schema.put("type", "object");
            if (node.isArray() && node.size() > 0) {
                node = node.get(0);
            }
            if (node.isObject()) {
                Map<String, Object> properties = objectMapper.convertValue(node, new TypeReference<Map<String, Object>>() {});
                schema.put("properties", properties);
            }
            return schema;
        } catch (Exception e) {
            logger.debug("Could not parse params as JSON schema for tool: {}", e.getMessage());
            return Collections.emptyMap();
        }
    }
}
