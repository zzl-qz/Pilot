package com.pilot.server.run;

import java.util.Optional;
import java.util.function.Consumer;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.pilot.core.session.SessionService;

import lombok.extern.slf4j.Slf4j;

/**
 * 装配 {@link InterruptedRunRecovery} 使用的重启后 Goal 有界自动续跑启动器（{@code goalAutoResumeLauncher}）。
 *
 * <p>通过 {@link ObjectProvider} 懒解析 {@link RunStarter} 杜绝循环依赖；仅当配置显式开启
 * {@code pilot.recovery.auto-resume-goals=true} 且通过 {@link GoalResumeCircuitBreaker} 熔断校验时，
 * 才经由 {@link RunSubmissionService#resume} 安全占位并异步续跑。
 */
@Configuration(proxyBeanMethods = false)
@Slf4j
public class GoalAutoResumeConfiguration {

    @Bean("goalAutoResumeLauncher")
    public Consumer<String> goalAutoResumeLauncher(SessionService sessions, ObjectProvider<RunStarter> runsProvider) {
        return sessionId -> launchGoalAutoResume(sessions, runsProvider.getIfAvailable(), sessionId);
    }

    static boolean launchGoalAutoResume(SessionService sessions, RunStarter runs, String sessionId) {
        if (sessions == null || runs == null || sessionId == null || sessionId.isBlank()) {
            return false;
        }
        if (!runs.resumable(sessionId)) {
            log.info("会话 {} 当前不可续跑（无对话记忆或已有活跃运行），跳过重启自动续跑", sessionId);
            return false;
        }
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
