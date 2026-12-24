package com.pilot.server.run;

import java.util.Optional;
import java.util.function.Consumer;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.session.SessionService;
import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * 服务重启后，{@link InterruptedRunRecovery} 选出可以继续的目标，这里负责把它们交给正常的执行流程。
 */
@Configuration(proxyBeanMethods = false)
@Slf4j
public class GoalAutoResumeConfiguration {

    /** 真要续跑时再取 RunStarter，避免服务启动时互相等对方先初始化。 */
    @Bean("goalAutoResumeLauncher")
    public Consumer<String> goalAutoResumeLauncher(SessionService sessions, ObjectProvider<RunStarter> runsProvider) {
        Checks.isNotNull(sessions, "SessionService 不能为空");
        Checks.isNotNull(runsProvider, "RunStarter Provider 不能为空");
        return sessionId -> launchGoalAutoResume(sessions, runsProvider.getIfAvailable(), sessionId);
    }

    /** 走正常的续跑流程，启动恢复也得遵守工作区占用规则。 */
    static boolean launchGoalAutoResume(SessionService sessions, RunStarter runs, String sessionId) {
        if (sessions == null || runs == null || sessionId == null || sessionId.isBlank()) {
            return false;
        }
        // 先排除没有可用记忆或已经在跑的会话。
        if (!runs.resumable(sessionId)) {
            log.info("会话 {} 当前不可续跑（无对话记忆或已有活跃运行），跳过重启自动续跑", sessionId);
            return false;
        }
        // 从检查到投递之间可能有人手动启动，只有实际占到位置才能继续。
        String mode = runs.resumableExecutionMode(sessionId);
        Optional<String> claimed = runs.claimRun(sessionId, mode);
        if (claimed.isEmpty()) {
            log.info("会话 {} 未获取到运行槽位（工作区繁忙或已有运行），跳过重启自动续跑", sessionId);
            return false;
        }
        RunSubmissionService.resume(sessions, runs, sessionId, claimed.get());
        return true;
    }
}
