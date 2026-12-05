package com.pilot.server.session.question;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.core.tool.runtime.QuestionBroker;
import com.pilot.server.api.ApiCheck;

/** 点选或自行填写后，把答案交回正在等待的任务。 */
@RestController
public class QuestionController {
    private final QuestionBroker questions;

    public QuestionController(QuestionBroker questions) {
        this.questions = questions;
    }

    @GetMapping("/api/questions")
    public List<QuestionBroker.PendingQuestion> pending() {
        return questions.pending();
    }

    @PostMapping("/api/sessions/{id}/questions/{callId}")
    public Map<String, String> answer(@PathVariable String id, @PathVariable String callId,
        @RequestBody Map<String, String> body) {
        String choice = body == null ? "" : body.getOrDefault("choice", "");
        ApiCheck.state(questions.answer(id, callId, choice), "这个问题已经不在等待或不属于当前对话");
        return Map.of("choice", choice.strip());
    }
}
