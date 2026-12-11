package com.pilot.server.schedule;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import com.pilot.core.event.RunCompleted;
import com.pilot.core.event.RunStarted;
import com.pilot.core.session.SessionService;
import com.pilot.server.security.LocalControlTestConfig;

import tools.jackson.databind.ObjectMapper;

@SpringBootTest(
    properties = {"pilot.store=memory", "pilot.data.dir=${java.io.tmpdir}/pilot-schedule-api-${random.uuid}"})
@AutoConfigureMockMvc
@org.springframework.context.annotation.Import(LocalControlTestConfig.class)
@com.pilot.server.WindowsJdkLoopbackSensitive
class ScheduleApiTest {
    @Autowired
    MockMvc mvc;
    @Autowired
    SessionService sessions;
    @Autowired
    ObjectMapper mapper;

    @Test
    void createListPauseRescheduleCancelAndValidate() throws Exception {
        String source = sessions.createSession("定时测试").id();
        var response = mvc.perform(post("/api/schedules").contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("sourceSessionId", source, "isolated", false, "name", "定时检查",
                "content", "检查仓库", "runAt", Instant.now().plusSeconds(86400).toString(), "timezone", "Asia/Shanghai"))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("SCHEDULED"))
            .andExpect(jsonPath("$.requirements.automation.requireResearch").value(false)).andReturn();
        String id = mapper.readTree(response.getResponse().getContentAsString()).get("id").asText();
        mvc.perform(get("/api/schedules")).andExpect(status().isOk())
            .andExpect(jsonPath("$[*].id").value(Matchers.hasItem(id)));
        mvc.perform(
            post("/api/schedules/" + id + "/control").contentType("application/json").content("{\"action\":\"pause\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PAUSED"));
        mvc.perform(post("/api/schedules/" + id + "/control").contentType("application/json")
            .content("{\"action\":\"reschedule\",\"runAt\":\"2000-01-01T00:00:00Z\"}"))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/schedules/" + id + "/control").contentType("application/json")
            .content("{\"action\":\"cancel\"}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.state").value("CANCELLED"));
        mvc.perform(post("/api/schedules").contentType("application/json").content("{\"content\":\"\"}"))
            .andExpect(status().isBadRequest());
    }

    /** 错误响应的状态码和 {"message": ...} 形状是前端契约。 */
    @Test
    void errorsKeepStatusAndMessageBody() throws Exception {
        String source = sessions.createSession("错误契约").id();
        mvc.perform(post("/api/schedules").contentType("application/json").content("{\"content\":\"\"}"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("请填写任务目标"));
        var response = mvc
            .perform(post("/api/schedules").contentType("application/json")
                .content(mapper.writeValueAsString(Map.of("sourceSessionId", source, "isolated", false, "content",
                    "检查仓库", "runAt", Instant.now().plusSeconds(86400).toString()))))
            .andExpect(status().isOk()).andReturn();
        String id = mapper.readTree(response.getResponse().getContentAsString()).get("id").asText();
        mvc.perform(
            post("/api/schedules/" + id + "/control").contentType("application/json").content("{\"action\":\"Pause\"}"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("不支持的操作"));
        mvc.perform(post("/api/schedules/" + id + "/control").contentType("application/json").content("{}"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("缺少操作"));
        mvc.perform(
            post("/api/schedules/" + id + "/handoff").contentType("application/json").content("{\"revision\":\"任意\"}"))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("任务还在运行或等待，请结束执行后交回"));
        mvc.perform(post("/api/automation/times").contentType("application/json")
            .content("{\"localTime\":\"2030-01-01T09:00\",\"timezone\":\"不存在/时区\"}")).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.message").isNotEmpty());
    }

    @Test
    void explicitResearchRequirementIsRetained() throws Exception {
        String source = sessions.createSession("调研任务").id();
        mvc.perform(post("/api/schedules").contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("sourceSessionId", source, "isolated", false, "content", "调研开源实现",
                "runAt", Instant.now().plusSeconds(86400).toString(), "requireResearch", true))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.requirements.automation.requireResearch").value(true));
    }

    @Test
    void scheduleAndSeriesModelOptionsPersistUpdateAndValidate() throws Exception {
        String source = sessions.createSession("模型档接口测试").id();
        String future = Instant.now().plusSeconds(86400).toString();
        var created = mvc
            .perform(post("/api/schedules").contentType("application/json")
                .content(mapper.writeValueAsString(Map.of("sourceSessionId", source, "isolated", false, "name", "高推理检查",
                    "content", "执行复杂分析", "runAt", future, "modelProfileId", "prof_deep", "reasoningEffort", "high"))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.modelProfileId").value("prof_deep"))
            .andExpect(jsonPath("$.reasoningEffort").value("high")).andReturn();
        String id = mapper.readTree(created.getResponse().getContentAsString()).get("id").asText();
        mvc.perform(put("/api/schedules/" + id).contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("modelProfileId", "prof_fast", "reasoningEffort", "low"))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.modelProfileId").value("prof_fast"))
            .andExpect(jsonPath("$.reasoningEffort").value("low"));
        mvc.perform(put("/api/schedules/" + id).contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("reasoningEffort", "ultra")))).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.message").isNotEmpty());
        mvc.perform(post("/api/schedules").contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("sourceSessionId", source, "isolated", false, "content", "非法力度",
                "runAt", future, "reasoningEffort", "extreme"))))
            .andExpect(status().isBadRequest());

        var task = Map.of("name", "每日分析", "sourceSessionId", source, "content", "检查变更", "runAt", future, "timezone",
            "Asia/Shanghai", "isolated", false, "modelProfileId", "prof_deep", "reasoningEffort", "max");
        var seriesResp = mvc
            .perform(post("/api/automation/series").contentType("application/json")
                .content(mapper.writeValueAsString(Map.of("task", task, "cron", "0 0 9 * * *", "misfire", "ONCE"))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.modelProfileId").value("prof_deep"))
            .andExpect(jsonPath("$.reasoningEffort").value("max"))
            .andExpect(jsonPath("$.task.modelProfileId").value("prof_deep"))
            .andExpect(jsonPath("$.task.reasoningEffort").value("max")).andReturn();
        String seriesId = mapper.readTree(seriesResp.getResponse().getContentAsString()).get("id").asText();
        var updatedTask = Map.of("name", "每日分析", "sourceSessionId", source, "content", "检查变更", "runAt", future,
            "timezone", "Asia/Shanghai", "isolated", false, "modelProfileId", "prof_fast", "reasoningEffort", "medium");
        mvc.perform(put("/api/automation/series/" + seriesId).contentType("application/json")
            .content(mapper.writeValueAsString(
                Map.of("version", 1, "task", updatedTask, "cron", "0 0 10 * * *", "misfire", "SKIP"))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.modelProfileId").value("prof_fast"))
            .andExpect(jsonPath("$.reasoningEffort").value("medium"));
        mvc.perform(put("/api/automation/series/" + seriesId).contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("version", 2, "task", updatedTask, "cron", "0 0 10 * * *",
                "misfire", "SKIP", "reasoningEffort", "turbo"))))
            .andExpect(status().isBadRequest());
        // 暂停中的周期计划拒绝 run_now
        mvc.perform(post("/api/automation/series/" + seriesId).contentType("application/json")
            .content("{\"version\":2,\"action\":\"pause\"}")).andExpect(status().isOk());
        mvc.perform(post("/api/automation/series/" + seriesId + "/run-now")).andExpect(status().isConflict());
        // 取消后的一次性任务拒绝 run_now
        mvc.perform(post("/api/schedules/" + id + "/control").contentType("application/json")
            .content("{\"action\":\"cancel\"}")).andExpect(status().isOk());
        mvc.perform(post("/api/schedules/" + id + "/run-now")).andExpect(status().isConflict());
    }

    @Test
    void resultRoutesPersistReadStateAndRejectStaleActions() throws Exception {
        String source = sessions.createSession("收件测试").id();
        sessions.publish(source, "result_api_run", new RunCompleted("完成验证", List.of("a.java"), List.of("test")));
        var response = mvc.perform(get("/api/results/result_api_run")).andExpect(status().isOk())
            .andExpect(jsonPath("$.item.read").value(false)).andExpect(jsonPath("$.verification").value("UNKNOWN"))
            .andReturn();
        String revision =
            mapper.readTree(response.getResponse().getContentAsString()).get("item").get("revision").asText();
        mvc.perform(post("/api/results/result_api_run/receipt").contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("revision", revision, "action", "read"))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.read").value(true))
            .andExpect(jsonPath("$.handled").value(false));
        mvc.perform(post("/api/results/result_api_run/receipt").contentType("application/json")
            .content("{\"revision\":\"stale\",\"action\":\"handle\"}")).andExpect(status().isConflict());
        mvc.perform(get("/api/results/research/" + source)).andExpect(status().isOk()).andExpect(content().json("[]"));
    }

    @Test
    void defaultIsolationRejectsNonGitDirectoryWithoutCreatingSession() throws Exception {
        var folder = Files.createTempDirectory("pilot-no-git-");
        try {
            String source = sessions.createSession("非 Git 目录", folder.toString()).id();
            int count = sessions.list().size();
            mvc.perform(post("/api/schedules").contentType("application/json")
                .content(mapper.writeValueAsString(Map.of("sourceSessionId", source, "content", "检查目录", "runAt",
                    Instant.now().plusSeconds(86400).toString()))))
                .andExpect(status().isBadRequest());
            Assertions.assertEquals(count, sessions.list().size());
        } finally {
            Files.delete(folder);
        }
    }

    @Test
    void recurringPlanRejectsMissingNullAndUnknownMisfireWithBadRequest() throws Exception {
        String source = sessions.createSession("错过策略校验").id();
        var task = Map.of("name", "每天维护", "sourceSessionId", source, "content", "检查既有链路", "runAt",
            Instant.now().plusSeconds(86400).toString(), "timezone", "Asia/Shanghai", "isolated", false);
        // 省略字段
        mvc.perform(post("/api/automation/series").contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("task", task, "cron", "0 0 9 * * *"))))
            .andExpect(status().isBadRequest());
        // 显式 null
        mvc.perform(post("/api/automation/series").contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("task", task, "cron", "0 0 9 * * *", "misfire", ""))
                .replace("\"misfire\":\"\"", "\"misfire\":null")))
            .andExpect(status().isBadRequest());
        // 未知值
        mvc.perform(post("/api/automation/series").contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("task", task, "cron", "0 0 9 * * *", "misfire", "LATER"))))
            .andExpect(status().isBadRequest());
        // 两个合法值都成功
        for (String misfire : List.of("ONCE", "SKIP")) {
            mvc.perform(post("/api/automation/series").contentType("application/json")
                .content(mapper.writeValueAsString(Map.of("task", task, "cron", "0 0 9 * * *", "misfire", misfire))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.misfire").value(misfire));
        }
    }

    @Test
    void recurringAndTemplateRoutesValidateAndControlWithoutLaunchingModels() throws Exception {
        String source = sessions.createSession("周期 API 测试").id();
        var task = Map.of("name", "每天维护", "sourceSessionId", source, "content", "检查既有链路", "runAt",
            Instant.now().plusSeconds(86400).toString(), "timezone", "Asia/Shanghai", "isolated", false);
        var response = mvc
            .perform(post("/api/automation/series").contentType("application/json")
                .content(mapper.writeValueAsString(Map.of("task", task, "cron", "0 0 9 * * *", "misfire", "ONCE"))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("ACTIVE")).andReturn();
        String id = mapper.readTree(response.getResponse().getContentAsString()).get("id").asText();
        mvc.perform(post("/api/automation/series/" + id).contentType("application/json")
            .content("{\"version\":1,\"action\":\"pause\"}")).andExpect(status().isOk())
            .andExpect(jsonPath("$.state").value("PAUSED"));
        mvc.perform(post("/api/automation/series/" + id).contentType("application/json")
            .content("{\"version\":1,\"action\":\"resume\"}")).andExpect(status().isConflict());
        mvc.perform(post("/api/automation/times").contentType("application/json").content(
            "{\"localTime\":\"2026-03-08T02:30\",\"timezone\":\"America/New_York\",\"cron\":\"0 30 2 * * *\"}"))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/automation/templates").contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("version", 0, "name", "维护模板", "task", task))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1))
            .andExpect(jsonPath("$.task.sourceSessionId").doesNotExist());
    }

    @Test
    void searchAndBookmarkRoutesUsePersistedEventIdentity() throws Exception {
        String source = sessions.createSession("检索 API 测试").id();
        sessions.publish(source, "search_api_run", new RunStarted("检索特有词和中文路径"));
        mvc.perform(get("/api/library/search").param("q", "检索特有词")).andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].sessionId").value(source));
        mvc.perform(put("/api/library/" + source + "/bookmarks/1")).andExpect(status().isOk())
            .andExpect(jsonPath("$.sequence").value(1));
        mvc.perform(get("/api/library/" + source + "/bookmarks")).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].sequence").value(1));
        mvc.perform(delete("/api/library/" + source + "/bookmarks/1")).andExpect(status().isOk());
        mvc.perform(put("/api/library/" + source + "/bookmarks/9999")).andExpect(status().isBadRequest());
    }

    @Test
    void notificationSettingsUseVersionChecksAndRejectInvalidEndpoints() throws Exception {
        var response = mvc.perform(get("/api/deliveries/settings")).andExpect(status().isOk()).andReturn();
        long version = mapper.readTree(response.getResponse().getContentAsString()).get("version").asLong();
        mvc.perform(put("/api/deliveries/settings").contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("version", version, "desktop", true, "webhookUrl", ""))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.desktop").value(true));
        mvc.perform(put("/api/deliveries/settings").contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("version", version, "desktop", false, "webhookUrl", ""))))
            .andExpect(status().isConflict());
        mvc.perform(put("/api/deliveries/settings").contentType("application/json")
            .content(mapper
                .writeValueAsString(Map.of("version", version + 1, "desktop", false, "webhookUrl", "file:///invalid"))))
            .andExpect(status().isBadRequest());
    }
}
