package com.pilot.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.kit.schema.Param;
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

    record DemoArgs(@Param(desc = "static description") String query) {
    }

    @ToolMeta(name = "demo_dynamic")
    private static final class DynamicDescriptionTool extends BoundTool<DemoArgs> {
        DynamicDescriptionTool() {
            super(DemoArgs.class);
        }

        @Override
        protected Map<String, String> parameterDescriptions() {
            return Map.of("query", "runtime description");
        }

        @Override
        public String execute(DemoArgs args) {
            return args.query();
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
    void appliesRuntimeParameterDescriptionsWithoutChangingShape() {
        Map<String, Object> schema = new DynamicDescriptionTool().parameters();
        Map<?, ?> properties = (Map<?, ?>)schema.get("properties");
        Map<?, ?> query = (Map<?, ?>)properties.get("query");
        assertEquals("runtime description", query.get("description"));
        assertEquals("string", query.get("type"));
    }

    @ToolMeta(name = "demo_meta_parallel", description = "仅靠注解声明并行安全", parallelSafe = true)
    private static final class MetaOnlyParallelTool extends BoundTool<BoundTool.EmptyArgs> {
        MetaOnlyParallelTool() {
            super(EmptyArgs.class);
        }

        @Override
        public String execute(EmptyArgs args) {
            return "ok";
        }
    }

    @Test
    void boundToolHonorsToolMetaParallelSafe() {
        MetaOnlyParallelTool parallel = new MetaOnlyParallelTool();
        assertTrue(parallel.parallelSafe());
        assertTrue(parallel.readOnly());
        assertFalse(new DynamicDescriptionTool().parallelSafe());
    }

    @Test
    void failsFastWhenSingleArgConstructorLacksToolMeta() {
        assertThrows(IllegalStateException.class, MissingMetaTool::new);
    }
}
