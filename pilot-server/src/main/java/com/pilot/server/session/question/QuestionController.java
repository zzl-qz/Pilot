package com.pilot.server.session.question;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.tool.runtime.QuestionBroker;
import com.pilot.kit.util.Checks;

/**
 * 交互式提问接口：列出待回答问题，并将用户点选或填写的答案交回等待中的任务。
 */
@RestController
public class QuestionController {

    private final QuestionBroker questions; // 工具提问等待表

    public QuestionController(QuestionBroker questions) {
        this.questions = Checks.isNotNull(questions, "questions 不能为空");
    }

    /** 列出所有正在等待用户回答的提问 */
    @GetMapping("/api/questions")
    public List<QuestionBroker.PendingQuestion> pending() {
        return questions.pending();
    }

    /** 提交指定会话与工具调用的回答内容 */
    @PostMapping("/api/sessions/{id}/questions/{callId}")
    public Map<String, String> answer(@PathVariable String id, @PathVariable String callId,
        @RequestBody Map<String, String> body) {
        String rawChoice = body == null ? null : body.get("choice");
        String choice = rawChoice == null ? "" : rawChoice;
        Checks.isTrue(questions.answer(id, callId, choice),
            () -> new ResponseStatusException(HttpStatus.CONFLICT, "这个问题已经不在等待或不属于当前对话"));
        return Map.of("choice", choice.strip());
    }
}
