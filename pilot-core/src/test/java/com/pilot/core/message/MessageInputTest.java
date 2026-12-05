package com.pilot.core.message;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class MessageInputTest {
    @Test
    void textCountsAsInput() {
        assertTrue(Message.user("继续").hasInput());
    }

    @Test
    void blankTextWithoutAttachmentsIsNotInput() {
        assertFalse(Message.user("   ").hasInput());
        assertFalse(Message.user("").hasInput());
    }
}
