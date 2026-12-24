package com.pilot.server.skill;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import com.pilot.core.http.PublicHttpUrls;

import lombok.EqualsAndHashCode;
import lombok.Getter;

/**
 * 技能安装来源解析结果：把网页链接或本机目录规范化为仓库地址、版本标识与相对目录。
 */
@Getter
@EqualsAndHashCode
class SkillInstallSource {

    private static final Pattern REPO_SEGMENT = Pattern.compile("[A-Za-z0-9_.-]+"); // 仓库所有者或仓库名合法字符集
    private static final Pattern VALID_REF = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N}._/-]{0,255}"); // 合法分支、标签或提交标识
    private static final Set<String> KNOWN_WEB_HOSTS =
        Set.of("github.com", "gitee.com", "raw.githubusercontent.com"); // 支持网页路径解析的代码托管站
    private static final Set<String> WEB_VIEW_SEGMENTS = Set.of("tree", "blob", "raw"); // 网页链接中的视图路径段

    private final boolean git; // 是否为 Git 远程来源（false 表示本机绝对目录）
    private final String value; // 规范化后的仓库 URL 或本机绝对路径
    private final String ref; // 指定的分支、标签或提交哈希（可为 null）
    private final String path; // 仓库内或目录下的相对路径（空串表示根目录）

    SkillInstallSource(boolean git, String value, String ref, String path) {
        this.git = git;
        this.value = value;
        this.ref = ref;
        this.path = path;
    }

    /** 解析并校验用户输入的来源链接或本机目录，防止把网页地址或越界路径直接交给下游安装器。 */
    static SkillInstallSource parse(String input, String requestedRef, String requestedPath) {
        String text = input == null ? "" : input.strip();
        String ref = requestedRef == null || requestedRef.isBlank() ? null : requestedRef.strip();
        String path = requestedPath == null ? "" : requestedPath.strip();
        if (text.isEmpty()) {
            throw failure("来源不能为空，请提供技能链接或本机目录");
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return parseLocalSource(text, ref, path);
        }
        return parseHttpSource(text, ref, requestedPath, path);
    }

    /** 本机来源直接读指定目录，不根据服务启动位置猜相对路径。 */
    private static SkillInstallSource parseLocalSource(String text, String ref, String path) {
        Path local;
        try {
            local = Path.of(text);
        } catch (RuntimeException e) {
            throw failure("本机路径不合法");
        }
        if (!local.isAbsolute()) {
            throw failure("本机目录要用绝对路径；git 地址必须以 http:// 或 https:// 开头");
        }
        // ref 描述远程仓库的版本，对磁盘上已经存在的文件没有意义。
        if (ref != null) {
            throw failure("本机目录不使用 ref");
        }
        return new SkillInstallSource(false, local.toString(), null, safePath(path));
    }

    /** 先检查链接本身，再按托管站点的地址格式识别仓库和子目录。 */
    private static SkillInstallSource parseHttpSource(String text, String ref, String requestedPath, String path) {
        URI uri;
        try {
            uri = URI.create(text);
        } catch (IllegalArgumentException e) {
            throw failure("技能链接不合法");
        }
        if (uri.getHost() == null || uri.getUserInfo() != null) {
            throw failure("技能链接必须有主机名且不能内嵌凭据");
        }
        try {
            PublicHttpUrls.validateStatic(uri);
        } catch (IOException e) {
            throw failure("技能链接地址被安全策略拒绝：" + e.getMessage());
        }

        // 只对认识的站点拆网页链接，其他站点要用明确的仓库地址。
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        String rawPath = uri.getPath() == null ? "" : uri.getPath();
        List<String> parts = Arrays.stream(rawPath.split("/")).filter(s -> !s.isEmpty()).toList();
        if (KNOWN_WEB_HOSTS.contains(host)) {
            return parseKnownWebHost(uri, host, parts, ref, requestedPath, path);
        }
        if (isUnsupportedWebPath(rawPath)) {
            throw failure("此托管站的网页链接尚不支持，请提供 git 仓库地址并指定 path/ref");
        }
        return finishGitSource(text, ref, path);
    }

    /** 从仓库页面、目录链接或原始文件链接中分出仓库、版本和技能位置。 */
    private static SkillInstallSource parseKnownWebHost(URI uri, String host, List<String> parts, String ref,
        String requestedPath, String path) {
        if (parts.size() < 2) throw failure("技能链接缺少仓库所有者或仓库名");
        String owner = parts.get(0);
        String repo = parts.get(1);
        if (!REPO_SEGMENT.matcher(owner).matches() || !REPO_SEGMENT.matcher(repo).matches()) {
            throw failure("仓库名称不合法");
        }
        // 原始文件的域名不能直接用来克隆，先换回对应的仓库地址。
        String remoteHost = "raw.githubusercontent.com".equals(host) ? "github.com" : host;
        String normalizedUrl = uri.getScheme() + "://" + remoteHost + "/" + owner + "/" + repo;
        int start = resolveWebRefIndex(host, parts);
        if (start < 0) return finishGitSource(normalizedUrl, ref, normalizeSkillFilePath(path));

        if (parts.size() <= start) throw failure("链接缺少分支或提交版本");
        // 分支名里也能带斜杠，用户明确给出完整版本时按它的长度切分。
        String tail = String.join("/", parts.subList(start, parts.size()));
        String urlRef = ref == null ? parts.get(start) : ref;
        if (!tail.equals(urlRef) && !tail.startsWith(urlRef + "/")) {
            throw failure("链接中的版本与 ref 不一致；带斜杠分支请显式提供完整 ref");
        }
        String effectivePath = (requestedPath == null || requestedPath.isBlank())
            ? (tail.equals(urlRef) ? "" : tail.substring(urlRef.length() + 1)) : path;
        return finishGitSource(normalizedUrl, urlRef, normalizeSkillFilePath(effectivePath));
    }

    private static SkillInstallSource finishGitSource(String url, String ref, String path) {
        if (ref != null && (!VALID_REF.matcher(ref).matches() || ref.contains(".."))) {
            throw failure("ref 不是有效的分支、标签或提交标识");
        }
        return new SkillInstallSource(true, url, ref, safePath(path));
    }

    /** 原始文件链接和网页链接里的版本位置不同，只有仓库地址时没有这一段。 */
    private static int resolveWebRefIndex(String host, List<String> parts) {
        if ("raw.githubusercontent.com".equals(host)) {
            return 2;
        }
        if (parts.size() > 2 && WEB_VIEW_SEGMENTS.contains(parts.get(2))) {
            return 3;
        }
        if (parts.size() > 2) {
            throw failure("请提供仓库、技能目录或 SKILL.md 链接");
        }
        return -1;
    }

    /** 用户即使选了 SKILL.md 也要安装整个目录，旁边还可能有脚本和资源。 */
    private static String normalizeSkillFilePath(String path) {
        if (path.endsWith("/SKILL.md")) {
            return path.substring(0, path.length() - 9);
        }
        if ("SKILL.md".equals(path)) {
            return "";
        }
        if (path.endsWith(".md")) {
            throw failure("文件链接必须指向 SKILL.md，安装会保留整个技能目录");
        }
        return path;
    }

    private static boolean isUnsupportedWebPath(String rawPath) {
        return rawPath.contains("/tree/") || rawPath.contains("/blob/") || rawPath.contains("/raw/")
            || rawPath.endsWith(".md") || rawPath.endsWith(".md/");
    }

    /** 技能路径只能指定仓库里的相对目录，按不同系统的路径写法一起检查。 */
    private static String safePath(String path) {
        if (path.isEmpty()) {
            return "";
        }
        if (path.startsWith("/") || path.contains("\\") || path.contains(":") || path.indexOf('\0') >= 0
            || Arrays.stream(path.split("/", -1)).anyMatch(p -> p.isEmpty() || ".".equals(p) || "..".equals(p))) {
            throw failure("技能 path 必须是仓库内的相对目录，不能包含穿越路径");
        }
        return path;
    }

    private static SkillInstallService.InstallException failure(String message) {
        return new SkillInstallService.InstallException(message);
    }
}
