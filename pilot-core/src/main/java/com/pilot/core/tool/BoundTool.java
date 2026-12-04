package com.pilot.core.tool;

import java.util.Map;
import java.util.Objects;

import com.pilot.kit.schema.SchemaGen;
import com.pilot.kit.tool.ArgsBinder;
import com.pilot.kit.tool.ArgsBindingException;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.tool.TypedTool;

/**
 * {@code pilot-core} 侧的类型化工具基类（P4）：桥接 {@link Tool} 与 {@link TypedTool}。
 * 子类只需声明参数 {@code record Args(@Param ...)} 与 {@link #execute(Object)}，
 * JSON Schema 生成、参数解包、必填/范围/枚举校验均自动完成，不再手写两套参数键名。
 *
 * <p>也可在类上标注 {@link ToolMeta} 并调用单参构造器，省去重复覆写 {@code name() / description() / readOnly()}。
 *
 * @param <T> 参数 record 类型
 */
public abstract class BoundTool<T> implements Tool, TypedTool<T> {
    /** 无参工具复用的空参数 record，自动生成空对象 Schema（{@code additionalProperties: false}）。 */
    public record EmptyArgs() {
    }

    private final String name;
    private final String description;
    private final boolean readOnly;
    private final Class<T> argsType;
    private final Map<String, Object> schema;

    protected BoundTool(Class<T> argsType) {
        ToolMeta meta = getClass().getAnnotation(ToolMeta.class);
        if (meta == null || meta.name().isBlank()) {
            throw new IllegalStateException(getClass().getSimpleName() + " 必须标注非空 @ToolMeta(name=...)");
        }
        this.name = meta.name();
        this.description = meta.description();
        this.readOnly = meta.readOnly() || meta.parallelSafe();
        this.argsType = Objects.requireNonNull(argsType, "argsType must not be null");
        this.schema = SchemaGen.of(argsType);
    }

    protected BoundTool(String name, Class<T> argsType) {
        ToolMeta meta = getClass().getAnnotation(ToolMeta.class);
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.description = meta == null ? "" : meta.description();
        this.readOnly = meta != null && (meta.readOnly() || meta.parallelSafe());
        this.argsType = Objects.requireNonNull(argsType, "argsType must not be null");
        this.schema = SchemaGen.of(argsType);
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
        return schema;
    }

    @Override
    public boolean readOnly() {
        return readOnly;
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

    /** 需要返回图片、变更路径或检查摘要的类型化工具可覆盖此方法。 */
    protected ToolResult executeResult(T args) {
        return ToolResult.text(execute(args));
    }

    /** 只读但不保证同批并发安全的类型化工具基类。 */
    public abstract static class ReadOnly<T> extends BoundTool<T> {
        protected ReadOnly(Class<T> argsType) {
            super(argsType);
        }

        protected ReadOnly(String name, Class<T> argsType) {
            super(name, argsType);
        }

        @Override
        public boolean readOnly() {
            return true;
        }
    }

    /** 只读且支持同批并行的类型化工具基类。 */
    public abstract static class ParallelReadOnly<T> extends BoundTool<T> implements Tool.ParallelReadOnly {
        protected ParallelReadOnly(Class<T> argsType) {
            super(argsType);
        }

        protected ParallelReadOnly(String name, Class<T> argsType) {
            super(name, argsType);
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
