package com.pilot.core.tool;

import com.pilot.kit.schema.SchemaGen;
import com.pilot.kit.tool.ArgsBinder;
import com.pilot.kit.tool.ArgsBindingException;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.tool.TypedTool;
import com.pilot.kit.util.Checks;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 类型化工具基类：桥接 {@link Tool} 与 {@link TypedTool}
 * <p>
 * 子类通过 {@link ToolMeta} 声明元信息，并提供参数 {@code record Args(@Param ...)} 与 {@link #execute(Object)}，
 * JSON Schema 生成、参数解包与基础校验均由本类统一完成。
 */
public abstract class BoundTool<T> implements Tool, TypedTool<T> {

    /**
     * 无参工具复用的空参数 record，生成空对象 Schema（additionalProperties=false）
     */
    public record EmptyArgs() {
    }

    private final String name; // 工具名称
    private final String description; // 注解声明的工具描述，空串时回落提示词资源
    private final boolean readOnly; // 是否只读
    private final boolean parallelSafe; // 是否允许同批并行
    private final Class<T> argsType; // 参数 record 类型

    protected BoundTool(Class<T> argsType) {
        ToolMeta meta = getClass().getAnnotation(ToolMeta.class);
        Checks.isTrue(meta != null && !meta.name().isBlank(),
                () -> new IllegalStateException(getClass().getSimpleName() + " 必须标注非空 @ToolMeta(name=...)"));
        this.name = meta.name();
        this.description = meta.description();
        this.readOnly = meta.readOnly() || meta.parallelSafe();
        this.parallelSafe = meta.parallelSafe();
        this.argsType = Checks.isNotNull(argsType, "argsType 不能为空");
        // 构造期立即校验参数 record 与 @Param 声明，避免运行期才暴露定义错误
        SchemaGen.of(this.argsType);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String description() {
        return description.isEmpty() ? Tool.super.description() : description;
    }

    @Override
    public Class<T> argsType() {
        return argsType;
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> generated = SchemaGen.of(argsType);
        Map<String, String> overrides = parameterDescriptions();
        if (overrides.isEmpty()) {
            return generated;
        }
        Object properties = generated.get("properties");
        if (!(properties instanceof Map<?, ?> rawProperties)) {
            return generated;
        }

        // 按子类动态描述覆盖对应属性说明，不改变字段结构与必填约束
        @SuppressWarnings("unchecked")
        Map<String, Object> mutableProperties = (Map<String, Object>) rawProperties;
        overrides.forEach((key, desc) -> {
            if (mutableProperties.get(key) instanceof Map<?, ?> rawProperty) {
                @SuppressWarnings("unchecked")
                Map<String, Object> property = new LinkedHashMap<>((Map<String, Object>) rawProperty);
                property.put("description", desc);
                mutableProperties.put(key, property);
            }
        });
        return generated;
    }

    /**
     * 允许子类补充运行时确定的参数说明（如当前可用子代理列表）；只改描述，不改字段结构
     */
    protected Map<String, String> parameterDescriptions() {
        return Map.of();
    }

    @Override
    public boolean readOnly() {
        return readOnly;
    }

    @Override
    public boolean parallelSafe() {
        return parallelSafe;
    }

    @Override
    public final String execute(Map<String, Object> rawArgs) {
        try {
            return execute(ArgsBinder.bind(argsType, rawArgs));
        } catch (ArgsBindingException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    @Override
    public final ToolResult executeResult(Map<String, Object> rawArgs) {
        try {
            return executeResult(ArgsBinder.bind(argsType, rawArgs));
        } catch (ArgsBindingException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        }
    }

    /**
     * 需要返回图片、变更路径或检查摘要的类型化工具可覆盖此方法
     */
    protected ToolResult executeResult(T args) {
        return ToolResult.text(execute(args));
    }

    /**
     * 只读但不保证同批并发安全的类型化工具基类
     */
    public abstract static class ReadOnly<T> extends BoundTool<T> {

        protected ReadOnly(Class<T> argsType) {
            super(argsType);
        }

        @Override
        public boolean readOnly() {
            return true;
        }
    }

    /**
     * 只读且支持同批并行的类型化工具基类
     */
    public abstract static class ParallelReadOnly<T> extends BoundTool<T> implements Tool.ParallelReadOnly {

        protected ParallelReadOnly(Class<T> argsType) {
            super(argsType);
        }

        @Override
        public boolean readOnly() {
            return true;
        }

        @Override
        public boolean parallelSafe() {
            return true;
        }
    }
}
