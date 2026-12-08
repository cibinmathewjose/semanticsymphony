# Symphony AI - Developer Documentation

## Table of Contents
1. [Project Overview](#project-overview)
2. [Architecture](#architecture)
3. [Getting Started](#getting-started)
4. [Core Components](#core-components)
5. [Workflow and Execution Flow](#workflow-and-execution-flow)
6. [Configuration](#configuration)
7. [Key Classes and Interfaces](#key-classes-and-interfaces)
8. [Step Types](#step-types)
9. [Plugin System](#plugin-system)
10. [Development Guidelines](#development-guidelines)
11. [API Reference](#api-reference)

---

## Project Overview

**Symphony AI** is an intelligent chat agentic framework built on Spring AI and Spring Boot. It provides a comprehensive solution for building sophisticated AI-driven applications with support for multiple data sources, knowledge bases, agentic workflows, and the Model Context Protocol (MCP).

### Key Features
- **Agentic AI Framework**: ReAct-style autonomous planning and execution via Spring AI
- **Multi-Step Workflows**: Execute complex workflows with 12+ step types (SQL, REST, GraphQL, Agentic, Database, Email, Document, WebSearch, HumanInLoop, and more)
- **MCP Protocol Support**: Expose Symphony steps as MCP tools and consume external MCP servers
- **Knowledge Graph Integration**: Build and query knowledge graphs
- **Vector Search Support**: Azure AI Search integration for semantic intent matching
- **Plugin System**: Extensible plugin architecture
- **Session Management**: Track and manage user sessions
- **Stream Processing**: Reactive streams for real-time response handling
- **Multiple AI Providers**: Azure OpenAI and Anthropic via Spring AI
- **Document Processing**: PDF, DOCX, Excel, images (including scanned/OCR)
- **Email Notifications**: SMTP-based email with template resolution
- **Web Search**: Bing, Google, and SerpAPI integration
- **Human-in-the-Loop**: Pause workflows for user input
- **Database Intelligence**: Natural language to SQL with schema introspection

### Technology Stack
- **Java**: JDK 17+
- **Framework**: Spring Boot 3.4.2
- **Core Dependencies**:
  - Spring AI 1.1.2 (Azure OpenAI, Anthropic, MCP)
  - Azure AI Search 11.8.0
  - Jackson for JSON processing
  - Reactor for reactive programming
  - Redis for caching
  - Apache POI 5.4.1 for document processing
  - Apache PDFBox 3.0.4 for PDF handling
  - Apache Velocity 2.4.1 for template engine

---

## Architecture

### High-Level Architecture

```
┌─────────────────────────────────────────────────────────────┐
│                    Client Application                        │
├─────────────────────────────────────────────────────────────┤
│                      Chat Request API                        │
├─────────────────────────────────────────────────────────────┤
│                   Agent (Request Router)                     │
├──────────────────────┬──────────────────────────────────────┤
│  KnowledgeGraph      │   ExecutionContext Manager            │
│  Builder             │                                       │
├──────────────────────┼──────────────────────────────────────┤
│         Symphony (Orchestrator)                             │
├──────────────────────────────────────────────────────────────┤
│  ┌────────┬────────┬────────┬────────┬──────────┬──────────┐ │
│  │ REST   │ SQL    │GraphQL │ Plugin │ Agentic  │ Database │ │
│  │ Step   │ Step   │ Step   │ Step   │ Step     │ Step     │ │
│  ├────────┼────────┼────────┼────────┼──────────┼──────────┤ │
│  │ Email  │Document│WebSearch│Velocity│HumanIn  │  Auth    │ │
│  │ Step   │ Step   │ Step   │ Step   │LoopStep │  Step    │ │
│  └────────┴────────┴────────┴────────┴──────────┴──────────┘ │
├──────────────────────────────────────────────────────────────┤
│            MCP Server / MCP Client Integration               │
├──────────────────────────────────────────────────────────────┤
│          AI Client (Azure OpenAI / Anthropic via Spring AI)  │
├──────────────────────────────────────────────────────────────┤
│           Knowledge Base & Vector Search Services            │
└─────────────────────────────────────────────────────────────┘
```

### Layered Architecture

1. **Presentation Layer**: REST APIs and Chat interfaces
2. **Service Layer**: Agent, KnowledgeGraphBuilder, Symphony orchestrator
3. **Execution Layer**: Various Step implementations
4. **Integration Layer**: AI services, database connectors, external APIs
5. **Data Layer**: Knowledge base, session storage, Redis cache

---

## Getting Started

### Prerequisites
- JDK 17 or higher
- Maven 3.8.1 or higher
- Azure credentials (if using Azure services)
- OpenAI API keys (if using OpenAI services)

### Build and Install

```bash
# Clone the repository
git clone https://github.com/cibinmathewjose/semanticsymphony.git
cd semanticsymphony

# Build with Maven
mvn clean install

# Run tests
mvn test

# Build JAR
mvn package
```

### Maven Dependency

Symphony AI is published on **Maven Central**. Add to your `pom.xml`:

```xml
<dependency>
    <groupId>org.symphonykernel</groupId>
    <artifactId>symphony-ai</artifactId>
    <version>0.1.0</version>
</dependency>
```

No additional repository configuration is needed — Maven Central is used by default.

---

## Core Components

### 1. ChatRequest
**Package**: `org.symphonykernel`

Represents an incoming chat request from a client.

**Key Properties**:
- `key`: Unique request identifier
- `query`: User's question or command
- `user`: User identifier
- `session`: Session identifier
- `conversationId`: Conversation identifier
- `payload`: Additional data payload
- `contextInfo`: Map of context-specific information
- `httpHeaderProvider`: HTTP headers provider

**Usage**:
```java
ChatRequest request = new ChatRequest();
request.setQuery("What is the weather?");
request.setUser("user123");
request.setSession("session456");
```

### 2. ChatResponse
**Package**: `org.symphonykernel`

Represents the response generated by the framework.

**Key Properties**:
- `requestId`: Identifier of the original request
- `message`: Response message
- `messageType`: Type of message (text, structured, etc.)
- `statusCode`: HTTP status code
- `node`: ArrayNode containing response data

**Usage**:
```java
ChatResponse response = new ChatResponse("Generated response");
response.setRequestId("req123");
response.setStatusCode("200");
```

### 3. ExecutionContext
**Package**: `org.symphonykernel`

Encapsulates the complete execution context for processing.

**Key Properties**:
- `header`: HTTP header provider
- `variables`: JsonNode containing execution variables
- `kb`: Associated Knowledge base
- `name`: Execution context name
- `modelName`: AI model name to use
- `usersQuery`: Original user query
- `convert`: Flag for JSON conversion
- `chatHistory`: Chat history for multi-turn conversations
- `resolvedValues`: Map of resolved values during execution

**Key Methods**:
```java
public JsonNode getVariables()
public void setVariables(JsonNode variables)
public Knowledge getKnowledge()
public void setKnowledge(Knowledge kb)
public Map<String, JsonNode> getResolvedValues()
```

### 4. Knowledge
**Package**: `org.symphonykernel`

Represents a knowledge entity in the knowledge base.

**Key Properties**:
- `name`: Name of the knowledge
- `description`: Human-readable description
- `type`: QueryType (SQL, REST, GraphQL, etc.)
- `params`: Parameter definitions
- `data`: Knowledge configuration or workflow definition
- `card`: Visual card representation
- `url`: Associated URL
- `tools`: Associated tools
- `systemPrompt`: System prompt for AI processing

### 5. Agent
**Package**: `org.symphonykernel.ai`

Main service for processing chat requests.

**Key Methods**:
```java
public ChatResponse process(ChatRequest request)
public Flux<String> streamProcess(ChatRequest request)
public ChatResponse getAsyncResults(String requestId)
public ChatResponse processFollowUp(String requestId, String query)
```

### 6. KnowledgeGraphBuilder
**Package**: `org.symphonykernel.ai`

Builds execution contexts and manages the knowledge graph.

**Responsibilities**:
- Create execution contexts from chat requests
- Identify intent and parameters
- Build knowledge graphs
- Generate responses

### 7. Symphony (Orchestrator)
**Package**: `org.symphonykernel.steps`

Main orchestrator for executing workflows.

**Key Responsibilities**:
- Parse flow definitions
- Execute flow items in order
- Handle step results and transformations
- Generate final responses

**Key Methods**:
```java
public ChatResponse getResponse(ExecutionContext ctx)
public Flux<String> getResponseStream(ExecutionContext ctx)
public JsonNode executeQueryByName(ExecutionContext context)
```

---

## Workflow and Execution Flow

### Request Processing Flow

```
1. ChatRequest arrives at Agent
2. Agent calls KnowledgeGraphBuilder.prepareContext()
3. ExecutionContext is created with:
   - User query analysis
   - Parameter extraction
   - Knowledge base lookup
4. Symphony orchestrator receives ExecutionContext
5. FlowJson is parsed from Knowledge.data
6. Each FlowItem is processed sequentially:
   - Variable resolution
   - Transformation
   - Step execution
   - Result storage
7. Final response is built from resolved values
8. ChatResponse is returned to client
```

### Flow Execution Details

Each Flow is defined as JSON with the following structure:

```json
{
  "id": "workflow-name",
  "items": [
    {
      "id": "step-1",
      "type": "REST|SQL|GraphQL|Plugin|Velocity",
      "config": { ... step-specific configuration ... }
    }
  ],
  "output": "expression to select final output"
}
```

### Reactive Processing

The framework uses Project Reactor for asynchronous stream processing:

```java
// Stream responses
Flux<String> response = agent.streamProcess(request);
response.subscribe(
    data -> System.out.println("Received: " + data),
    error -> System.err.println("Error: " + error),
    () -> System.out.println("Completed")
);
```

---

## Configuration

### Application Properties

Key configuration properties in `application.properties`:

```properties
# Azure OpenAI Configuration
client.symphonykernel.azureopenaikey=${AZURE_OPENAI_API_KEY}
client.symphonykernel.azureopenaiendpoint=${AZURE_OPENAI_ENDPOINT}
client.symphonykernel.azureopenaideploymentname=gpt-4o

# Vector Intent Matching
symphony.intent.vector.enabled=true
symphony.intent.vector.similarity-threshold=0.78
symphony.intent.vector.top-k=3
spring.ai.azure.openai.embedding.options.deployment-name=text-embedding-ada-002

# MCP Server (Expose Symphony steps as tools)
symphony.mcp.server.enabled=false
# spring.ai.mcp.server.name=symphony-kernel
# spring.ai.mcp.server.version=1.0.0

# MCP Client (Connect to external MCP servers)
symphony.mcp.client.enabled=false
# symphony.mcp.client.servers[0].name=example-server
# symphony.mcp.client.servers[0].url=http://localhost:3001

# Agentic Configuration
symphony.agentic.max-iterations=10

# Database Configuration (per-database)
# symphony.db.<dbname>.url=
# symphony.db.<dbname>.username=
# symphony.db.<dbname>.password=
# symphony.db.<dbname>.driver-class-name=

# Document Processing
# symphony.document.allowed-hosts=documents.example.com
# symphony.document.follow-redirects=false
# symphony.document.vision-model=
symphony.document.chunk-size=4000
symphony.document.chunk-overlap=200
symphony.document.scanned-text-threshold=50
symphony.document.pdf-image-dpi=150

# Web Search
# symphony.websearch.foundry.endpoint=${FOUNDRY_WEBSEARCH_ENDPOINT:}
# symphony.websearch.foundry.deployment=${FOUNDRY_WEBSEARCH_DEPLOYMENT:}
# symphony.websearch.foundry.api-key=${FOUNDRY_WEBSEARCH_API_KEY:}

# Email (Spring Mail)
spring.mail.host=smtp.example.com
spring.mail.port=587
spring.mail.username=your-email@example.com
spring.mail.password=your-password
spring.mail.properties.mail.smtp.auth=true
spring.mail.properties.mail.smtp.starttls.enable=true

# Redis Configuration
spring.redis.host=${REDIS_HOST}
spring.redis.port=${REDIS_PORT}
```

### Persisted Vector Intent Matching

Routing uses `VectorIntentMatcher`. With vector intent enabled, its default implementation keeps Knowledge embeddings in memory only. To share and retain them across restarts, use a configured snapshot table in the application's Oracle `DataSource`. Intent and SQL-column vectors can share a table:

```properties
symphony.intent.vector.enabled=true
symphony.intent.vector.database.enabled=true
symphony.intent.vector.database.model-revision=your-embedding-model-v1
symphony.intent.vector.database.table=${SYMPHONY_INTENT_VECTOR_DATABASE_TABLE}
symphony.intent.vector.database.catalog=default
symphony.intent.vector.database.writer=true
# Optional defaults:
# symphony.intent.vector.database.refresh-seconds=300
# symphony.intent.vector.database.max-age-minutes=2880
```

Create the snapshot table before enabling either database-backed vector feature. Set `SYMPHONY_INTENT_VECTOR_DATABASE_TABLE` for intent matching and `SYMPHONY_DATABASE_VECTOR_TABLE` for SQL-column indexing (enabled by a nonblank `symphony.database.vector.knowledge`). Neither table setting has a library default. Startup logs an error and fails if an enabled feature cannot access its table. Readers need `SELECT`; writers also need `INSERT` and `UPDATE`. An accessible but empty table is valid.

Set `writer=true` on a publishing instance; other instances can leave it `false` (the default) and poll for snapshots every 30 seconds. The intent writer reconciles at startup and periodically, embedding only new or changed descriptions; it uses the effective active Knowledge catalog, including YAML entries. Replicas sharing a catalog must use the same catalog identifier and embedding model revision. Use different catalog identifiers for different environments or catalogs sharing a table, and change `model-revision` when changing the embedding model. No `VECTOR` column or change to the Knowledge tables is required.

Only embeddings and change-detection metadata are persisted. Ranking runs in memory against the restored snapshot and excludes entries missing from the active catalog or whose descriptions have changed. If no usable snapshot or match is available, routing continues with its existing model matching fallback. Explicit `Key:` routing is unchanged.

### Spring Boot Auto-Configuration

The framework provides auto-configuration through `SymphonyKernelAutoConfiguration`:

**Key Configuration Classes**:
1. `AzureOpenAiConfig`: Azure OpenAI service setup
2. `VelocityEngineConfig`: Velocity template engine
3. `AzureAISearchConnectionProperties`: Vector search configuration
4. `DBConnectionProperties`: Multi-database connections
5. `RedisConnectionProperties`: Cache configuration
6. `SymphonyConfig`: Agent mode configuration (autonomous, thread pool, cache TTL)
7. `MCPServerConfig`: MCP server setup
8. `MCPClientProperties`: MCP client configuration
9. `SharePointConfig`: SharePoint integration setup

---

## Key Classes and Interfaces

### Core Interfaces

#### IStep
Defines the contract for all step implementations.

```java
public interface IStep {
    ChatResponse getResponse(ExecutionContext context);
    Flux<String> getResponseStream(ExecutionContext context);
    JsonNode executeQueryByName(ExecutionContext context);
}
```

#### IAIClient
Interface for AI service clients.

```java
public interface IAIClient {
    // Methods for AI operations
}
```

#### IknowledgeBase
Interface for knowledge base operations.

```java
public interface IknowledgeBase {
    Knowledge GetByName(String name);
    // Other knowledge base operations
}
```

#### IPluginLoader
Interface for dynamic plugin loading.

```java
public interface IPluginLoader {
    // Plugin loading methods
}
```

#### IUserSessionBase
Interface for session management.

```java
public interface IUserSessionBase {
    // Session management methods
}
```

### BaseStep
Abstract base class for all step implementations.

```java
public abstract class BaseStep implements IStep {
    protected ObjectMapper objectMapper;
    protected IknowledgeBase knowledgeBase;
    protected IUserSessionBase sessionBase;
    
    public Flux<String> getResponseStream(ExecutionContext ctx)
    public JsonNode executeQueryByName(ExecutionContext context)
    public void saveStepData(ExecutionContext context, JsonNode data)
}
```

---

## Step Types

The framework supports multiple step types for different operations:

### 1. RESTStep
**Class**: `org.symphonykernel.steps.RESTStep`

Executes REST API calls.

**Configuration**:
```json
{
  "type": "REST",
  "method": "GET|POST|PUT|DELETE",
  "url": "https://api.example.com/endpoint",
  "headers": { ... },
  "body": "request body or template",
  "timeout": 30000
}
```

### 2. SqlStep
**Class**: `org.symphonykernel.steps.SqlStep`

Executes SQL queries.

**Configuration**:
```json
{
  "type": "SQL",
  "dataSource": "primary|secondary",
  "query": "SELECT * FROM table WHERE id = ?",
  "params": ["param1", "param2"]
}
```

### 3. GraphQLStep
**Class**: `org.symphonykernel.steps.GraphQLStep`

Executes GraphQL queries.

**Configuration**:
```json
{
  "type": "GraphQL",
  "endpoint": "https://api.example.com/graphql",
  "query": "{ query definition }",
  "variables": { ... }
}
```

### 4. PluginStep
**Class**: `org.symphonykernel.steps.PluginStep`

Loads and executes plugins.

**Configuration**:
```json
{
  "type": "Plugin",
  "pluginName": "plugin-name",
  "function": "function-name",
  "parameters": { ... }
}
```

### 5. VelocityStep
**Class**: `org.symphonykernel.steps.VelocityStep`

Processes templates using Velocity.

**Configuration**:
```json
{
  "type": "Velocity",
  "template": "Template content with $variables"
}
```

### 6. ToolStep
**Class**: `org.symphonykernel.steps.ToolStep`

Executes semantic kernel tools.

### 7. FileStep
**Class**: `org.symphonykernel.steps.FileStep`

Handles file operations (PDF extraction, document parsing).

### 8. AgenticStep
**Class**: `org.symphonykernel.steps.AgenticStep`

Plans with explicitly allowed tools only. To enable tools when no per-agent list or registration selection is configured, set `symphony.agentic.read-only-tools` to a comma-separated list of exact, case-sensitive names. A blank or omitted host list grants no tools:

```properties
# Tool grants for agents without their own tool or registration selection
symphony.agentic.read-only-tools=inventory-lookup,warehouse/get-stock
# Exclude write-capable tools from agentic execution
symphony.agentic.write-tools=update-inventory,warehouse/adjust-stock
symphony.agentic.max-iterations=10
symphony.agentic.max-actions=12
symphony.agentic.timeout=PT60S
symphony.agentic.max-prompt-chars=64000
```

Optional Knowledge `data` (a JSON string):
```json
{
  "allowedTools": ["inventory-lookup"],
  "systemPrompt": "Call inventory-lookup using the SKU. Return the SKU and available quantity as JSON. If there is no result, say so.",
  "userPrompt": "Check stock for the product in the request.",
  "timeout": "PT90S",
  "maxIterations": 4
}
```

`allowedTools` takes precedence over the host list. An empty array disables tools. Local Knowledge names are nonblank, exact, and case-sensitive; punctuation such as `*` and `/` is literal, never a wildcard or a grant to another tool. External MCP tools use `server/tool`. An exact local `A` or `S` entry takes precedence over an external tool with the same name. Use the `allowedTools` array for names containing commas or leading or trailing whitespace, since the host list splits on commas and trims entries. Unavailable or blocked entries in `allowedTools` fail before planning.

For `DATABASE` tools, tell the agent to send a standalone `lookupQuestion` naming the specific rows and fields to retrieve. For example, request product name and market in one lookup and raw-material trade names and proportions in another. Scoped calls use that question directly for SQL generation rather than rewriting the overall chat request. Within a planning segment, an identical successful lookup (same tool and arguments) is not executed again. Calls without `lookupQuestion` retain the original question behavior.

The iterative planner includes complete tool results instead of clipping each result. Set `symphony.agentic.max-prompt-chars` in the host's Spring configuration to change the default and ceiling (64,000; accepted range: 1–1,000,000). Set `"maxPromptChars": 48000` in an AGENTIC Knowledge entry's `DATA`, or `"MaxPromptChars": 32000` on an individual Symphony flow item. The flow item takes precedence over Knowledge; both overrides must be positive integers no greater than the host ceiling. The limit applies to the assembled planner user prompt, not the system instructions, model output, or the model's token context window. If required tool evidence cannot fit, the planner stops rather than passing a partial result to the model. Database row limits and the size limit on clarification-only checkpoints still apply independently.

In Cornerstone, `GetByName` returns executable `A` (active) or `S` (step-only) knowledge with its effective status. Either status is valid for an explicitly granted local agentic tool and is rechecked before invocation. Only `A` entries participate in user-question routing and ordinary tool discovery. A DB `D` disables the entry; a missing or unsupported DB status can fall back to YAML. Cached MCP connections are blocked when their Cornerstone registration is no longer active. MCP workflow tool specifications published at startup may still appear in the protocol's tool list until restart, but invocation checks the current status.

Use `mcpRegistrations` to discover external tools from active `MCP` Knowledge registrations. To combine database and MCP tools, list each callable tool in `allowedTools`:

```json
{
  "allowedTools": ["RDS_DB", "mcp-demo/lookup"],
  "mcpRegistrations": ["MCP_DEMO"]
}
```

Each registration entry is an exact, case-sensitive Knowledge name, not a runtime server name or URL. Registrations can help discover tools but never grant access. `mcpRegistrations` without `allowedTools` grants no tools and does not use the host list. Approval-required tools still need exact names in both Knowledge arrays and both host lists.

`MCP` Knowledge registrations are not callable. Listing one in `allowedTools` fails before planning, even when other listed tools are valid. Put registration names in `mcpRegistrations` and grant each callable external tool separately. Configured prompts, chat text, history, payloads, and remote skill documents cannot grant tools. Selected tools must still pass the write, blocked-type, MCP eligibility, catalog-size, and schema checks. `maxIterations` can only lower the host cap.

For a declarative public API tool, register active `REST` Knowledge with a fixed HTTPS `url`, argument schemas in `params`, and `PublicReadOnly: true`, `Method: GET`, and `IncludeRequestBody: false` in its REST `data` template. `UrlParams` must be a query suffix (for example `?q={{$query}}`); the framework percent-encodes each substituted scalar and does not forward caller headers or follow redirects. `HeaderTemplate` is static in this mode. `ResultSelectors` can select a top-level key, and `ResultFields` can project the selected object or each object in an array. Review the endpoint to ensure that GET is read-only, and use only trusted definitions. Legacy REST definitions remain usable directly and in Symphony workflows, but must opt into this mode before an agent can call them.

Use plain English in `systemPrompt` to describe which tools to call, how to pass results to the next call, and how to present the final answer. The Knowledge system prompt is the fallback. The optional `userPrompt` supplies a configured task in addition to the actual user question. When Symphony references that Knowledge entry, its flow item can override these prompts with `SystemPrompt` and `UserPrompt`; its mapped inputs are provided separately as data.

Planning uses the request's model. The displayed catalog is enforced at dispatch, and every action in a batch must pass JSON Schema validation before any run. Schemas containing references are not supported. Local tools use their registered parameter schema; tools without one take no arguments. Earlier results can be used as evidence by later actions, but each child request gets its own validated input and payload.

Local tools are treated as read-only unless listed in `symphony.agentic.write-tools`, explicitly marked non-read-only, or of a blocked type. The write list takes precedence over both `read-only-tools` and `allowedTools`. Remove the old `verified-local-read-only-tools` property and list any write-capable tools before deploying; the planner cannot infer side effects. Use read-only credentials where possible. External MCP tools still have to pass the server's existing read-only chat eligibility checks, and the write list can exclude them by their qualified names. Nested agents, workflow delegation, authentication, email, and other blocked types remain unavailable. **Writes remain outside `AGENTIC`:** put them in an explicit Symphony workflow with a `HUMANLOOP` step and an explicit approval check before the write.

Sync and streaming save the same successful final result. Streaming emits tool start/completion/failure notices and the final answer, not model reasoning. The total execution timeout is selected in this order: Symphony flow-item `Timeout`, Agentic Knowledge data `timeout`, then `symphony.agentic.timeout` (default `PT60S`). Use a positive ISO-8601 duration up to one hour, such as `PT90S` or `PT2M`. An override can be shorter or longer than the default. The timer covers queueing, discovery, planning, and tool calls; it does not reset after progress. It does not change action or iteration limits. A downstream client that ignores cancellation may still finish an in-flight call, so configure downstream timeouts as well.

#### Troubleshooting agent runs

Look for `Agentic` warnings with the request ID. The `stage` and `reason` identify failures such as invalid agent settings, tools excluded from the catalog, invalid model plans, schema violations, dispatch failures, unavailable default sources, or deadlines. A tool or source warning can occur even when the overall request succeeds with other evidence.

For catalog selection, iteration budgets, model queue/call timing, tool timing, and terminal outcomes, temporarily set `logging.level.org.symphonykernel.agentic.AgenticPlanner=DEBUG`. The planner logs identifiers and operational metadata, not prompts, arguments, results, or raw exception messages.

To verify which configured tools ran, search INFO logs for `event=tool_invoked` and the relevant request IDs. This records attempted invocations after guard checks, not merely discovered tools or successful outcomes.

#### Remote agent skills

Add `skills` to the registered `AGENTIC` entry's `data`. A Symphony agent step uses the skills on its referenced entry. For example:

```json
{
  "skills": ["tavily.com/agent-setup/SKILL.md"],
  "allowedTools": ["tavily/tavily_search"],
  "systemPrompt": "Call tavily/tavily_search to find relevant sources, then cite them."
}
```

Approve each exact URL in host configuration after reviewing its contents. A URL without a scheme is treated as HTTPS:

```properties
symphony.agentic.skills.allowed-urls=https://tavily.com/agent-setup/SKILL.md
```

With an allowlist configured, Symphony downloads each referenced, approved URL once at startup and logs `Agent skill documents READY` or `NOT_READY` for each agent with skills. Fetches accept only a direct HTTPS `200` with Markdown or plain text, up to 16 KiB per document, with a five-second timeout. There are at most four URLs per agent and 24 approved URLs per host. Redirects are not followed; if the vendor redirects, review and configure the final Markdown URL explicitly. Restart after changing URLs or to reload a document. Agents with missing or invalid skills fail before planning; other agents remain available.

Skills supply planning guidance. They do not execute setup commands, install packages, fetch linked files, or configure credentials or tools. Register the Tavily tool separately through the host's supported tool configuration and list its exact qualified name in `allowedTools`. The existing read-only and argument-schema checks still apply. The skill readiness log confirms document loading, not Tavily connectivity or tool readiness.

An active `MCP` Knowledge definition can register a server declaratively (`data.serverType: mcp`, `data.url`, and optional transport and auth settings). With `authType` set to `bearerToken`, `apiKeyHeader`, or `apiKeyQuery`, the client checks an explicit `authKeyRef` if supplied; otherwise it tries `api_key_<name>`, `API_KEY_<NAME>`, and `<NAME>_API_KEY` using the registered server name, then an optional `data.skillName`. Hyphens and dots in names become underscores. Values are read from Spring properties or the environment. Without a key the client does not connect. Never store new credentials in Knowledge; a skill document or user message cannot choose which secret is read.

#### Agent clarification and resume

Set `allowClarification: true` in the `data` of a directly matched `AGENTIC` entry. For example:

```json
{
  "allowClarification": true,
  "allowedTools": ["RDS_DB"],
  "systemPrompt": "If the formula number is missing, ask for it using the clarification outcome. Once it is provided, call RDS_DB with formulaNumber and answer the original question using the result."
}
```

Register `RDS_DB` with the `formulaNumber` string parameter (Knowledge `params`: `{"formulaNumber":{"type":"string"}}`) before using this example. An empty parameter schema does not accept a formula number argument. A string preserves leading zeroes.

The agent can pause repeatedly within its request budget. Sync chat returns `PROCESSING` with an `AWAITING_INPUT` payload; streaming sends a `human_loop` event containing that payload and closes the stream. Send the answer as the next chat query from the same authenticated user and session. The reply is claimed once, before history routing. The same agent resumes the original question with the reply as data, previous tool evidence, and the remaining time, tool actions, and planning iterations. Waiting for the reply does not spend the execution budget; the pending-input store's separate TTL applies (five minutes by default). Tool restrictions and schema validation still apply.

This opt-in does not apply to dynamic fallback or agents nested in Symphony. Use an explicit `HUMANLOOP` step for Symphony workflows. The request-ID-only resume API is not supported for agent clarifications because it lacks user and session context.

For replicas that can receive replies on a different instance, use the [Redis-backed human-in-the-loop store](#redis-backed-human-in-the-loop-state) for both pending input and agent checkpoints.

The host property `symphony.agentic.max-pauses` (default `10`) sets the maximum number of pauses per request and the default for entries that omit `maxPauses`. To lower an individual agent's limit, set `maxPauses` in its Knowledge data to an integer from `1` through the host cap. Clarifications and tool approvals share this limit. Each pause uses a planning iteration, and the agent needs at least one more iteration to resume; raise the iteration limit as well if needed. The action and execution-time budgets still apply.

#### Approval-gated external MCP calls

Writes remain excluded from normal agent tool selection. For an intentional exception, list each exact `server/tool` in both host properties `symphony.agentic.write-tools` and `symphony.agentic.approval-tools`. On the directly matched Knowledge entry, enable `allowClarification`, set a suitable `maxPauses`, provide `allowedTools` for read-only selection, and list the exact approved candidates in `approvalTools`. Wildcards cannot grant approval eligibility. Do not mark write tools as read-only.

The model proposes one action at a time for these tools. Symphony sends the full JSON to the UI and waits for the request owner to reply `YES` to approve or `NO` to stop in the same session. The UI controls how to present the preview. Symphony does not truncate tool arguments or apply a separate size cap to tool-action plans, MCP approval previews, or MCP approval checkpoints. Tool schemas and limits imposed by the model provider, checkpoint storage, or MCP server still apply. The reply applies to the active checkpoint for the request, not a new tool call. A changed destination or missing approval prevents dispatch; each write sends the exact checkpointed arguments and needs its own approval. Business confirmations cannot authorize writes or override tool eligibility.

When tool arguments fail schema validation, the `validate-actions` warning logs the tool, expected fields and types, supplied fields and types, and failing schema rules and paths. These diagnostics omit argument values.

For troubleshooting, correlate `checkpoint_saved`, `checkpoint_claimed`, and `tool_invoked` by the original `requestId`. Enable `logging.level.org.symphonykernel.agentic.AgenticPlanner=DEBUG` for model timings, prompt sizes, action counts, and approved call timing. To record returned MCP error details as `remoteDetail` in operator warnings, set `symphony.mcp.client.log-tool-error-details=true` and restart.

Independently, set `symphony.mcp.client.stream-tool-error-details=true` and restart to include MCP tool error details in agentic chat streams. Approved call failures include the details in the terminal error; read-only call failures report them as progress without changing workflow recovery. Synchronous responses remain generic. Both flags default to `false`. Details use returned text (or structured content when no text is returned), are single-line, and are limited to 2,000 characters plus a truncation marker. Remote errors can echo confidential inputs or secrets. Enable streaming only when the server's errors are appropriate for all affected chat users; enable logging only with restricted logs.

#### Default Knowledge routing

```properties
symphony.ai.default-knowledge=inventory-database,web-search,product-docs-search
```

Use exact names of local Knowledge entries with status `A` or `S`, not type names. Chat routing first resumes pending workflow input, then classifies ordinary questions against prior turns for the same user and session. A confirmed follow-up first tries to answer from history alone. If history is insufficient or the attempt fails, the router rewrites the follow-up as a standalone question using those prior turns. Matching and execution use the rewritten question with the existing request context; chat history retains the original user text. If the router cannot resolve the reference, it asks the user to restate the request instead of guessing a workflow. Explicit `Key:` queries bypass follow-up classification. New, uncertain, and successfully rewritten questions go to registered Knowledge matching. On a miss, `symphony.ai.autonomous=true` selects dynamic agent planning; otherwise, the configured default list is used. With autonomy off and no defaults, an unmatched question has no route. SQL and MCP remain available as registered Knowledge, not as automatic fallbacks.

Generated answer text defaults to Markdown. To require a different format, explicitly specify it in the system prompt that generates the final answer (for example, “Return only a JSON object with these fields”). This does not change the chat event envelope, tool arguments, SQL, workflow data, or adaptive cards. Database row results expose a Markdown table for display while retaining the original JSON rows in the synchronous response data. The database system prompt guides SQL generation, not table presentation.

In both modes, the default runner executes the eligible configured sources with the same question and generates one answer from the available results. Logs still label that runner `default-agentic`; it does not let the model select tools.

Use read-only steps that can run directly from the question without additional variables, such as `DATABASE`, `WEBSEARCH`, and `AZURE_AI_SEARCH`. The list does not bypass tool restrictions: include these names in `symphony.agentic.read-only-tools` if set, and do not list write-capable entries as defaults. Nested `AGENTIC`, `SYMPHONY`, and external MCP tools are not valid defaults. Each name is attempted once, up to four at a time, within the agentic timeout. Keep the list within `symphony.agentic.max-actions` and the hard cap of 20. Failed or timed-out sources do not prevent synthesis from the others; if none returns usable evidence, the request fails without asking the model to guess.

Only configure defaults appropriate for every caller who can reach this fallback. Each source receives the question, including public web search if enabled, and bounded excerpts of the results are sent to the configured language model.

### 9. DatabaseStep
**Class**: `org.symphonykernel.steps.DatabaseStep`

Intelligent database querying with natural language to SQL conversion.

To show generated SQL in streaming progress, set `symphony.database.stream-query=true` in the host application's Spring configuration and restart. The default is `false`. When enabled, SQL that passes the step's read-only check is sent as a status update before each execution attempt, not as final answer content. Enable only in trusted environments: every caller who can stream an applicable database step can see query literals and schema identifiers.

**Configuration**:
```json
{
  "dbname": "mydb",
  "maxRows": 100
}
```

Set the Knowledge type to `DATABASE` and store the object above as its data JSON.

**Features**:
- Schema introspection (tables, views, columns)
- LLM-generated SQL from natural language
- Multi-database support (Oracle, SQL Server, MySQL, PostgreSQL)
- Read-only query enforcement (prevents INSERT/UPDATE/DELETE/DROP)
- Configurable per-database JDBC connections

#### JSON-backed database knowledge

Supply structured values in the `DATABASE` knowledge's data JSON. Host applications can resolve their own references before passing the data to Symphony; the database step does not fetch named documents:

```json
{
  "dbname": "salesdb",
  "sqlDialect": "PostgreSQL",
  "dbMetadata": {"schemas":{"SALES":{"tables":{"ORDERS":{"columns":{"number":["ID"],"varchar":["STATUS"]}}}}}},
  "cannedQueries": [{"intent":"List order statuses","sql_query":"SELECT DISTINCT status FROM SALES.ORDERS"}],
  "nlsMappings": {"coreFallbackTables":["SALES.ORDERS"]},
  "maxRows": 100
}
```

| Data field | Content |
|---|---|
| `dbMetadata` | Catalog object with a nonempty `schemas` object. A schema can also have a `views` object with the same shape as `tables`. |
| `cannedQueries` | Optional array of examples. The step uses examples as guidance; it does not execute them directly. |
| `nlsMappings` | Optional object with `domainSynonyms`, `defaultColumnMappings`, `stopWords`, or `coreFallbackTables`. These guide object selection and generation; they do not extend the catalog scope. |

With `dbMetadata` set, an unresolved or invalid catalog fails before the target connection is opened. Neither generation nor retries use JDBC schema introspection. Optional `schemas`, `tables`, and `views` narrow the JSON scope; use qualified names when an object name is ambiguous. SQL still executes against the configured connection, and generated queries must reference in-scope, schema-qualified tables or views. Omit both optional fields to run without examples or mappings; invalid optional values are skipped. Omit all three fields to use JDBC introspection.

When the catalog loads, relationships and canned SQL examples are checked against the configured table and view scope. Warnings identify the relationship or example by its position and list out-of-scope objects. Invalid examples and out-of-scope relationships are left out of prompts; they do not prevent the catalog from loading.

JSON `defaultColumnMappings` and `coreFallbackTables` are checked at catalog load. Shared friendly names are checked when fetched for a request. Out-of-scope tables or views and undeclared columns are logged at `WARN` and skipped. If the shared provider returns a list, that list remains authoritative even when all its entries are rejected; the step does not fall back to JSON column mappings.

In the `DATABASE` knowledge data, set `"continueOnCatalogValidationFailure": true` to return an empty result with a “query was not executed” message if the last attempt still fails catalog validation. The default is `false`, which returns an error after retries. Neither mode sends rejected SQL to JDBC or suppresses JDBC errors or independent read-only checks.

Catalog validation logs the rejection reason and any out-of-scope objects at `WARN`. Temporarily set `logging.level.org.symphonykernel.steps.db.JsonSqlCatalog=DEBUG` to include the rejected SQL and parser diagnostics. Enable this only for troubleshooting in restricted logs because SQL literals may contain sensitive values.

`DatabaseStep` logs generated JDBC attempts at `INFO`, including SQL, request ID, elapsed time, and either returned row count or the JDBC error message, SQL state, and vendor code. Row values are omitted by default. For troubleshooting in restricted logs, `symphony.database.log-result-preview=true` adds up to three rows within a 2,000-character JSON preview budget. SQL, JDBC error messages, and previews may contain sensitive values.

Retired field names are rejected so a stale catalog configuration cannot silently switch to JDBC discovery.

#### Custom prompt providers

To override Symphony templates or register application-specific prompts and JSON documents, add a Spring component that extends [`FileContentProvider`](src/main/java/org/symphonykernel/providers/FileContentProvider.java). Mark it `@Primary` and place it in a package scanned by the host application. Call `super.initialize()` first to preserve the built-in templates, then publish the merged map:

```java
import java.io.IOException;
import java.util.HashMap;

import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import org.symphonykernel.providers.FileContentProvider;

@Component
@Primary
public class CustomPromptProvider extends FileContentProvider {
    @Override
    @PostConstruct
    public void initialize() throws IOException {
        super.initialize();
        var prompts = new HashMap<>(getPromptsContentMap());
        prompts.put(FOLLOWUP_PROMPT, loadFileContent("app-prompts/followup.text"));
        prompts.put("SALES_CATALOG", loadFileContent("app-prompts/sales-catalog.json"));
        prompts.put("ORDER_SUMMARY", loadFileContent("app-prompts/order-summary.text"));
        setPromptsContentMap(prompts);
    }
}
```

Place those resources under the host application's classpath resource root, or load the same key/content pairs from an application-owned configuration store. To support refresh, build a fresh map from the original defaults and current store values, then replace the map rather than mutating the published instance. This also removes deleted custom keys.

- **Override a built-in template:** use the inherited key constant for the template, such as `FOLLOWUP_PROMPT` or `MATCH_KNOWLEDGE_PROMPT`. Preserve the relevant placeholders from the original [templates](src/main/resources/prompts) (for example, `{{$DATA_SET}}` and `{{$CTX_VAR}}` for follow-up). The existing `prepare…Prompt()` methods still perform substitution.
- **Supply database documents:** register the JSON with names such as `SALES_CATALOG`; `DatabaseStep` resolves the configured keys. This extends generation context but does not replace the step's built-in SQL prompts. Use the Knowledge system prompt for extra domain instructions.
- **Supply prompts to other steps:** inject `FileContentProvider` into a custom step and call `findNamedContent(key)` with an application-configured key. It returns raw content or `null` if absent, so the step must handle missing content and perform any required substitution. Registering a key does not make existing steps use it automatically; use each built-in step's supported prompt configuration or have the consuming step explicitly look it up.

### 10. AuthenticationStep
**Class**: `org.symphonykernel.steps.AuthenticationStep`

OAuth2/token acquisition for downstream API calls.

**Configuration**:
```json
{
  "type": "Authentication",
  "tokenEndpoint": "https://auth.example.com/token",
  "clientId": "your-client-id",
  "clientSecret": "${contextInfo.clientSecret}",
  "headerName": "Authorization"
}
```

### 11. EmailStep
**Class**: `org.symphonykernel.steps.EmailStep`

Sends emails with template resolution via Spring Mail.

**Configuration**:
```json
{
  "type": "Email",
  "to": ["user@example.com"],
  "cc": [],
  "bcc": [],
  "subject": "Report for {{reportName}}",
  "body": "<h1>Hello {{userName}}</h1><p>Your report is ready.</p>",
  "html": true
}
```

**Features**:
- Per-step SMTP configuration
- Template placeholder resolution (`{{key}}` syntax)
- TO, CC, BCC support
- HTML and plain text modes

### 12. DocumentStep
**Class**: `org.symphonykernel.steps.DocumentStep`

**Supported formats:** PDF (digital, scanned and mixed), Word (`.docx`, `.doc`), Excel (`.xlsx`, `.xls`), text (including CSV, JSON and XML), JPEG, PNG, BMP, GIF, and multipage TIFF. WebP requires an installed ImageIO decoder. Unsupported or encrypted files fail explicitly. Excel uses cached formula values; formulas are not recalculated. PDF vision fallback is per page and only applies to pages with insufficient extractable text; it does not perform OCR on every digital page.

**Required migration:** Set `symphony.document.allowed-hosts` to a comma-separated list of exact, trusted document hostnames. The list is empty by default. Only HTTPS on the default port or 443 is accepted, and caller request headers are not forwarded. Redirects are off by default. Set `symphony.document.follow-redirects=true` to follow up to five redirects; each destination must independently pass the same HTTPS and hostname checks. Use a short-lived signed download URL when authorization is needed. Only allow storage hosts you control, enforce outbound network policy, and avoid logging signed links in callers.

`variables.url` overrides the Knowledge URL. The system prompt comes from Knowledge JSON `SystemPrompt`, then the Knowledge system prompt, then the built-in default. The user prompt comes from `variables.userPrompt`, then Knowledge JSON `UserPrompt`, then the chat question. Set `symphony.document.vision-model` to a configured vision-capable alias if the request model cannot handle PNG inputs. Documents and rendered pages are sent to the configured AI provider; review your data-handling policy before enabling this step.

Processing is limited to 20 MiB per download, 50 PDF pages or image frames, 12 megapixels per rendered/decoded page, 8 MiB per encoded PNG, 128,000 extracted characters and 64 chunks. Page transcription and chunk extraction run sequentially per document; `parallel-threads` is no longer used. Streaming emits the final answer after preparation.

### 13. WebSearchStep
**Class**: `org.symphonykernel.steps.WebSearchStep`

`WEBSEARCH` uses the [Foundry Models Responses API](https://learn.microsoft.com/azure/foundry/openai/how-to/web-search) with hosted `web_search` (Web IQ). No persistent agent, Bing key, or second LLM call is required.

1. Use an Azure OpenAI deployment that supports the tool and verify that Web Search isn't blocked in your subscription. Set `symphony.websearch.foundry.endpoint` to the resource origin (for example, `https://your-resource.openai.azure.com`) and `symphony.websearch.foundry.deployment` to the deployment name.
2. For Entra authentication, expose a cached Azure SDK `TokenCredential` (such as managed identity) as a Spring bean named `foundryWebSearchCredential`, and grant it inference permissions on the Azure OpenAI resource. The step requests `https://ai.azure.com/.default`. Without this bean, configure `symphony.websearch.foundry.api-key` from a secret store. Credentials and endpoint are never read from workflow data.
3. Keep existing knowledge entries of type `WEBSEARCH`. Remove legacy `provider`, `count`, and Google/Bing/SerpApi key settings; they are ignored. Optional `SystemPrompt` in the Knowledge data JSON is passed as supplemental instructions. `variables.query` takes precedence over the user's query.

The step always returns one item with `query`, `summary`, and `sources` (deduplicated `title`/`url` citations), or an `errors` item. Streaming emits the same JSON array in one chunk after completion. Update consumers that expect `results`, snippets, or token deltas, and display citation links with the answer. Review [Web IQ terms](https://www.microsoft.com/en-us/webiq/webiq-legal), billing, and the data boundary before enabling this step for user queries or sending internal data to it.

### 14. HumanInLoopStep
**Class**: `org.symphonykernel.steps.HumanInLoopStep`

Pauses workflow execution for user input.

**Configuration**:
```json
{
  "type": "HumanInLoop",
  "question": "Please confirm the action for {{itemName}}:",
  "options": ["Approve", "Reject", "Modify"],
  "timeout": 300000,
  "defaultOption": "Reject"
}
```

**Features**:
- Question with `{{placeholder}}` resolution
- Multiple choice options
- Timeout handling with default values
- Pauses the workflow and resumes it on a later request without keeping a worker or stream open

#### Redis-backed human-in-the-loop state

For multi-instance deployments or deployments where a reply must survive an application restart, use a shared Redis store instead of the default process-local pending-input store. Persisting a checkpoint alone is not enough: another instance also needs the pending question, the user/session lookup, and a way to claim the reply once. This applies to both Symphony `HUMANLOOP` steps and directly matched `AGENTIC` clarifications.

Use the [Cornerstone `RedisHumanInLoopStore`](../elc-cornerstone_copilot/src/main/java/com/elc/cs/core/RedisHumanInLoopStore.java) and its [Redis adapter](../elc-cornerstone_copilot/src/main/java/com/elc/cs/core/SharedRedisState.java) as reference implementations. In a Symphony host app, register one Spring bean as `@Primary` that implements both `HumanInLoopStateStore` and `WorkflowCheckpointStore`. Keep pending input and its checkpoint together in Redis; do not store process-local futures or hold a connection open while waiting.

- **Ownership:** Index pending requests by user and chat session. Verify both against the authenticated request before claiming a reply. Resume agent clarifications through authenticated chat, not a request-ID-only endpoint.
- **Single-use replies:** Give each pause a generation ID and atomically compare and update the Redis record when claiming an answer. Reject stale generations and duplicate claims so concurrent replies cannot resume the same checkpoint twice.
- **Expiry:** Set a TTL on the pending record and its session index. Preserve the remaining TTL on updates. The reply window is separate from the agent's active execution budget; a late reply cannot resume an expired checkpoint.
- **Deployment:** Point all replicas at the same Redis service and use a namespace unique to the deployment. Keep session records in a shared store as well so any replica can verify ownership. Restrict Redis access and use TLS and encryption at rest where supported because checkpoints may contain workflow data. Surviving Redis restarts also depends on the Redis persistence configuration.

Cornerstone exposes these host-specific settings; they are not Symphony library defaults:

```properties
copilot.redis-state.human-loop-enabled=true
copilot.redis-state.human-loop-ttl=PT5M
copilot.redis-state.namespace=cornerstone-copilot
```

When switching stores, let existing pauses finish or expire before rollout; pending inputs in the previous store are not migrated automatically. Verify the setup by pausing on one replica, replying on a second, and checking that a concurrent duplicate does not resume the checkpoint again.

---

## MCP (Model Context Protocol) Integration

Symphony AI supports the [Model Context Protocol](https://modelcontextprotocol.io/) for tool interoperability.

### MCP Server (Expose Symphony as tools)

External agents (e.g., Claude Desktop, Cursor, other MCP clients) can discover and call Symphony knowledge steps as MCP tools.

**Enable**:
```properties
symphony.mcp.server.enabled=true
spring.ai.mcp.server.name=symphony-kernel
spring.ai.mcp.server.version=1.0.0
```

**How it works**: `MCPServerConfig` registers all knowledge base entries as MCP tools via SSE transport. External agents can then discover and invoke them.

### MCP Client (Consume external MCP servers)

Symphony can connect to external MCP servers and use their tools within workflows and agentic planning.

**Enable**:
```properties
symphony.mcp.client.enabled=true
symphony.mcp.client.servers[0].name=example-server
symphony.mcp.client.servers[0].url=http://localhost:3001
```

Streamable HTTP is the default. Set `symphony.mcp.client.transport=sse` for a legacy default, or
`auto` to try legacy SSE before Streamable HTTP. A per-server `transport` overrides the global choice
in Spring configuration or in flat and nested MCP knowledge registrations.

Register multiple Spring servers by using successive indexes, or list multiple entries under `mcpServers`
in one MCP knowledge document. Register an `MCP` knowledge entry to make discovery available through
chat routing. It can scope discovery to a named server, to its nested `mcpServers` entries, or to all
registered servers with `{"discover":true}`. The model uses qualified tool IDs across multiple servers,
so two servers can expose the same tool name. An unreachable server does not block the remaining catalog.

The model answers capability questions from discovery without executing tools. For a live lookup it
can call one eligible tool per turn. Automatic chat follow-ups use history only and do not rediscover or call MCP tools.
Tools marked read-only
by a trusted server are eligible. If the server omits annotations, operators can list verified read-only
tools using `symphony.mcp.client.servers[0].chat-read-only-tools[0]=lookup_example`, or
`"chatReadOnlyTools": ["lookup_example"]` in the server's knowledge configuration. Never list tools
that change state. Explicit `tool` and `arguments` payloads continue to use the direct dispatch path.

**Workflow steps:** Create an `MCP` knowledge entry with `{"name":"warehouse","tool":"get_stock"}`
where `warehouse` is a registered server. In the Symphony `Flow`, reference that knowledge entry with
`Name` and choose a `Key` such as `stock`. Its `Payload` can be `input` or a prior result key; use a
JSON object of tool arguments, or an object containing `arguments`. To let a workflow step choose an
eligible read-only tool from its catalog, omit `tool` from its knowledge configuration. Payload data
does not override the workflow's tool selection. Later stages can reuse the native result with `"Payload":"stock"` or
reference it in prompts as `{{$stock}}`. A `HUMANLOOP` stage can use the same data in its question;
after the reply, execution resumes with the earlier values and the reply under the human stage's key,
without repeating completed MCP calls. Workflow follow-ups can use persisted stage results.

**Key Classes**:
- `MCPClientService`: Connects to external MCP servers, discovers tools
- `MCPToolRegistry`: Central registry of all available tools (Symphony + external)
- `MCPToolDescriptor`: Tool metadata for registration

---

## Plugin System

### Creating Custom Plugins

Plugins extend the framework's functionality.

**Base Plugin Class**:
```java
package org.symphonykernel.plugins;

public class SamplePlugin {
    // Plugin methods
}
```

**Steps to Create a Plugin**:

1. Create a class in `org.symphonykernel.plugins` package
2. Implement plugin methods
3. Register in plugin configuration
4. Reference in flow definitions

**Example Plugin**:
```java
public class CustomPlugin {
    public String processData(String input) {
        // Custom business logic
        return processedData;
    }
    
    public JsonNode executeQuery(JsonNode params) {
        // Execute complex logic
        return result;
    }
}
```

**Using a Plugin in a Flow**:
```json
{
  "type": "Plugin",
  "pluginName": "CustomPlugin",
  "function": "processData",
  "parameters": {
    "input": "${variables.userInput}"
  }
}
```

---

## Development Guidelines

### Code Style and Standards

1. **Naming Conventions**:
   - Classes: PascalCase (e.g., `SymmetryHandler`)
   - Methods: camelCase (e.g., `processRequest`)
   - Constants: UPPER_SNAKE_CASE (e.g., `MAX_TIMEOUT`)
   - Variables: camelCase (e.g., `executionContext`)

2. **Logging**:
   - Use SLF4J via Logger
   - Log at appropriate levels: ERROR, WARN, INFO, DEBUG
   - Include meaningful context in log messages

   ```java
   private static final Logger logger = LoggerFactory.getLogger(ClassName.class);
   logger.info("Processing request with ID: {}", requestId);
   ```

3. **Exception Handling**:
   - Catch specific exceptions, not generic `Exception`
   - Log exceptions with full stack trace at appropriate level
   - Provide meaningful error messages to clients

4. **Documentation**:
   - Add JavaDoc comments to public classes and methods
   - Include `@author`, `@version`, `@since` tags
   - Document parameters, return values, and thrown exceptions

   ```java
   /**
    * Processes a chat request and generates a response.
    * 
    * @param request the chat request containing the query
    * @return a ChatResponse containing the generated response
    * @throws IllegalArgumentException if request is null
    */
   public ChatResponse process(ChatRequest request) {
       // implementation
   }
   ```

### Implementing a New Step Type

**Steps**:

1. Create a new class extending `BaseStep` in `org.symphonykernel.steps`
2. Implement required methods: `getResponse()`, `getResponseStream()`, `executeQueryByName()`
3. Add Spring `@Service` annotation
4. Inject required dependencies via `@Autowired`
5. Implement step-specific logic
6. Add proper error handling and logging

**Example New Step**:
```java
package org.symphonykernel.steps;

import org.springframework.stereotype.Service;
import org.symphonykernel.ChatResponse;
import org.symphonykernel.ExecutionContext;
import com.fasterxml.jackson.databind.JsonNode;

@Service("CustomStep")
public class CustomStep extends BaseStep {
    
    @Override
    public ChatResponse getResponse(ExecutionContext context) {
        try {
            // Extract configuration from context
            Knowledge kb = context.getKnowledge();
            JsonNode config = context.getVariables();
            
            // Execute custom logic
            ArrayNode results = processCustomLogic(config);
            
            // Return response
            ChatResponse response = new ChatResponse();
            response.setData(results);
            return response;
        } catch (Exception e) {
            logger.error("Error in CustomStep", e);
            return new ChatResponse("Error: " + e.getMessage());
        }
    }
    
    @Override
    public Flux<String> getResponseStream(ExecutionContext context) {
        return Flux.just(getResponse(context).getData().toString());
    }
    
    @Override
    public JsonNode executeQueryByName(ExecutionContext context) {
        return getResponse(context).getData();
    }
    
    private ArrayNode processCustomLogic(JsonNode config) {
        // Implementation
        return objectMapper.createArrayNode();
    }
}
```

### Testing

**Test Structure**:
- Place tests in `src/test/java` mirroring source structure
- Use JUnit 5 and Mockito for mocking
- Follow naming convention: `ClassNameTest`

**Example Test**:
```java
@ExtendWith(SpringExtension.class)
@SpringBootTest
public class AgentTest {
    
    @MockBean
    private KnowledgeGraphBuilder knowledgeGraphBuilder;
    
    @Autowired
    private Agent agent;
    
    @Test
    void testProcessRequest() {
        // Arrange
        ChatRequest request = new ChatRequest();
        request.setQuery("Test query");
        
        ChatResponse expectedResponse = new ChatResponse("Expected response");
        when(knowledgeGraphBuilder.process(request)).thenReturn(expectedResponse);
        
        // Act
        ChatResponse result = agent.process(request);
        
        // Assert
        assertEquals("Expected response", result.getMessage());
    }
}
```

---

## API Reference

### Agent API

#### Process Request (Synchronous)
```java
ChatResponse process(ChatRequest request)
```
**Parameters**:
- `request`: ChatRequest object

**Returns**: ChatResponse object

**Example**:
```java
ChatRequest request = new ChatRequest();
request.setQuery("What are the top products?");
request.setUser("user123");

ChatResponse response = agent.process(request);
System.out.println(response.getMessage());
```

#### Stream Response (Asynchronous)
```java
Flux<String> streamProcess(ChatRequest request)
```
**Parameters**:
- `request`: ChatRequest object

**Returns**: Flux of String (reactive stream)

**Example**:
```java
agent.streamProcess(request)
    .doOnNext(chunk -> System.out.print(chunk))
    .doOnError(error -> System.err.println("Error: " + error))
    .doOnComplete(() -> System.out.println("Done"))
    .subscribe();
```

#### Async Request Results
```java
ChatResponse getAsyncResults(String requestId)
```
**Parameters**:
- `requestId`: ID of the async request

**Returns**: ChatResponse object

#### Follow-up Question
```java
ChatResponse processFollowUp(String requestId, String query)
```
**Parameters**:
- `requestId`: ID of the original request
- `query`: Follow-up question

**Returns**: ChatResponse object

### Execution Context API

**Create Context**:
```java
ExecutionContext ctx = new ExecutionContext();
ctx.setVariables(inputJsonNode);
ctx.setKnowledge(knowledge);
ctx.setUsersQuery(userQuery);
```

**Access Values**:
```java
JsonNode variables = ctx.getVariables();
Knowledge kb = ctx.getKnowledge();
Map<String, JsonNode> resolved = ctx.getResolvedValues();
```

---

## Best Practices

1. **Error Handling**: Always wrap external API calls with try-catch blocks
2. **Logging**: Log important state changes and errors
3. **Performance**: Use Flux/Mono for long-running operations
4. **Configuration**: Externalize configuration to properties files
5. **Documentation**: Keep JavaDoc updated with changes
6. **Testing**: Maintain high test coverage (>80%)
7. **Resource Management**: Properly close database connections and streams
8. **Security**: Validate and sanitize user inputs

---

## Troubleshooting

### Common Issues

1. **Missing Configuration**: Ensure all required properties are set in `application.properties`
2. **Authentication Errors**: Verify API keys and credentials
3. **Connection Timeouts**: Check network connectivity and endpoint availability
4. **Step Execution Failures**: Review logs for detailed error messages
5. **JSON Processing Errors**: Validate JSON structure against expected schema

### Debug Mode

Enable debug logging:
```properties
logging.level.org.symphonykernel=DEBUG
logging.level.org.springframework.ai=DEBUG
```

---

## Contributing

Contributions are welcome! Please:
1. Fork the repository
2. Create a feature branch
3. Follow code style guidelines
4. Add tests for new features
5. Submit a pull request

## License

MIT License - See LICENSE file for details

## Support

For issues and questions:
- GitHub Issues: [Project Issues](https://github.com/cibinmathewjose/semanticsymphony/issues)
- Email: cibinjose@gmail.com

---

**Document Version**: 1.0  
**Last Updated**: March 2026  
**Maintained By**: Cibin Jose
