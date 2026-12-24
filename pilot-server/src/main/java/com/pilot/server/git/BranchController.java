package com.pilot.server.git;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.model.Session;
import com.pilot.kit.util.Checks;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.run.RunStarter;
import com.pilot.server.session.lookup.SessionLookup;

/**
 * 在当前工作区创建并切换 Git 分支；未提交改动仍在当前工作区。
 */
@RestController
@RequestMapping("/api/sessions/{id}/branch")
public class BranchController {

    private static final Duration GIT_TIMEOUT = Duration.ofSeconds(10); // 分支切换命令超时时长
    private static final int MAX_GIT_OUTPUT_BYTES = 16_384; // git 输出字节上限

    private final SessionService sessions; // 会话查询服务
    private final AgentProperties properties; // 默认工作区配置
    private final RunStarter runs; // 运行槽位与工作区写锁入口

    public BranchController(SessionService sessions, AgentProperties properties, RunStarter runs) {
        this.sessions = Checks.isNotNull(sessions, "sessions 不能为空");
        this.properties = Checks.isNotNull(properties, "properties 不能为空");
        this.runs = Checks.isNotNull(runs, "runs 不能为空");
    }

    /** 在会话对应的仓库里新建分支，并把当前工作区切过去。 */
    @PostMapping
    public BranchResponse create(@PathVariable String id, @RequestBody BranchRequest request) {
        Session session = SessionLookup.require(sessions, id);
        String name = request == null ? null : request.name();
        // 分支名作为单独的命令参数传入，不能让它被 Git 解释成选项。
        Checks.isTrue(
            name != null && !name.isBlank() && name.length() <= 200 && !name.startsWith("-")
                && name.chars().noneMatch(Character::isISOControl),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid branch name"));
        String workspace =
            session.workspace() == null || session.workspace().isBlank() ? properties.workspace() : session.workspace();
        Path root = Path.of(workspace).toAbsolutePath().normalize();
        List<String> command = List.of("git", "-C", root.toString(), "switch", "-c", name);
        // 先占住当前会话，避免用户同时发起另一个任务。
        String slot =
            runs.claimRun(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "请先等待当前运行结束再创建分支"));
        try {
            // 其他对话也可能在改同一目录，不能在它们写文件时切分支。
            for (Session other : sessions.list()) {
                Checks.isTrue(
                    other.id().equals(id) || !root.toString().equals(other.workspace())
                        || runs.activeRun(other.id()).isEmpty(),
                    () -> new ResponseStatusException(HttpStatus.CONFLICT, "同一工作区有其他对话正在运行"));
            }
            // 遍历会话和真正执行之间仍可能有新任务进来，最后要锁住工作区。
            Checks.isTrue(runs.lockWorkspace(slot, root),
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "同一工作区有任务正在运行或回退，请稍后重试"));
            var result = ProcessSupport.captureUtf8(new ProcessBuilder(command), GIT_TIMEOUT, MAX_GIT_OUTPUT_BYTES);
            String branchError = result.output().strip();
            Checks.isTrue(result.exitCode() == 0, () -> new ResponseStatusException(HttpStatus.CONFLICT,
                branchError.isBlank() ? "unable to create branch" : branchError));
            return new BranchResponse(name, root.toString());
        } catch (TimeoutException e) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "git branch creation timed out", e);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "workspace is not a usable git repository", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "git branch creation interrupted", e);
        } finally {
            // 命令超时或被中断也要腾出位置，否则这个对话就无法再运行了。
            runs.abandon(slot);
        }
    }

    public record BranchRequest(String name) {
    }

    public record BranchResponse(String name, String workspace) {
    }
}
