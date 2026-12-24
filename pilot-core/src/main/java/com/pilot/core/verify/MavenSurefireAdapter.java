package com.pilot.core.verify;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import com.pilot.core.quality.VerificationCheck;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.extern.slf4j.Slf4j;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * Maven Surefire 结构化验证适配器：支持单模块与多模块 TEST-*.xml 机器报告及防重复计数的控制台汇总
 */
@Slf4j
public class MavenSurefireAdapter implements VerifyAdapter {

    private static final Pattern SUMMARY_PATTERN = Pattern.compile(
            "(?m)^(?:\\[INFO\\]|\\[ERROR\\])?\\s*Tests run:\\s*(\\d+),\\s*Failures:\\s*(\\d+),"
                    + "\\s*Errors:\\s*(\\d+),\\s*Skipped:\\s*(\\d+)\\s*$"); // Surefire 聚合汇总行（排除单类 -- in 行）
    private static final int MAX_MODULE_SCAN_DEPTH = 6; // 多模块目录递归扫描最大深度
    private static final long MAX_REPORT_BYTES = 16L * 1024 * 1024; // 单个 XML 报告快照哈希大小上限
    private static final Set<String> SKIPPED_SCAN_DIRS = Set.of(
            ".git", "node_modules", "src", ".idea", ".gradle", "dist", "build", "out", ".venv", "venv",
            ".pilot"); // 扫描 Surefire 报告时跳过的目录

    private static class Counters {

        int passed; // 通过用例数
        int failed; // 失败与错误用例总数
        int skipped; // 跳过用例数
    }

    @Override
    public String getAdapterName() {
        return "maven-surefire";
    }

    @Override
    public boolean canVerifyWorkspace(Path workspace) {
        return workspace != null && Files.isRegularFile(workspace.resolve("pom.xml"));
    }

    @Override
    public VerifyReport parseOutput(Path workspace, String rawOutput, int exitCode) {
        return parseOutput(workspace, rawOutput, exitCode, null);
    }

    /**
     * 解析 Surefire XML 与控制台摘要；指定 notBefore 时自动忽略早于本轮命令启动前的陈旧 XML 报告
     */
    public VerifyReport parseOutput(Path workspace, String rawOutput, int exitCode, Instant notBefore) {
        // 控制台汇总属于本次进程；工作区内的 XML 可能是别的模块或上次运行留下的
        if (recognizes(Copies.text(rawOutput))) return parseConsoleSummary(rawOutput, exitCode);
        List<Path> reportFiles = findSurefireXmlFiles(workspace, notBefore);
        if (reportFiles.isEmpty()) return parseConsoleSummary(Copies.text(rawOutput), exitCode);
        VerifyReport xml = parseXmlReports(reportFiles, exitCode);
        if (notBefore == null && xml.isPassed()) {
            return new VerifyReport(getAdapterName(), false, 0, 0, 0, List.of(), "报告缺少本次运行的起始快照");
        }
        return xml;
    }

    /**
     * 启动前固定各报告的内容与时间，在进程结束时核对一次，防止轮询旧任务读到后续运行的报告
     */
    public static Supplier<VerifyReport> trackReports(Path root, String command) {
        var selected = VerificationCheck.mavenTestModules(command);
        if (selected.isEmpty()) {
            return () -> null;
        }
        List<String> modules = selected.get();
        Map<Path, String> before = stamps(root, modules);
        return () -> {
            Map<Path, String> after = stamps(root, modules);
            List<Path> fresh = after.entrySet().stream()
                    .filter(e -> !e.getValue().equals(before.get(e.getKey())))
                    .map(Map.Entry::getKey)
                    .sorted()
                    .toList();
            if (fresh.isEmpty()) {
                return new VerifyReport("maven-surefire", false, 0, 0, 0, List.of(), "所选模块没有新测试报告");
            }
            return new MavenSurefireAdapter().parseXmlReports(fresh, 0);
        };
    }

    static boolean recognizes(String output) {
        return SUMMARY_PATTERN.matcher(output).find();
    }

    private static Map<Path, String> stamps(Path root, List<String> modules) {
        Map<Path, String> result = new HashMap<>();
        for (Path file : collectTargetReports(root, modules)) {
            String stamp = readReportStamp(root, file);
            if (stamp != null) result.put(file, stamp);
        }
        return result;
    }

    private static List<Path> collectTargetReports(Path root, List<String> modules) {
        if (modules.isEmpty()) return findSurefireXmlFiles(root, null);
        List<Path> reports = new ArrayList<>();
        for (String module : modules) {
            String name = module.startsWith(":") ? module.substring(1) : module;
            if (!name.matches("[\\p{L}\\p{N}_./-]+") || !root.resolve(name).normalize().startsWith(root)) continue;
            collectXmlFilesInDir(root.resolve(name).resolve("target/surefire-reports"), reports, null);
        }
        return reports;
    }

    private static String readReportStamp(Path root, Path file) {
        try {
            if (!file.toRealPath().startsWith(root) || Files.size(file) > MAX_REPORT_BYTES) return null;
            return Files.getLastModifiedTime(file) + "|" + Sha256.hex(file);
        } catch (IOException transientReport) {
            log.debug("未取得测试报告快照 {}", file, transientReport);
            return null;
        }
    }

    private VerifyReport parseXmlReports(List<Path> reportFiles, int exitCode) {
        Counters counters = new Counters();
        List<TestFailureDetail> failures = new ArrayList<>();
        DocumentBuilder builder = createSecureDocumentBuilder();
        for (Path xmlFile : reportFiles) {
            parseSingleXmlReport(builder, xmlFile, counters, failures);
        }
        return buildFinalReport("Maven XML", counters, failures, exitCode);
    }

    private void parseSingleXmlReport(DocumentBuilder builder, Path xmlFile, Counters counters,
            List<TestFailureDetail> failures) {
        try {
            Document document = builder.parse(xmlFile.toFile());
            Element root = document.getDocumentElement();
            int total = parseIntAttribute(root, "tests");
            int failed = parseIntAttribute(root, "failures") + parseIntAttribute(root, "errors");
            int skipped = parseIntAttribute(root, "skipped");
            counters.passed += Math.max(0, total - failed - skipped);
            counters.failed += failed;
            counters.skipped += skipped;
            collectTestcaseFailures(root, failures);
        } catch (IOException | SAXException | NumberFormatException exception) {
            log.warn("解析 Surefire XML {} 失败", xmlFile, exception);
            counters.failed++;
            failures.add(new TestFailureDetail(xmlFile.getFileName().toString(), "", xmlFile.toString(), 0,
                    "Failed to parse Surefire XML: " + exception.getMessage()));
        }
    }

    private static void collectTestcaseFailures(Element suiteRoot, List<TestFailureDetail> failures) {
        NodeList cases = suiteRoot.getElementsByTagName("testcase");
        for (int i = 0; i < cases.getLength(); i++) {
            Element testCase = (Element)cases.item(i);
            Element failureNode = findFailureElement(testCase);
            if (failureNode != null) {
                failures.add(new TestFailureDetail(testCase.getAttribute("classname"), testCase.getAttribute("name"),
                        "", 0, resolveFailureMessage(failureNode)));
            }
        }
    }

    private VerifyReport parseConsoleSummary(String rawOutput, int exitCode) {
        Counters counters = new Counters();
        // 行尾锚定只匹配最终聚合行（跳过带 "-- in ClassName" 的单类行），避免同一套测试被重复累加两遍
        Matcher matcher = SUMMARY_PATTERN.matcher(rawOutput);
        while (matcher.find()) {
            accumulateConsoleMatch(matcher, counters);
        }
        return buildFinalReport("Maven stdout", counters, new ArrayList<>(), exitCode);
    }

    private static void accumulateConsoleMatch(Matcher matcher, Counters counters) {
        int total = parseBoundedInt(matcher.group(1));
        int failed = parseBoundedInt(matcher.group(2)) + parseBoundedInt(matcher.group(3));
        int skipped = parseBoundedInt(matcher.group(4));
        counters.passed += Math.max(0, total - failed - skipped);
        counters.failed += failed;
        counters.skipped += skipped;
    }

    private VerifyReport buildFinalReport(String sourceLabel, Counters counters, List<TestFailureDetail> failures,
            int exitCode) {
        if (exitCode != 0 && failures.isEmpty()) {
            failures.add(new TestFailureDetail("maven", "", "", 0, "Maven exited with code " + exitCode));
        }
        int effectiveFailed = Math.max(counters.failed, failures.size());
        boolean isPassed = exitCode == 0 && effectiveFailed == 0 && counters.passed > 0;
        String summary = sourceLabel + ": passed=" + counters.passed + ", failed=" + effectiveFailed + ", skipped="
                + counters.skipped;
        return new VerifyReport(getAdapterName(), isPassed, counters.passed, effectiveFailed, counters.skipped,
                failures, summary);
    }

    private static List<Path> findSurefireXmlFiles(Path workspace, Instant notBefore) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return List.of();
        }
        Instant cutoff = notBefore == null ? null : notBefore.minusSeconds(2);
        List<Path> discovered = new ArrayList<>();
        collectSubmoduleXmlFiles(workspace, discovered, cutoff);
        discovered.sort(Path::compareTo);
        return discovered;
    }

    private static void collectSubmoduleXmlFiles(Path workspace, List<Path> discovered, Instant cutoff) {
        try {
            Files.walkFileTree(workspace, Set.of(), MAX_MODULE_SCAN_DEPTH, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(workspace)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                    if ("target".equals(name)) {
                        collectXmlFilesInDir(dir.resolve("surefire-reports"), discovered, cutoff);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (SKIPPED_SCAN_DIRS.contains(name) || name.startsWith(".")) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException exception) {
            log.warn("扫描多模块目录 {} 失败", workspace, exception);
        }
    }

    private static void collectXmlFilesInDir(Path reportsDir, List<Path> discovered, Instant cutoff) {
        if (!Files.isDirectory(reportsDir)) {
            return;
        }
        try (Stream<Path> entries = Files.list(reportsDir)) {
            entries.filter(entry -> isSurefireXml(entry, cutoff)).forEach(discovered::add);
        } catch (IOException exception) {
            log.warn("列举 Surefire 目录 {} 失败", reportsDir, exception);
        }
    }

    private static boolean isSurefireXml(Path entry, Instant cutoff) {
        String fileName = entry.getFileName().toString();
        if (!Files.isRegularFile(entry) || !fileName.startsWith("TEST-") || !fileName.endsWith(".xml")) {
            return false;
        }
        if (cutoff == null) {
            return true;
        }
        try {
            return !Files.getLastModifiedTime(entry).toInstant().isBefore(cutoff);
        } catch (IOException e) {
            return false;
        }
    }

    private static DocumentBuilder createSecureDocumentBuilder() {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            return factory.newDocumentBuilder();
        } catch (ParserConfigurationException exception) {
            throw new IllegalStateException("无法初始化安全 XML 解析器：" + exception.getMessage(), exception);
        }
    }

    private static Element findFailureElement(Element testCase) {
        Element failure = findFirstChildElement(testCase, "failure");
        return failure != null ? failure : findFirstChildElement(testCase, "error");
    }

    private static Element findFirstChildElement(Element parent, String tagName) {
        NodeList nodes = parent.getElementsByTagName(tagName);
        return nodes.getLength() > 0 ? (Element)nodes.item(0) : null;
    }

    private static String resolveFailureMessage(Element failureNode) {
        String attrMessage = Copies.trimmed(failureNode.getAttribute("message"));
        if (!attrMessage.isEmpty()) {
            return attrMessage;
        }
        String body = failureNode.getTextContent();
        return body == null ? "Test failed" : body.lines().findFirst().orElse("Test failed").strip();
    }

    private static int parseIntAttribute(Element element, String name) {
        String raw = element.getAttribute(name);
        if (Texts.isBlank(raw)) {
            return 0;
        }
        int parsed = Integer.parseInt(raw.strip());
        Checks.isTrue(parsed >= 0, () -> new NumberFormatException("XML 属性值不能为负数: " + name + "=" + parsed));
        return parsed;
    }

    private static int parseBoundedInt(String rawDigits) {
        try {
            return Integer.parseInt(rawDigits);
        } catch (NumberFormatException overflow) {
            return Integer.MAX_VALUE;
        }
    }
}
