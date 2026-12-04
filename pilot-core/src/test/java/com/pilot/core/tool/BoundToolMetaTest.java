package com.pilot.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.kit.tool.ToolMeta;

class BoundToolMetaTest {
    @ToolMeta(name = "demo_ping", description = "测试工具说明", readOnly = true, parallelSafe = true)
    private static final class DemoPingTool extends BoundTool.ParallelReadOnly<BoundTool.EmptyArgs> {
        DemoPingTool() {
            super(EmptyArgs.class);
        }

        @Override
        public String execute(EmptyArgs args) {
            return "pong";
        }
    }

    private static final class MissingMetaTool extends BoundTool<BoundTool.EmptyArgs> {
        MissingMetaTool() {
            super(EmptyArgs.class);
        }

        @Override
        public String execute(EmptyArgs args) {
            return "never";
        }
    }

    @Test
    void readsToolMetaAndGeneratesEmptyArgsSchema() {
        DemoPingTool tool = new DemoPingTool();
        assertEquals("demo_ping", tool.name());
        assertEquals("测试工具说明", tool.description());
        assertTrue(tool.readOnly());
        assertTrue(tool.parallelSafe());
        assertEquals("pong", tool.execute(Map.of()));
        assertEquals("object", tool.parameters().get("type"));
        assertEquals(Map.of(), tool.parameters().get("properties"));
        assertFalse((Boolean)tool.parameters().get("additionalProperties"));
    }

    @Test
    void failsFastWhenSingleArgConstructorLacksToolMeta() {
        assertThrows(IllegalStateException.class, MissingMetaTool::new);
    }
}
