package com.pilot.kit.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;

class SchemaGenTest {
    enum Mode {
        FAST("fast"), SAFE("safe");

        private final String wire;

        Mode(String wire) {
            this.wire = wire;
        }

        @JsonValue
        public String wire() {
            return wire;
        }
    }

    record Filter(@Param(desc = "文件后缀") String ext, @Param(required = false) Optional<Integer> limit) {
    }

    record SearchArgs(@Param(required = true, desc = "正则表达式") String pattern,
        @Param(required = false, desc = "上下文行数", min = 0, max = 5) Integer contextLines,
        @Param(required = false, desc = "执行模式") Mode mode, @Param(required = false, enumValues = {
            "asc", "desc"}) String order,
        @Param(required = false, name = "include_hidden") boolean includeHidden,
        @Param(required = false) List<Filter> filters, @Param(required = false) Map<String, String> labels,
        @Param(required = false, nullable = true) @JsonProperty("created_at") Instant createdAt){
    }

    record TreeNode(String id, Optional<TreeNode> parent) {
    }

    @Test
    @SuppressWarnings("unchecked")
    void generatesJsonSchemaFromRecordAndParamAnnotations() {
        Map<String, Object> schema = SchemaGen.of(SearchArgs.class);
        assertEquals("object", schema.get("type"));
        assertEquals(Boolean.FALSE, schema.get("additionalProperties"));
        assertEquals(List.of("pattern"), schema.get("required"));

        Map<String, Map<String, Object>> props = (Map<String, Map<String, Object>>)schema.get("properties");
        assertEquals("string", props.get("pattern").get("type"));
        assertEquals("正则表达式", props.get("pattern").get("description"));

        assertEquals("integer", props.get("contextLines").get("type"));
        assertEquals(0L, props.get("contextLines").get("minimum"));
        assertEquals(5L, props.get("contextLines").get("maximum"));

        assertEquals(List.of("fast", "safe"), props.get("mode").get("enum"));
        assertEquals(List.of("asc", "desc"), props.get("order").get("enum"));
        assertTrue(props.containsKey("include_hidden"));
        assertTrue(props.containsKey("created_at"));
        assertEquals("string", props.get("created_at").get("type"));

        Map<String, Object> filters = props.get("filters");
        assertEquals("array", filters.get("type"));
        Map<String, Object> itemSchema = (Map<String, Object>)filters.get("items");
        assertEquals("object", itemSchema.get("type"));
        assertEquals(List.of("ext"), itemSchema.get("required"));
    }

    @Test
    void handlesRecursiveRecordsAndRejectsNonRecords() {
        Map<String, Object> tree = SchemaGen.of(TreeNode.class);
        assertEquals("object", tree.get("type"));
        assertThrows(IllegalArgumentException.class, () -> SchemaGen.of(String.class));
    }

    @Test
    void emitsTypeScriptAndKotlinMappingsDeterministically() {
        Map<Class<?>, String> mapping = new LinkedHashMap<>();
        mapping.put(Mode.class, "Mode");
        mapping.put(Filter.class, "Filter");
        mapping.put(SearchArgs.class, "SearchArgs");

        String ts = TsEmitter.emit(mapping);
        assertTrue(ts.contains("export type Mode = 'fast' | 'safe';"));
        assertTrue(ts.contains("  pattern: string;"));
        assertTrue(ts.contains("  order?: 'asc' | 'desc';"));
        assertTrue(ts.contains("  include_hidden?: boolean;"));
        assertTrue(ts.contains("  filters?: (Filter)[];"));
        assertTrue(ts.contains("  labels?: Record<string, string>;"));
        assertTrue(ts.contains("  created_at?: string | null;"));
        assertFalse(ts.contains("unknown"));

        assertEquals("List<String>", TypeMapper.toKotlin(SearchArgs.class.getRecordComponents()[5].getGenericType(),
            Map.of(Filter.class, "String")));
        assertEquals("Int?", TypeMapper.toKotlin(Filter.class.getRecordComponents()[1].getGenericType(), Map.of()));
    }
}
