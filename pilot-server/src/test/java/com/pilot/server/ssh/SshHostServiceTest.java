package com.pilot.server.ssh;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;

import com.pilot.server.ssh.SshHostController.ExecRemoteRequest;
import com.pilot.server.ssh.SshHostController.OpenTerminalRequest;
import com.pilot.server.ssh.SshHostController.SaveSshHostRequest;
import com.pilot.server.ssh.SshHostService.CommandOutcome;
import com.pilot.server.ssh.SshHostService.DirectoryListing;
import com.pilot.server.ssh.SshHostService.ExecResult;
import com.pilot.server.ssh.SshHostService.ProbeResult;
import com.pilot.server.ssh.SshHostService.RemoteTerminalLaunch;

class SshHostServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void configRejectsOptionInjectionMetacharactersAndInvalidPorts() {
        List<String> badHosts = List.of("", "   ", "-oProxyCommand=id", "--evil", "host;rm -rf /", "host name",
            "host\nid", "user@host", "host$(id)", "host`id`");
        for (String host : badHosts) {
            assertThrows(IllegalArgumentException.class,
                () -> new SshHostConfig("", "dev", host, 22, "ubuntu", "", "", "accept-new", 10, ""),
                "Expected bad host rejected: " + host);
        }

        List<String> badUsers =
            List.of("", "  ", "-oProxyCommand=id", "root;id", "dev user", "u\nname", "root@evil", "u=1");
        for (String user : badUsers) {
            assertThrows(IllegalArgumentException.class,
                () -> new SshHostConfig("", "dev", "10.0.0.8", 22, user, "", "", "accept-new", 10, ""),
                "Expected bad username rejected: " + user);
        }

        assertThrows(IllegalArgumentException.class,
            () -> new SshHostConfig("", "dev", "10.0.0.8", 0, "ubuntu", "", "", "accept-new", 10, ""));
        assertThrows(IllegalArgumentException.class,
            () -> new SshHostConfig("", "dev", "10.0.0.8", -22, "ubuntu", "", "", "accept-new", 10, ""));
        assertThrows(IllegalArgumentException.class,
            () -> new SshHostConfig("", "dev", "10.0.0.8", 65536, "ubuntu", "", "", "accept-new", 10, ""));
        assertThrows(IllegalArgumentException.class, () -> new SshHostConfig("", "dev", "10.0.0.8", 22, "ubuntu",
            "-oProxyCommand=id", "", "accept-new", 10, ""));
        assertThrows(IllegalArgumentException.class,
            () -> new SshHostConfig("", "dev", "10.0.0.8", 22, "ubuntu", "", "-rf", "accept-new", 10, ""));
        assertThrows(IllegalArgumentException.class,
            () -> new SshHostConfig("", "dev", "10.0.0.8", 22, "ubuntu", "", "", "yes -oProxyCommand=id", 10, ""));

        SshHostConfig validIpv6 =
            new SshHostConfig("", "", "2001:db8::1", 2222, "dev_user.1", "~/.ssh/id_ed25519", "~/work", "", 0, "gpu");
        assertEquals("dev_user.1@2001:db8::1", validIpv6.displayName());
        assertEquals("accept-new", validIpv6.strictHostKeyChecking());
        assertEquals(10, validIpv6.connectTimeoutSec());
    }

    @Test
    void homePathExpansionAndBinaryResolutionWorkAcrossWindowsAndUnix() {
        assertEquals("/home/alice/.ssh/id_ed25519", SshHostConfig.expandHomePath("~/.ssh/id_ed25519", "/home/alice"));
        assertEquals("C:\\Users\\alice\\.ssh\\id_ed25519",
            SshHostConfig.expandHomePath("~/.ssh/id_ed25519", "C:\\Users\\alice"));
        assertEquals("/Users/bob/.ssh/id_rsa", SshHostConfig.expandHomePath("~\\.ssh\\id_rsa", "/Users/bob/"));
        assertEquals("/etc/ssh/custom_key", SshHostConfig.expandHomePath("/etc/ssh/custom_key", "/home/alice"));

        SshCommandBuilder builder = new SshCommandBuilder();
        Optional<String> winSystemFallback = builder.resolveSshBinary(true, "C:\\Tools", "C:\\Windows",
            p -> p.toString().replace('/', '\\').equalsIgnoreCase("C:\\Windows\\System32\\OpenSSH\\ssh.exe"));
        assertEquals(Optional.of("C:\\Windows\\System32\\OpenSSH\\ssh.exe"), winSystemFallback);

        Optional<String> winOnPath = builder.resolveSshBinary(true, "C:\\Program Files\\Git\\usr\\bin;C:\\Tools",
            "C:\\Windows", p -> p.toString().replace('/', '\\').endsWith("Git\\usr\\bin\\ssh.exe"));
        assertTrue(winOnPath.isPresent());
        assertTrue(winOnPath.get().endsWith("ssh.exe"));

        Optional<String> unixFallback = builder.resolveSshBinary(false, "/custom/bin", "",
            p -> "/usr/bin/ssh".equals(p.toString().replace('\\', '/')));
        assertEquals(Optional.of("/usr/bin/ssh"), unixFallback);

        assertTrue(SshCommandBuilder.missingSshHint(true, false).contains("OpenSSH.Client"));
        assertTrue(SshCommandBuilder.missingSshHint(false, false).contains("openssh-client"));
        assertTrue(SshCommandBuilder.missingSshHint(false, true).contains("/usr/bin/ssh"));
    }

    @Test
    void commandBuilderEnforcesSafeArgvQuotingAndInteractiveMode() {
        SshHostConfig config = new SshHostConfig("ssh-gpu", "GPU Dev", "192.168.10.25", 2222, "dev",
            "~/.ssh/id_ed25519", "/srv/my'app", "yes", 15, "");
        SshCommandBuilder builder = new SshCommandBuilder();

        List<String> execArgv = builder.buildExecCommand(config, "git status", "", "/usr/bin/ssh", "/home/alice");
        assertEquals("/usr/bin/ssh", execArgv.get(0));
        assertTrue(execArgv.contains("BatchMode=yes"));
        assertTrue(execArgv.contains("ConnectTimeout=15"));
        assertTrue(execArgv.contains("ServerAliveInterval=30"));
        assertTrue(execArgv.contains("ServerAliveCountMax=3"));
        assertTrue(execArgv.contains("StrictHostKeyChecking=yes"));
        assertTrue(execArgv.contains("IdentitiesOnly=yes"));
        int keyIndex = execArgv.indexOf("-i");
        assertEquals("/home/alice/.ssh/id_ed25519", execArgv.get(keyIndex + 1));
        int sepIndex = execArgv.indexOf("--");
        assertTrue(sepIndex > 0);
        assertEquals("dev@192.168.10.25", execArgv.get(sepIndex + 1));
        String remoteScript = execArgv.get(sepIndex + 2);
        assertTrue(remoteScript.startsWith("cd -- '/srv/my'\"'\"'app' && ("));
        assertTrue(remoteScript.contains("git status"));

        List<String> interactiveArgv = builder.buildInteractiveCommand(config, "ssh.exe", "C:\\Users\\alice");
        assertTrue(interactiveArgv.contains("-tt"));
        assertFalse(interactiveArgv.contains("BatchMode=yes"));
        assertEquals("C:\\Users\\alice\\.ssh\\id_ed25519", interactiveArgv.get(interactiveArgv.indexOf("-i") + 1));
        assertTrue(interactiveArgv.get(interactiveArgv.size() - 1).contains("exec \"${SHELL:-/bin/sh}\" -l"));

        String posixLine =
            builder.formatShellLaunchLine(List.of("/usr/bin/ssh", "-tt", "--", "dev@host"), "/bin/zsh", false);
        assertTrue(posixLine.startsWith("exec '/usr/bin/ssh' '-tt' '--' 'dev@host'"));
        String psLine = builder.formatShellLaunchLine(List.of("ssh.exe", "-tt", "--", "dev@host"), "pwsh.exe", true);
        assertTrue(psLine.startsWith("& 'ssh.exe' '-tt' '--' 'dev@host'"));
        String cmdLine = builder.formatShellLaunchLine(List.of("ssh.exe", "-tt", "--", "dev@host"), "cmd.exe", true);
        assertTrue(cmdLine.startsWith("\"ssh.exe\" \"-tt\" \"--\" \"dev@host\""));
    }

    @Test
    void storePersistsCrudAtomicallyAndSurvivesReload() throws IOException {
        Path file = tempDir.resolve("nested").resolve("ssh-hosts.json");
        SshHostStore store = new SshHostStore(file);
        assertTrue(store.list().isEmpty());

        SshHostConfig saved = store.save(new SshHostConfig("", "Build Box", "build.internal", 22, "builder",
            "~/.ssh/id_ed25519", "~/src", "accept-new", 12, "linux x86_64"));
        assertTrue(saved.id().startsWith("ssh-"));
        assertTrue(Files.isRegularFile(file));

        SshHostStore reloaded = new SshHostStore(file);
        assertEquals(1, reloaded.list().size());
        assertEquals("Build Box", reloaded.findById(saved.id()).orElseThrow().name());

        SshHostConfig updated = reloaded.save(new SshHostConfig(saved.id(), "Build Box v2", "build.internal", 2200,
            "builder", "~/.ssh/id_ed25519", "/opt/work", "yes", 20, "updated"));
        assertEquals(2200, updated.port());
        assertEquals(1, reloaded.list().size());

        assertTrue(reloaded.delete(saved.id()));
        assertFalse(reloaded.delete(saved.id()));
        assertTrue(reloaded.list().isEmpty());

        Files.writeString(file, "{corrupt json", StandardCharsets.UTF_8);
        assertTrue(reloaded.list().isEmpty());
    }

    @Test
    void serviceProbesConnectivityAndClassifiesFailures() {
        TestHarness harness = newHarness();
        String hostId = harness.host.id();

        harness.runner.set((cmd, timeout, maxBytes) -> new CommandOutcome(0,
            "__PILOT_UNAME__=Linux devbox 6.8.0-45-generic x86_64 GNU/Linux\n"
                + "__PILOT_PWD__=/home/ubuntu\n__PILOT_WS__=EXISTS\n",
            false));
        ProbeResult okProbe = harness.service.testConnection(hostId);
        assertTrue(okProbe.reachable());
        assertEquals("EXISTS", okProbe.workspaceStatus());
        assertTrue(okProbe.remoteOs().contains("Linux devbox"));
        assertEquals("/home/ubuntu", okProbe.remotePwd());

        harness.runner.set((cmd, timeout, maxBytes) -> new CommandOutcome(255,
            "ubuntu@dev.example.com: Permission denied (publickey).", false));
        ProbeResult authFail = harness.service.testConnection(hostId);
        assertFalse(authFail.reachable());
        assertTrue(authFail.hint().contains("authorized_keys"));

        harness.runner.set((cmd, timeout, maxBytes) -> {
            throw new TimeoutException("timed out");
        });
        ProbeResult timeoutProbe = harness.service.testConnection(hostId);
        assertFalse(timeoutProbe.reachable());
        assertTrue(timeoutProbe.message().contains("超时"));

        harness.binary.set(Optional.empty());
        ProbeResult missingBin = harness.service.testConnection(hostId);
        assertFalse(missingBin.reachable());
        assertTrue(missingBin.message().contains("OpenSSH"));

        assertThrows(NoSuchElementException.class, () -> harness.service.testConnection("nonexistent"));
    }

    @Test
    void serviceListsDirectoryExecutesCommandsAndBridgesTerminal() throws IOException {
        TestHarness harness = newHarness();
        String hostId = harness.host.id();

        harness.runner.set((cmd, timeout, maxBytes) -> new CommandOutcome(0,
            String.join("\n", "__PILOT_DIR__=/home/ubuntu/repo", "total 16",
                "drwxr-xr-x 4 ubuntu ubuntu 4096 Dec 10 09:00 .", "drwxr-xr-x 8 ubuntu ubuntu 4096 Dec 10 09:00 ..",
                "drwxr-xr-x 2 ubuntu ubuntu 4096 Dec 10 09:00 src",
                "-rw-r--r-- 1 ubuntu ubuntu 1280 Dec 10 09:05 my report.md",
                "lrwxrwxrwx 1 ubuntu ubuntu   12 Dec 10 09:10 latest -> build/out"),
            false));
        DirectoryListing listing = harness.service.listRemoteDirectory(hostId, "");
        assertEquals("/home/ubuntu/repo", listing.path());
        assertEquals(3, listing.entries().size());
        assertEquals("src", listing.entries().get(0).name());
        assertEquals("dir", listing.entries().get(0).kind());
        assertEquals("latest -> build/out", listing.entries().get(1).name());
        assertEquals("symlink", listing.entries().get(1).kind());
        assertEquals("my report.md", listing.entries().get(2).name());
        assertEquals(1280L, listing.entries().get(2).size());

        harness.runner.set((cmd, timeout, maxBytes) -> new CommandOutcome(0, "ok-output\n", true));
        ExecResult execOk = harness.service.execRemoteCommand(hostId, "echo hi", "", 15);
        assertEquals(0, execOk.exitCode());
        assertTrue(execOk.truncated());
        assertEquals("ok-output\n", execOk.output());

        harness.runner
            .set((cmd, timeout, maxBytes) -> new CommandOutcome(255, "Connection closed by remote host", false));
        ExecResult execDisconnect = harness.service.execRemoteCommand(hostId, "make build", "", 15);
        assertEquals(255, execDisconnect.exitCode());
        assertTrue(execDisconnect.hint().contains("断开"));

        RemoteTerminalLaunch launch = harness.service.openRemoteTerminal("sess-1", hostId);
        assertFalse(launch.started());
        assertTrue(launch.command().contains("-tt"));
        assertTrue(launch.command().contains("--"));
        assertTrue(launch.command().contains("ubuntu@dev.example.com"));
        assertTrue(launch.shellCommand().contains("ubuntu@dev.example.com"));
        assertFalse(harness.capturedCommands.isEmpty());
    }

    @Test
    void storePreservesJsonWireSchemaAndHandlesEmptyOrLegacyVersionFiles() throws IOException {
        Path file = tempDir.resolve("wire").resolve("ssh-hosts.json");
        SshHostStore store = new SshHostStore(file);
        SshHostConfig saved = store.save(new SshHostConfig("box-1", "GPU", "10.0.0.9", 22, "dev", "~/.ssh/id_ed25519",
            "~/code", "accept-new", 10, "note"));

        String rawJson = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(rawJson.contains("\"version\""));
        assertTrue(rawJson.contains("\"hosts\""));
        assertTrue(rawJson.contains("\"box-1\""));

        Files.writeString(file, "{\"version\":0,\"hosts\":null}\n", StandardCharsets.UTF_8);
        assertTrue(store.list().isEmpty());

        Files.writeString(file, "", StandardCharsets.UTF_8);
        assertTrue(store.list().isEmpty());

        Files.writeString(file, "{corrupt", StandardCharsets.UTF_8);
        assertThrows(IllegalStateException.class, () -> store.save(saved));
    }

    @Test
    void controllerEndpointsAndCrossPlatformKeyPermissionDiagnosticsWork() throws IOException {
        TestHarness harness = newHarness();
        SshHostController controller = new SshHostController(harness.service);
        assertThrows(IllegalArgumentException.class, () -> new SshHostController(null));
        assertThrows(IllegalArgumentException.class, () -> controller.save(null));
        assertThrows(IllegalArgumentException.class, () -> controller.exec(harness.host.id(), null));

        SshHostConfig saved = controller.save(new SaveSshHostRequest("box-2", "Linux Box", "10.0.0.12", null, "ops",
            "~/.ssh/id_ed25519", "~/app", null, null, ""));
        assertEquals(SshHostConfig.DEFAULT_PORT, saved.port());
        assertEquals(SshHostConfig.DEFAULT_CONNECT_TIMEOUT_SEC, saved.connectTimeoutSec());
        assertEquals(2, controller.list().size());

        harness.runner.set((cmd, timeout, maxBytes) -> new CommandOutcome(255,
            "Permissions 0644 for '/home/tester/.ssh/id_ed25519' are too open. UNPROTECTED PRIVATE KEY FILE!", false));
        ProbeResult keyPermFail = controller.testConnection(saved.id());
        assertFalse(keyPermFail.reachable());
        assertTrue(keyPermFail.hint().contains("chmod 600"));
        assertTrue(keyPermFail.hint().contains("Windows"));

        harness.runner.set((cmd, timeout, maxBytes) -> new CommandOutcome(0, "ok\n", false));
        ExecResult execRes = controller.exec(saved.id(), new ExecRemoteRequest("pwd", null, 10));
        assertEquals(0, execRes.exitCode());

        harness.runner.set((cmd, timeout, maxBytes) -> new CommandOutcome(0, "__PILOT_DIR__=/home/ops/app\n", false));
        DirectoryListing ls = controller.listDirectory(saved.id(), null);
        assertEquals("/home/ops/app", ls.path());

        RemoteTerminalLaunch term = controller.openTerminal(saved.id(), new OpenTerminalRequest("ses-9"));
        assertEquals("ses-9", term.sessionId());
        assertFalse(term.started());

        Map<String, Object> del = controller.delete(saved.id());
        assertEquals(Boolean.TRUE, del.get("deleted"));

        assertEquals(HttpStatus.BAD_REQUEST, controller.onBadRequest(new IllegalArgumentException("bad")).getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, controller.onNotFound(new NoSuchElementException("missing")).getStatusCode());
        assertEquals(HttpStatus.CONFLICT, controller.onConflict(new IllegalStateException("conflict")).getStatusCode());
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, controller.onIoError(new IOException("io")).getStatusCode());
    }

    private TestHarness newHarness() {
        SshHostStore store = new SshHostStore(tempDir.resolve("ssh-hosts.json"));
        SshHostConfig host = store.save(new SshHostConfig("linux-1", "Linux Dev", "dev.example.com", 22, "ubuntu",
            "~/.ssh/id_ed25519", "~/repo", "accept-new", 10, ""));
        AtomicReference<SshHostService.SshCommandRunner> runner = new AtomicReference<>();
        AtomicReference<Optional<String>> binary = new AtomicReference<>(Optional.of("/usr/bin/ssh"));
        List<List<String>> captured = new ArrayList<>();
        SshHostService service = new SshHostService(store, new SshCommandBuilder(), (cmd, timeout, maxBytes) -> {
            captured.add(cmd);
            return runner.get().run(cmd, timeout, maxBytes);
        }, null, binary::get, () -> "/home/tester");
        return new TestHarness(host, service, runner, binary, captured);
    }

    private record TestHarness(SshHostConfig host, SshHostService service,
        AtomicReference<SshHostService.SshCommandRunner> runner, AtomicReference<Optional<String>> binary,
        List<List<String>> capturedCommands) {
    }
}
