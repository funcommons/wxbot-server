package com.wechat.sync.server.msg.pull;

import com.wechat.sync.server.msg.MessageCodec;
import com.wechat.sync.server.msg.MessageData;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageProperties;
import com.wechat.sync.server.msg.MessageStream;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 外部门户与长轮询复取的边界：活性观测每请求一次，不随 500ms 兜底复核放大。 */
class MessagePullServiceTest {

    @Test
    void longPollingObservesTaskPollOnlyOnceAtTheExternalEntry() throws Exception {
        PullStream task = mock(PullStream.class);
        PullStream delivery = mock(PullStream.class);
        EventPullStream event = mock(EventPullStream.class);
        when(task.stream()).thenReturn(MessageStream.TASK);
        when(delivery.stream()).thenReturn(MessageStream.DELIVERY);
        when(event.stream()).thenReturn(MessageStream.EVENT);
        when(task.fetch(any(), any())).thenReturn(PullBatch.empty());
        when(task.signalKeys(any(), any())).thenReturn(List.of("task:wxid_msge2e_poll"));
        PullWaiter waiter = new PullWaiter();
        try {
            MessageCodec codec = mock(MessageCodec.class);
            MessagePullService service = new MessagePullService(List.of(task, delivery, event), codec,
                    new MessageProperties(), waiter, event);
            MessagePrincipal principal = new MessagePrincipal(MessagePrincipal.Kind.CLIENT, "wxid_msge2e_poll",
                    null, Map.of("account", "wxid_msge2e_poll"), 0);
            PullRequest request = new PullRequest(MessageStream.TASK, 1, 650, null, MessageData.of(null, codec));

            PullBatch result = service.fetch(principal, request).get(2, TimeUnit.SECONDS);

            assertThat(result.isEmpty()).isTrue();
            verify(task, times(1)).onPoll(principal, request);
            verify(task, atLeast(2)).fetch(any(), any());
        } finally {
            waiter.shutdown();
        }
    }
}
