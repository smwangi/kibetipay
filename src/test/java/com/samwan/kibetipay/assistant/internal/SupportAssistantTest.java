package com.samwan.kibetipay.assistant.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.samwan.kibetipay.insights.InsightsApi;
import com.samwan.kibetipay.lending.LendingQueries;
import com.samwan.kibetipay.shared.error.DomainException;
import com.samwan.kibetipay.transfer.TransferQueries;
import com.samwan.kibetipay.wallet.WalletApi;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class SupportAssistantTest {

    private final ChatClient.ChatClientRequestSpec request = mock(ChatClient.ChatClientRequestSpec.class, RETURNS_SELF);

    @Test
    void modelFailureBecomesUnavailableWithoutProviderDetails() {
        var failure = new RuntimeException("Failed to generate content: model xyz is retired");
        doThrow(failure).when(request).call();

        assertThatThrownBy(() -> assistant().ask("alice", "What is my balance?"))
                .isInstanceOfSatisfying(DomainException.Unavailable.class, e -> {
                    assertThat(e.code()).isEqualTo("assistant_unavailable");
                    assertThat(e.getMessage()).doesNotContain("xyz");
                    assertThat(e.getCause()).isSameAs(failure);
                });
    }

    private SupportAssistant assistant() {
        var client = mock(ChatClient.class);
        when(client.prompt()).thenReturn(request);
        var builder = mock(ChatClient.Builder.class, RETURNS_SELF);
        when(builder.build()).thenReturn(client);
        return new SupportAssistant(builder, new StaticListableBeanFactory().getBeanProvider(VectorStore.class),
                MessageWindowChatMemory.builder().build(), mock(AssistantProperties.class),
                mock(WalletApi.class), mock(TransferQueries.class), mock(InsightsApi.class), mock(LendingQueries.class));
    }
}
