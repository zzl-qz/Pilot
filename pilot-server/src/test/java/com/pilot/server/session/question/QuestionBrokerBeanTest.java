package com.pilot.server.session.question;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import com.pilot.core.tool.runtime.QuestionBroker;

class QuestionBrokerBeanTest {

    @Test
    void createsWorkingQuestionBrokerBean() {
        QuestionBrokerBean config = new QuestionBrokerBean();
        QuestionBroker broker = config.questionBroker();
        assertNotNull(broker);

        CompletableFuture<String> pending = broker.register("call-1", "sess-1", "继续吗？",
            List.of("继续", "取消"), Duration.ofMinutes(1));
        assertEquals(1, broker.pending().size());
        assertTrue(broker.answer("sess-1", "call-1", "继续"));
        assertEquals("继续", pending.join());
        assertTrue(broker.pending().isEmpty());
    }
}
