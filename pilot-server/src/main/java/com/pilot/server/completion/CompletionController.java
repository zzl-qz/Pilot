package com.pilot.server.completion;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 完成凭证接口：提供机器可读完成包、Markdown 交付凭证与只读证据核验端点。
 */
@RestController
@RequestMapping("/api/sessions/{id}/completion")
public class CompletionController {

    private final SessionService sessions; // 会话查询服务
    private final CompletionBundleService completion; // 完成包汇总与核验服务

    public CompletionController(SessionService sessions, CompletionBundleService completion) {
        this.sessions = Checks.isNotNull(sessions, "SessionService 不能为空");
        this.completion = Checks.isNotNull(completion, "CompletionBundleService 不能为空");
    }

    /** 导出指定会话的机器可读完成包。 */
    @GetMapping
    public CompletionBundleService.CompletionBundle bundle(@PathVariable String id) {
        SessionLookup.require(sessions, id);
        return completion.build(id);
    }

    /** 导出指定会话的 Markdown 格式交付凭证。 */
    @GetMapping(value = "/markdown", produces = "text/markdown;charset=UTF-8")
    public String markdown(@PathVariable String id) {
        SessionLookup.require(sessions, id);
        return completion.markdown(completion.build(id));
    }

    /** 只读核对现有证据与当前工作区指纹及策略，不重跑验证命令。 */
    @PostMapping("/verify")
    public CompletionBundleService.VerifyReport verify(@PathVariable String id) {
        SessionLookup.require(sessions, id);
        return completion.verify(id);
    }
}
