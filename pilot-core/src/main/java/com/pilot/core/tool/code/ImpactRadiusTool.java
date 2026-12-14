// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.index.CodeGraph;
import com.pilot.core.index.CodeIndex;
import com.pilot.core.index.ImpactReport;
import com.pilot.core.index.SymbolEntry;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/**
 * 并行只读工具：分析修改某个符号前的完整影响半径（定义位置、调用方与关联测试文件）。
 */
@ToolMeta(name = ToolNames.IMPACT_RADIUS, parallelSafe = true,
    description = "分析改动某个符号后的影响半径：返回定义位置、直接引用文件与应优先验证的关联测试文件。")
public final class ImpactRadiusTool extends BoundTool.ParallelReadOnly<ImpactRadiusTool.Args> {
    public static final String NAME = ToolNames.IMPACT_RADIUS;
    private static final Logger LOGGER = LoggerFactory.getLogger(ImpactRadiusTool.class);
    /** 并行工具调用密集时重复全仓 walkFileTree 没有意义，冷却窗口内直接复用上次结果。 */
    private static final Duration REFRESH_COOLDOWN = Duration.ofSeconds(2);

    /** {@code impact_radius} 工具参数。 */
    public record Args(@Param(desc = "要分析影响范围的符号名称（类、接口、函数或方法名）") String symbol) {
    }

    private final PathValidator pathValidator;
    private final CodeIndex codeIndex;
    private final CodeGraph codeGraph;

    /**
     * 使用共享增量索引构造影响半径分析工具。
     *
     * <p>示例：{@code ImpactRadiusTool tool = new ImpactRadiusTool(pathValidator, codeIndex);}
     */
    public ImpactRadiusTool(PathValidator pathValidator, CodeIndex codeIndex) {
        super(Args.class);
        this.pathValidator = Objects.requireNonNull(pathValidator, "pathValidator must not be null");
        this.codeIndex = Objects.requireNonNull(codeIndex, "codeIndex must not be null");
        this.codeGraph = new CodeGraph(this.codeIndex);
    }

    /**
     * 使用默认增量索引构造影响半径分析工具。
     *
     * <p>示例：{@code ImpactRadiusTool tool = new ImpactRadiusTool(pathValidator);}
     */
    public ImpactRadiusTool(PathValidator pathValidator) {
        this(pathValidator, new CodeIndex(Objects.requireNonNull(pathValidator, "pathValidator").root()));
    }

    @Override
    public String execute(Args args) {
        try {
            codeIndex.refreshWorkspace(REFRESH_COOLDOWN);
            ImpactReport report = codeGraph.analyzeImpactRadius(args.symbol(), this::isVisible);
            return formatReport(report);
        } catch (IOException | RuntimeException failure) {
            LOGGER.warn("impact_radius 分析符号 {} 失败", args.symbol(), failure);
            return "ERROR: impact_radius failed for \"" + args.symbol() + "\": " + failure.getMessage();
        }
    }

    private String formatReport(ImpactReport report) {
        StringBuilder output = new StringBuilder();
        output.append("Impact radius for ").append(report.symbolName()).append('\n');
        appendDefinitions(output, report.definitions());
        appendPathSection(output, "Referencing files", report.referencingFiles());
        appendPathSection(output, "Affected test files", report.affectedTestFiles());
        return output.toString().stripTrailing();
    }

    private boolean isVisible(String relativePath) {
        Path candidate = pathValidator.root().resolve(relativePath).normalize();
        return pathValidator.allows(candidate);
    }

    private static void appendDefinitions(StringBuilder output, List<SymbolEntry> definitions) {
        output.append("Definitions (").append(definitions.size()).append("):\n");
        if (definitions.isEmpty()) {
            output.append("  (none)\n");
            return;
        }
        for (SymbolEntry entry : definitions) {
            output.append("  - ").append(entry.kind()).append(' ').append(entry.formatLocation()).append('\n');
        }
    }

    private static void appendPathSection(StringBuilder output, String heading, List<String> paths) {
        output.append(heading).append(" (").append(paths.size()).append("):\n");
        if (paths.isEmpty()) {
            output.append("  (none)\n");
            return;
        }
        for (String path : paths) {
            output.append("  - ").append(path).append('\n');
        }
    }
}
