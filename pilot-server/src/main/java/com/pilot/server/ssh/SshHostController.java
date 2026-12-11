package com.pilot.server.ssh;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;
import com.pilot.server.api.ApiErrors;
import com.pilot.server.ssh.SshHostService.DirectoryListing;
import com.pilot.server.ssh.SshHostService.ExecResult;
import com.pilot.server.ssh.SshHostService.ProbeResult;
import com.pilot.server.ssh.SshHostService.RemoteTerminalLaunch;

import lombok.RequiredArgsConstructor;

/** SSH 远程 Linux 开发机管理、连通性探测、远程目录浏览、命令执行与交互式终端桥接 REST 接口。 */
@RestController
@RequestMapping("/api/ssh/hosts")
@RequiredArgsConstructor
public class SshHostController {
    private final SshHostService sshHosts;

    public record SaveSshHostRequest(String id, String name, String host, Integer port, String username,
        String identityFile, String remoteWorkspace, String strictHostKeyChecking, Integer connectTimeoutSec,
        String notes) {
        SshHostConfig toConfig() {
            int resolvedPort = port == null ? SshHostConfig.DEFAULT_PORT : port;
            int resolvedTimeout =
                connectTimeoutSec == null ? SshHostConfig.DEFAULT_CONNECT_TIMEOUT_SEC : connectTimeoutSec;
            return new SshHostConfig(id, name, host, resolvedPort, username, identityFile, remoteWorkspace,
                strictHostKeyChecking, resolvedTimeout, notes);
        }
    }

    public record ExecRemoteRequest(String command, String workdir, Integer timeoutSec) {
    }

    public record OpenTerminalRequest(String sessionId) {
    }

    @GetMapping
    public List<SshHostConfig> list() {
        return sshHosts.listHosts();
    }

    @PostMapping
    public SshHostConfig save(@RequestBody(required = false) SaveSshHostRequest request) {
        SaveSshHostRequest body = Checks.isNotNull(request, () -> new IllegalArgumentException("缺少 SSH 主机配置请求体"));
        return sshHosts.saveHost(body.toConfig());
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        boolean deleted = sshHosts.deleteHost(id);
        return Map.of("id", id, "deleted", deleted);
    }

    @PostMapping("/{id}/test")
    public ProbeResult testConnection(@PathVariable String id) {
        return sshHosts.testConnection(id);
    }

    @PostMapping("/{id}/exec")
    public ExecResult exec(@PathVariable String id, @RequestBody(required = false) ExecRemoteRequest request) {
        ExecRemoteRequest body = Checks.isNotNull(request, () -> new IllegalArgumentException("缺少远程执行请求体"));
        return sshHosts.execRemoteCommand(id, body.command(), body.workdir(), body.timeoutSec());
    }

    @GetMapping("/{id}/ls")
    public DirectoryListing listDirectory(@PathVariable String id, @RequestParam(required = false) String path) {
        return sshHosts.listRemoteDirectory(id, path);
    }

    @PostMapping("/{id}/terminal")
    public RemoteTerminalLaunch openTerminal(@PathVariable String id,
        @RequestBody(required = false) OpenTerminalRequest request) throws IOException {
        String sessionId = request == null ? null : request.sessionId();
        return sshHosts.openRemoteTerminal(sessionId, id);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> onBadRequest(IllegalArgumentException error) {
        return ApiErrors.message(HttpStatus.BAD_REQUEST, error.getMessage());
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, String>> onNotFound(NoSuchElementException error) {
        return ApiErrors.message(HttpStatus.NOT_FOUND, error.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> onConflict(IllegalStateException error) {
        return ApiErrors.message(HttpStatus.CONFLICT, error.getMessage());
    }

    @ExceptionHandler({IOException.class, UncheckedIOException.class})
    public ResponseEntity<Map<String, String>> onIoError(Exception error) {
        return ApiErrors.message(HttpStatus.INTERNAL_SERVER_ERROR, error.getMessage());
    }
}
