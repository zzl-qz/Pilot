package com.pilot.core.tool.agent;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolCallScope;
import com.pilot.core.tool.runtime.QuestionBroker;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ArgsBinder;
import com.pilot.kit.tool.ArgsBindingException;
import com.pilot.kit.tool.ToolMeta;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 有限选项时停下等用户点选或自行填写，并将结果回传当前任务
 */
@ToolMeta(name = AskUserTool.NAME, description = "需要用户从至少两个明确选项里选择时使用。用户也可以自行填写。不要在正文里把选项再问一遍。", readOnly = true)
public class AskUserTool extends BoundTool.ReadOnly<AskUserTool.Args> {

    public static final String NAME = ToolNames.ASK_USER; // 工具注册名称

    private static final long WAIT_MINUTES = 10; // 默认等待用户回答的超时分钟数

    public record Args(
            @Param(desc = "要问的问题") String question,
            @Param(desc = "至少两个选项") List<String> options,
            @Param(desc = "推荐选项的 0 基索引（可选）", required = false) Integer recommendedIndex,
            @Param(desc = "各选项的简要权衡/理由，与 options 一一对应（可选）", required = false) List<String> rationales,
            @Param(desc = "是否允许多选（默认 false）", required = false) Boolean multiSelect,
            @Param(desc = "追问步骤进度，例如 1/4（可选）", required = false) String stepHint) {
        public Args(String question, List<String> options) {
            this(question, options, null, List.of(), false, "");
        }
    }

    private final QuestionBroker broker; // 提问挂起与唤醒代理
    private final String sessionId; // 归属会话标识

    public AskUserTool(QuestionBroker broker) {
        this(broker, "");
    }

    public AskUserTool(QuestionBroker broker, String sessionId) {
        super(Args.class);
        this.broker = broker;
        this.sessionId = sessionId == null ? "" : sessionId.strip();
    }

    @Override
    public String execute(Args args) {
        return ask(args, Duration.ofMinutes(WAIT_MINUTES));
    }

    String execute(Map<String, Object> rawArgs, Duration waitTimeout) {
        try {
            return ask(ArgsBinder.bind(Args.class, rawArgs), waitTimeout);
        } catch (ArgsBindingException e) {
            return "ERROR: " + e.getMessage();
        }
    }

    private String ask(Args args, Duration waitTimeout) {
        // 校验问题、选项与当前工具调用上下文
        String question = args.question();
        List<String> options = args.options().stream()
                .map(value -> value == null ? "" : value.strip())
                .filter(s -> !s.isBlank())
                .toList();
        if (question.isBlank() || options.size() < 2) {
            return "ERROR: ask_user 需要问题和至少两个选项";
        }
        if (isPlaceholder(question, options)) {
            return "ERROR: 问题还没写具体，选项也不能用 a、b 这种占位。写清要用户决定的事，并给出真实选项。";
        }
        String callId = ToolCallScope.callId();
        if (callId.isBlank()) {
            return "ERROR: 缺少调用编号，无法等待用户选择";
        }

        // 登记提问并阻塞等待用户作答、取消或超时
        Duration effectiveTimeout = waitTimeout == null || waitTimeout.isNegative() || waitTimeout.isZero()
                ? Duration.ofMinutes(WAIT_MINUTES) : waitTimeout;
        try {
            QuestionBroker.Options extra = new QuestionBroker.Options(
                    args.recommendedIndex(),
                    args.rationales() == null ? List.of() : args.rationales(),
                    Boolean.TRUE.equals(args.multiSelect()),
                    args.stepHint());
            String choice = broker.register(callId, sessionId, question, options, effectiveTimeout, extra)
                    .get(effectiveTimeout.toMillis(), TimeUnit.MILLISECONDS);
            return choice == null || choice.isBlank() ? "ERROR: 等待用户选择已取消" : "用户选择：" + choice;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            broker.cancel(callId);
            return "ERROR: 等待用户选择时被中断";
        } catch (TimeoutException e) {
            broker.cancel(callId);
            return "ERROR: 用户没有在限定时间内回答";
        } catch (Exception e) {
            broker.cancel(callId);
            return "ERROR: 等待用户选择失败";
        }
    }

    /**
     * 拦截占位提问，避免无意义提问把用户卡住又无法推进任务
     */
    private static boolean isPlaceholder(String question, List<String> options) {
        if (question.contains("占位") || question.contains("稍后")) {
            return true;
        }
        return options.stream().allMatch(option -> option.length() == 1);
    }
}
