package org.symphonykernel.ai;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.azure.openai.AzureOpenAiChatOptions;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClient.ChatClientRequestSpec;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeTypeUtils;
import org.symphonykernel.LLMRequest;
import org.symphonykernel.config.AzureOpenAIConnectionProperties;
import org.symphonykernel.core.IAIClient;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * SpringAI implementation of the AI client interface.
 * <p>
 * This service provides AI capabilities using Spring AI's ChatModel for
 * processing text prompts and generating responses. It is conditionally loaded
 * when the ai.client.library.type property is set to "SpringAI".
 * </p>
 */
@Service
@ConditionalOnProperty(
        value = "ai.client.library.type",
        havingValue = "SpringAI"
)
public class SpringAIHelper extends AIClientBase implements IAIClient {

    private static final Logger logger = LoggerFactory.getLogger(SpringAIHelper.class);
    static String DEFAULT_MODEL = "default";

    @Value("${symphony.log.prompt.enabled:false}")
    private boolean logPromptEnabled;

    @Autowired(required = false)
    @Qualifier("azureOpenAiChatModel")
    private ChatModel azureOpenAiChatModel;

    @Autowired(required = false)
    @Qualifier("anthropicChatModel")
    private ChatModel anthropicChatModel;
    RetryTemplate retryTemplate;

    /**
     * Constructs a SpringAIHelper with the specified connection properties.
     *
     * @param connectionProperties the Azure OpenAI connection configuration
     */
    public SpringAIHelper(AzureOpenAIConnectionProperties connectionProperties) {
        super(connectionProperties);
        logger.info("AI processor : SpringAI");
    }

    /**
     * Evaluates a prompt without a system message.
     *
     * @param prompt the user prompt to evaluate
     * @return the AI-generated response text
     */
    @Override
    public String evaluatePrompt(String prompt) {
        return execute(new LLMRequest(prompt, "", null, null));
    }

    @Override
    public Flux<String> streamEvaluatePrompt(String prompt) {

        return streamExecute(new LLMRequest(prompt, "", null, null));
    }

    /**
     * Executes the given LLM request by building a prompt and invoking the chat
     * model.
     *
     * @param request the LLM request containing system message, user prompt,
     *                tools, and model information
     * @return the AI-generated response text
     * @throws RuntimeException if the prompt cannot be created or the chat model
     *                          call fails
     */
    @Override
    @SuppressWarnings("unchecked")
    public String execute(LLMRequest request) {

        return (String) processPromptString(request, this::callLLM);
    }

    private String callLLM(LLMRequest request) {
        ChatClientRequestSpec client = getClient(request, false);
        return responseText(callAndRecord(client, request));
    }

    private Flux<String> callLLMAsync(LLMRequest request) {
        return Flux.defer(() -> {
            RequestTokenUsage scope = RequestTokenUsage.current();
            ChatClientRequestSpec client = getClient(request, true);
            AtomicReference<ChatResponse> latest = new AtomicReference<>();
            AtomicBoolean recorded = new AtomicBoolean();
            var stream = client.stream().chatResponse()
                    .doOnNext(response -> {
                        if (RequestTokenUsage.hasChatCounts(usage(response))) latest.set(response);
                    });
            if (scope != null) {
                stream = stream.publishOn(Schedulers.boundedElastic())
                        .doOnError(error -> {
                            if (recorded.compareAndSet(false, true)) scope.chat(usage(latest.get()), true);
                        })
                        .doOnCancel(() -> {
                            if (recorded.compareAndSet(false, true)) {
                                Schedulers.boundedElastic().schedule(() -> scope.chat(usage(latest.get()), true));
                            }
                        });
            }
            return stream.doOnComplete(() -> {
                ChatResponse response = latest.get();
                if (scope != null && recorded.compareAndSet(false, true)) scope.chat(usage(response), hasTools(request));
                logTokenUsage(response, request);
            }).map(SpringAIHelper::responseText).filter(text -> !text.isEmpty());
        });
    }

    private ChatResponse callAndRecord(ChatClientRequestSpec client, LLMRequest request) {
        ChatResponse response = null;
        try {
            response = client.call().chatResponse();
            logTokenUsage(response, request);
            return response;
        } finally {
            RequestTokenUsage scope = RequestTokenUsage.current();
            if (scope != null) scope.chat(usage(response), hasTools(request));
        }
    }

    private static boolean hasTools(LLMRequest request) {
        // Spring AI can execute additional model turns internally for tool calls.
        return request != null && request.getTools() != null && request.getTools().length > 0;
    }

    private static Usage usage(ChatResponse response) {
        return response == null || response.getMetadata() == null ? null : response.getMetadata().getUsage();
    }

    private static String responseText(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) return "";
        String text = response.getResult().getOutput().getText();
        return text == null ? "" : text;
    }

    private void logTokenUsage(ChatResponse chatResponse, LLMRequest request) {
        if (chatResponse == null || chatResponse.getMetadata() == null) {
            return;
        }

        if (logPromptEnabled && request != null && request.isLogPrompt()) {
            var usage = chatResponse.getMetadata().getUsage();
            if (usage != null) {
                logger.info("Token usage — prompt: {}, completion: {}, total: {} | system: [{}] | user: [{}]",
                        usage.getPromptTokens(),
                        usage.getCompletionTokens(),
                        usage.getTotalTokens(),
                        request.getSystemMessage(),
                        request.getUserPrompt());
            }
        }
    }
    @Override
    public Flux<String> streamExecute(LLMRequest request) {
        RequestTokenUsage scope = RequestTokenUsage.current();
        Flux<String> stream = Flux.defer(() -> {
            if (requiresPromptAggregation(request)) {
                // Split/chunk aggregation combines text, not publishers.
                return Mono.fromCallable(() -> execute(request)).subscribeOn(Schedulers.boundedElastic()).flux();
            }
            return processPromptString(request, this::callLLMAsync);
        });
        return scope == null ? stream : scope.propagate(stream);
    }

    private Prompt createPrompt(String systemPrompt, String userInput, String model, boolean streaming) {

        List<Message> messages = new ArrayList<>();
        Prompt prompt;
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            messages.add(new SystemMessage(systemPrompt));
        }

        if (userInput != null && !userInput.isBlank()) {
            messages.add(new UserMessage(userInput));
        }

        if (messages.isEmpty()) {
            logger.warn("Both system prompt and user input are empty");
            throw new RuntimeException("Cannot create prompt with empty messages");
        }

        String provider = conProperties.getProvider(model);
        if (provider != null && provider.equalsIgnoreCase("anthropic")) {

            // Anthropic API requires at least one UserMessage in the messages array;
            // SystemMessage is sent separately as the "system" parameter.
            // If only a system prompt was provided, move it into a UserMessage.
            boolean hasUserMessage = messages.stream().anyMatch(m -> m instanceof UserMessage);
            if (!hasUserMessage) {
                String systemText = messages.stream()
                        .filter(m -> m instanceof SystemMessage)
                        .map(Message::getText)
                        .reduce("", (a, b) -> a + "\n" + b)
                        .trim();
                messages.clear();
                messages.add(new UserMessage(systemText));
            }

            var chatOptions = resolveOptionsForAnthropic(model);
            prompt= new Prompt(messages, chatOptions);
        } else {

            var chatOptions = resolveOptionsForAzureOpenAi(model, streaming);
            prompt= new Prompt(messages, chatOptions);

        }
        return prompt;
    }

    private ChatClientRequestSpec getClient(LLMRequest request, boolean streaming) {
        Prompt prompt = createPrompt(request.getSystemMessage(), request.getUserPrompt(), request.getModelName(), streaming);
        var client = getClient(prompt, request.getTools());
        return client;
    }

    private ChatModel resolveChatModel(Prompt prompt) {
        boolean isAnthropic = prompt.getOptions() instanceof AnthropicChatOptions;
        ChatModel model = isAnthropic ? anthropicChatModel : azureOpenAiChatModel;
        if (model == null) {
            throw new IllegalStateException(
                "ChatModel is not initialized for provider: " + (isAnthropic ? "anthropic" : "azureOpenAi"));
        }
        return model;
    }

    private ChatClientRequestSpec getClient(Prompt prompt, Object[] tools) {
        ChatModel chatModel = resolveChatModel(prompt);
        var client = ChatClient.create(chatModel).prompt(prompt);
        if (tools != null && tools.length > 0) {
            logger.info("Processing with tools: {}", tools.length);
            client = client.tools(tools);
        }
        return client;
    }

    private AzureOpenAiChatOptions resolveOptionsForAzureOpenAi(String modelName, boolean streaming) {
        if (modelName == null || modelName.isBlank() || modelName.equalsIgnoreCase(DEFAULT_MODEL)) {
            // no override – use model & options configured on the ChatModel bean
            modelName = conProperties.getDeploymentName();
        }

        Integer maxCompletionTokens = conProperties.getMaxCompletionTokens(modelName);
        Integer maxTokens = conProperties.getMaxTokens(modelName);
        Double temperature = conProperties.getTemperature(modelName);       
        var builder = AzureOpenAiChatOptions.builder().deploymentName(modelName);

        if (streaming && (logPromptEnabled || RequestTokenUsage.current() != null)) {
            builder.streamUsage(true);
        }
        
        if (maxCompletionTokens != null) {
            builder.maxCompletionTokens(maxCompletionTokens);
        } else if (maxTokens != null) {
            builder.maxTokens(maxTokens);
        }

        if (temperature != null) {
            builder.temperature(temperature);
        }

        return builder.build();
    }
    private AnthropicChatOptions resolveOptionsForAnthropic(String modelName) {
        if (modelName == null || modelName.isBlank() || modelName.equalsIgnoreCase(DEFAULT_MODEL)) {
            // no override – use model & options configured on the ChatModel bean
            modelName = conProperties.getDeploymentName();
        }

        Integer maxTokens = conProperties.getMaxTokens(modelName);
        Double temperature = conProperties.getTemperature(modelName);       
        AnthropicChatOptions.Builder builder = AnthropicChatOptions.builder().model(modelName);
        
         if (maxTokens != null) {
            builder.maxTokens(maxTokens);
        } 

        if (temperature != null) {
            builder.temperature(temperature);
        }

        return builder.build();
    }

    /**
     * Processes image input with a system message.
     * <p>
     * Note: This is a placeholder implementation. Image processing
     * functionality needs to be implemented based on SpringAI capabilities.
     * </p>
     *
     * @param systemMessage the system-level instructions
     * @param base64Image the base64-encoded image data
     * @return a placeholder response message
     */
    @Override
    public String processImage(String systemMessage, String base64Image) {

        byte[] imageBytes = Base64.getDecoder().decode(base64Image);

        var userMessage = UserMessage.builder()
                .text(systemMessage)
                .media(new Media(MimeTypeUtils.APPLICATION_OCTET_STREAM, new ByteArrayResource(imageBytes)))
                .build();

        Prompt imagePrompt = new Prompt(userMessage, resolveOptionsForAzureOpenAi(DEFAULT_MODEL, false));
        var client = getClient(imagePrompt, null);
        return responseText(callAndRecord(client, null));
    }

    @Override
    public String processPng(String systemMessage, String userPrompt, String base64Image, String modelName) {
        var userMessage = UserMessage.builder()
                .text(userPrompt)
                .media(new Media(MimeTypeUtils.IMAGE_PNG,
                        new ByteArrayResource(Base64.getDecoder().decode(base64Image))))
                .build();
        var messages = List.<Message>of(new SystemMessage(systemMessage), userMessage);
        var options = "anthropic".equalsIgnoreCase(conProperties.getProvider(modelName))
                ? resolveOptionsForAnthropic(modelName) : resolveOptionsForAzureOpenAi(modelName, false);
        return responseText(callAndRecord(getClient(new Prompt(messages, options), null), null));
    }

}
