package org.symphonykernel.providers;

import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import org.springframework.test.util.ReflectionTestUtils;
import org.symphonykernel.ChatRequest;
import org.symphonykernel.UserSession;
import org.symphonykernel.core.IUserSessionBase;

class SessionProviderHistoryTest {
    @Test
    void onlyIncludesCompletedTurnsForTheSameUserAndSessionUpToTheAnchor() {
        var store = mock(IUserSessionBase.class);
        var provider = new SessionProvider(store);
        ReflectionTestUtils.setField(provider, "maxHistory", 2);
        var first = turn("first", "user", "session", 1, "First answer");
        var anchor = turn("anchor", "user", "session", 2, "Anchor answer");
        anchor.setUserInput("{\"query\":\"Anchor question\",\"payload\":\"private metadata\"}");
        var future = turn("future", "user", "session", 3, "Later answer");
        var foreign = turn("foreign", "other", "session", 4, "Other user's answer");
        var wrongSession = turn("elsewhere", "user", "another-session", 5, "Other session's answer");
        var failed = turn("failed", "user", "session", 6, "Partial answer");
        failed.setStatus("FAILED");
        when(store.getSession("session")).thenReturn(List.of(future, foreign, anchor, failed, first, wrongSession));
        var request = new ChatRequest();
        request.setUser("user");
        request.setSession("session");
        request.setConversationId("anchor");
        request.setQuery("Current question");

        assertThat(provider.getPriorChatHistory(request)).extracting(message -> message.getText())
                .containsExactly("first question", "First answer", "Anchor question", "Anchor answer");
        request.setConversationId("new-request-id");
        assertThat(provider.getChatHistory(request)).extracting(message -> message.getText())
                .containsExactly("Anchor question", "Anchor answer", "future question", "Later answer", "Current question");
        request.setUser(null);
        assertThat(provider.getPriorChatHistory(request)).isEmpty();
    }

    private static UserSession turn(String id, String user, String session, long time, String answer) {
        var turn = new UserSession();
        turn.setRequestId(id);
        turn.setUserId(user);
        turn.setSessionID(session);
        turn.setCreateDt(new Date(time));
        turn.setUserInput(id + " question");
        turn.setBotResponse(answer);
        turn.setStatus("SUCCESS");
        return turn;
    }
}