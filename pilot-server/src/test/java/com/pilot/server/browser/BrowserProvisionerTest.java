package com.pilot.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BrowserProvisionerTest {
    @Test
    void findsNodeUnderNvmPreferringHighestSemverWhenPathEmpty(@TempDir Path home) throws Exception {
        Path v18 = createExecutable(home.resolve(".nvm/versions/node/v18.20.4/bin/node"));
        Path v22 = createExecutable(home.resolve(".nvm/versions/node/v22.14.0/bin/node"));
        assertNotNull(v18);
        Path found = BrowserProvisioner.findNode("", Map.of("PATH", ""), home, false);
        assertEquals(v22, found, "非登录壳缺 PATH 时应探测 ~/.nvm 并优先选择最新 Node 版本");
    }

    @Test
    void findsNodeUnderVoltaFnmAndMiseFallbackDirectories(@TempDir Path root) throws Exception {
        Path voltaHome = Files.createDirectories(root.resolve("home-volta"));
        Path voltaNode = createExecutable(voltaHome.resolve(".volta/bin/node"));
        assertEquals(voltaNode, BrowserProvisioner.findNode("", Map.of("PATH", ""), voltaHome, false));

        Path fnmHome = Files.createDirectories(root.resolve("home-fnm"));
        Path fnmNode = createExecutable(fnmHome.resolve(".fnm/aliases/default/bin/node"));
        assertEquals(fnmNode, BrowserProvisioner.findNode("", Map.of("PATH", ""), fnmHome, false));

        Path miseHome = Files.createDirectories(root.resolve("home-mise"));
        Path miseNode = createExecutable(miseHome.resolve(".mise/shims/node"));
        assertEquals(miseNode, BrowserProvisioner.findNode("", Map.of("PATH", ""), miseHome, false));
    }

    @Test
    void findsWindowsNodeFromVoltaAndNvmSymlink(@TempDir Path root) throws Exception {
        Path localAppData = Files.createDirectories(root.resolve("localappdata"));
        Path voltaExe = Files.createDirectories(localAppData.resolve("Volta/bin")).resolve("node.exe");
        Files.writeString(voltaExe, "stub");
        Path foundVolta =
            BrowserProvisioner.findNode("", Map.of("PATH", "", "LOCALAPPDATA", localAppData.toString()), root, true);
        assertEquals(voltaExe, foundVolta);

        Path nvmSymlink = Files.createDirectories(root.resolve("nvm-symlink"));
        Path nvmExe = nvmSymlink.resolve("node.exe");
        Files.writeString(nvmExe, "stub");
        Path foundNvm =
            BrowserProvisioner.findNode("", Map.of("PATH", "", "NVM_SYMLINK", nvmSymlink.toString()), root, true);
        assertEquals(nvmExe, foundNvm);
    }

    private static Path createExecutable(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "#!/bin/sh\necho v22\n");
        file.toFile().setExecutable(true);
        return file;
    }
}
