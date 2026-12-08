package org.symphonykernel.providers;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.symphonykernel.ChatRequest;
import org.symphonykernel.ChatResponse;
import org.symphonykernel.UserSession;
import org.symphonykernel.UserSessionStepDetails;
import org.symphonykernel.core.IUserSessionBase;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * SessionProvider is responsible for managing user sessions and chat histories.
 * <p>
 * This class provides methods to create, retrieve, and update user sessions,
 * as well as manage chat histories for user interactions.
 * </p>
 * 
 * @version 1.0
 * @since 1.0
 */
@Component
public class SessionProvider {

    private static final Logger logger = LoggerFactory.getLogger(SessionProvider.class);

    private final IUserSessionBase userSessionsBase;
    /**
     * The maximum number of chat history entries to retain.
     * This value can be configured via application properties.
     */
    @Value("${maxhistory:5}")
    private int maxHistory;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * Constructs a SessionProvider with the specified user session base.
     *
     * @param userSessionsBase the base for managing user sessions
     */
    public SessionProvider(IUserSessionBase userSessionsBase) {
        this.userSessionsBase = userSessionsBase;
    }

    public void startTokenUsage(String requestId) {
        userSessionsBase.startTokenUsage(requestId);
    }

    public void appendTokenUsage(String requestId, Long prompt, Long completion, Long total,
            Long embedding, boolean missing) {
        userSessionsBase.appendTokenUsage(requestId, prompt, completion, total, embedding, missing);
    }

    /**
     * Creates a user session based on the provided chat request.
     *
     * @param request the chat request containing session details
     * @return the created user session
     */
    public UserSession createUserSession(ChatRequest request) {
        return createUserSession(request, request.getConversationId() != null
                ? request.getConversationId() : UUID.randomUUID().toString());
    }

    /** Saves a new turn with an explicitly assigned request ID. */
    public UserSession createUserSession(ChatRequest request, String requestId) {
        UserSession session = new UserSession();
        session.setSessionID(request.getSession());
        session.setUserId(request.getUser());
        session.setRequestId(requestId);
        try {
            session.setUserInput(objectMapper.writeValueAsString(new Object() {
                @SuppressWarnings("unused")
				public String key = request.getKey();
                @SuppressWarnings("unused")
				public String query = request.getQuery();
                @SuppressWarnings("unused")
				public String payload = request.getPayload();
                @SuppressWarnings("unused")
				public Map<String, String> context = request.getContextInfo();
            }));
        } catch (JsonProcessingException e) {
            logger.error("Failed to convert ChatRequest to JSON", e);
            session.setUserInput("{}");
        }
        session.setCreateDt(Calendar.getInstance().getTime());
        session.setStatus("RECEIVED");
        UserSession saved = userSessionsBase.createTurn(session);
        if (saved != null) return saved;
        session.setRequestId(UUID.randomUUID().toString());
        saved = userSessionsBase.createTurn(session);
        if (saved == null) throw new IllegalStateException("Unable to allocate a new request ID");
        return saved;
    }

    /**
     * Retrieves the chat history for the given chat request.
     *
     * @param request the chat request for which history is to be retrieved
    * @return prior owner-scoped messages and the current user query
     */
    public List<Message> getChatHistory(ChatRequest request) {
        List<Message> chatHistory = new ArrayList<>(getPriorChatHistory(request));
        String query = request.getQuery();
        if (query != null) {
            chatHistory.add(new UserMessage(query));
        }
        return chatHistory;
    }

    /** Returns completed prior turns for the same user and session, without request metadata. */
    public List<Message> getPriorChatHistory(ChatRequest request) {
        String user = request.getUser();
        String sessionId = request.getSession();
        int limit = Math.min(maxHistory, 10);
        if (user == null || user.isBlank() || sessionId == null || sessionId.isBlank() || limit <= 0) {
            return List.of();
        }
        List<UserSession> sessions = getSessionHistory(sessionId);
        if (sessions == null) {
            return List.of();
        }
        List<UserSession> completed = sessions.stream()
                .filter(turn -> turn != null && user.equals(turn.getUserId()) && sessionId.equals(turn.getSessionID()))
                .filter(turn -> "SUCCESS".equals(turn.getStatus()) && turn.getBotResponse() != null
                        && !turn.getBotResponse().isBlank())
                .sorted(Comparator.comparing(turn -> turn.getCreateDt(), Comparator.nullsFirst(Comparator.naturalOrder())))
                .toList();
        // An existing request ID can anchor a follow-up to an older turn; a fresh ID does not.
        int end = completed.size();
        if (request.getConversationId() != null) {
            for (int i = 0; i < completed.size(); i++) {
                if (request.getConversationId().equals(completed.get(i).getRequestId())) {
                    end = i + 1;
                    break;
                }
            }
        }
        List<Message> history = new ArrayList<>();
        for (UserSession turn : completed.subList(Math.max(0, end - limit), end)) {
            String question = getStoredQuery(turn.getUserInput());
            if (question != null && !question.isBlank()) {
                history.add(new UserMessage(question));
            }
            String answer = turn.getBotResponse();
            if (answer != null) {
                history.add(new AssistantMessage(answer));
            }
        }
        return history;
    }

    private String getStoredQuery(String input) {
        if (input == null || !input.stripLeading().startsWith("{")) {
            return input;
        }
        try {
            return objectMapper.readTree(input).path("query").textValue();
        } catch (JsonProcessingException ex) {
            return null;
        }
    }

    /**
     * Retrieves the session history for the specified session ID.
     *
     * @param sessionId the ID of the session
     * @return a list of user sessions
     */
    public List<UserSession> getSessionHistory(String sessionId) {
        return userSessionsBase.getSession(sessionId);
    }

    /**
     * Retrieves the details of a user session based on the request ID.
     *
     * @param requestId the ID of the request
     * @return the user session details, or null if the request ID is null
     */
    public UserSession getRequest(String requestId) {
        if(requestId == null)
            return null;
        return userSessionsBase.findById(requestId);
    }

    /**
     * Retrieves step details for a request.
     *
     * @param requestId the request ID
     * @return the list of step details
     */
    public List<UserSessionStepDetails> getRequestDetails(String requestId) {
        if(requestId == null)
            return null;
        return userSessionsBase.getRequestDetails(requestId);
    }
    /**
     * Retrieves follow-up details for a request.
     *
     * @param requestId the request ID
     * @return the follow-up step details
     */
    public UserSessionStepDetails getFollowUpDetails(String requestId) {
        if(requestId == null)
            return null;
        return userSessionsBase.getFollowUpDetails(requestId);
    }
    /**
     * Gets the last request ID for a session.
     *
     * @param sessionId the session ID
     * @return the last request ID
     */
    public String getLastRequestId(String sessionId) {
        if(sessionId == null)
            return null;
        return userSessionsBase.getLastRequestId(sessionId);
    }

    /**
     * Updates the user session with the provided response.
     *
     * @param session the user session to update
     * @param response the chat response containing update details
     */
    public void updateUserSession(UserSession session, ChatResponse response) {

        if(response!=null)
        {
            session.setBotResponse(response.getMessage());
            session.setData(response.getData() != null ? response.getData().toPrettyString() : "");
            session.setStatus(response.getStatusCode());
        }

        session.setModifyDt(Calendar.getInstance().getTime());
        userSessionsBase.save(session);
    }
    /**
     * Updates the user session with a response string and status.
     *
     * @param session the user session to update
     * @param response the response text
     * @param status the status to set
     */
    public void updateUserSession(UserSession session, String response,String status) {

        if(response!=null)
        {
            session.setBotResponse(response);         
            session.setStatus(status);
        }
        session.setModifyDt(Calendar.getInstance().getTime());
        userSessionsBase.save(session);
    }
    /**
     * Updates the user session with the provided response.
     *
     * @param session the user session to update
     */
    public void updateUserSession(UserSession session) {
        session.setModifyDt(Calendar.getInstance().getTime());
        userSessionsBase.save(session);
    }
    /**
     * Saves step details for a request.
     *
     * @param id the request ID
     * @param stepName the step name
     * @param data the data to save
     */
    public void saveRequestDetails(String id,String stepName,String data) {
		if(stepName==null || id==null|| data==null)
			return;
		userSessionsBase.saveRequestDetails(id, stepName, data);
	}
}
