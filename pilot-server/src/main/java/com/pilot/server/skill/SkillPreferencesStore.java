package com.pilot.server.skill;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 技能启用/预加载偏好的本地落盘存储（{@code <pilot.data.dir>/skills-prefs.json}）。
 *
 * <p>内置技能默认按需发现（{@code eager=false}），或在 frontmatter 声明 {@code eager: true} 时默认常驻单行触发摘要；
 * 用户手动置顶记入 {@code pinnedBuiltins}，取消默认常驻记入 {@code unpinnedBuiltins}；
 * 任意来源技能均可经 {@code disabledSkills} 禁用而不删文件。
 * 写入经同目录临时文件 + 原子替换完成，缺失或损坏时回退默认空偏好，不阻断启动与会话。
 */
@Component
@Slf4j
public class SkillPreferencesStore {
    private static final ObjectMapper MAPPER =
        JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    public record SkillPreferences(Set<String> pinnedBuiltins, Set<String> unpinnedBuiltins,
        Set<String> disabledSkills) {
        public static final SkillPreferences EMPTY = new SkillPreferences(Set.of(), Set.of(), Set.of());

        public SkillPreferences {
            pinnedBuiltins = normalizeSet(pinnedBuiltins);
            unpinnedBuiltins = normalizeSet(unpinnedBuiltins);
            disabledSkills = normalizeSet(disabledSkills);
        }

        public SkillPreferences(Set<String> pinnedBuiltins, Set<String> disabledSkills) {
            this(pinnedBuiltins, Set.of(), disabledSkills);
        }
    }

    private record Payload(List<String> pinnedBuiltins, List<String> unpinnedBuiltins, List<String> disabledSkills) {
    }

    private final PilotDataDir dataDir;

    public SkillPreferencesStore(PilotDataDir dataDir) {
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir");
    }

    /** 读取当前持久化偏好；文件缺失或损坏时安全回退 {@link SkillPreferences#EMPTY}。 */
    public synchronized SkillPreferences load() {
        Path file = prefsFile();
        if (!Files.isRegularFile(file)) {
            return SkillPreferences.EMPTY;
        }
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            if (raw.isBlank()) {
                return SkillPreferences.EMPTY;
            }
            Payload payload = MAPPER.readValue(raw, Payload.class);
            if (payload == null) {
                return SkillPreferences.EMPTY;
            }
            return new SkillPreferences(toSet(payload.pinnedBuiltins()), toSet(payload.unpinnedBuiltins()),
                toSet(payload.disabledSkills()));
        } catch (IOException | RuntimeException e) {
            log.warn("读取技能偏好配置失败，已回退默认配置：{}", file, e);
            return SkillPreferences.EMPTY;
        }
    }

    /** 设置技能启用/禁用状态。 */
    public synchronized SkillPreferences setEnabled(String name, boolean enabled) {
        return update(name, enabled, null);
    }

    /** 原子更新单个技能的启用/预加载状态并落盘。 */
    public synchronized SkillPreferences update(String name, Boolean enabled, Boolean eager) {
        String normalized = normalizeName(name);
        Checks.isTrue(!normalized.isEmpty(), () -> new IllegalArgumentException("技能名不能为空"));
        SkillPreferences current = load();
        if (enabled == null && eager == null) {
            return current;
        }
        Set<String> pinned = new LinkedHashSet<>(current.pinnedBuiltins());
        Set<String> unpinned = new LinkedHashSet<>(current.unpinnedBuiltins());
        Set<String> disabled = new LinkedHashSet<>(current.disabledSkills());
        if (Boolean.TRUE.equals(eager)) {
            pinned.add(normalized);
            unpinned.remove(normalized);
            if (!Boolean.FALSE.equals(enabled)) {
                disabled.remove(normalized);
            }
        } else if (Boolean.FALSE.equals(eager)) {
            pinned.remove(normalized);
            unpinned.add(normalized);
        }
        if (Boolean.TRUE.equals(enabled)) {
            disabled.remove(normalized);
        } else if (Boolean.FALSE.equals(enabled)) {
            disabled.add(normalized);
        }
        SkillPreferences next = new SkillPreferences(pinned, unpinned, disabled);
        save(next);
        return next;
    }

    /** 卸载技能后清理残留偏好条目；未命中时避免无意义的磁盘写入。 */
    public synchronized SkillPreferences remove(String name) {
        String normalized = normalizeName(name);
        if (normalized.isEmpty()) {
            return load();
        }
        SkillPreferences current = load();
        if (!current.pinnedBuiltins().contains(normalized) && !current.unpinnedBuiltins().contains(normalized)
            && !current.disabledSkills().contains(normalized)) {
            return current;
        }
        Set<String> pinned = new LinkedHashSet<>(current.pinnedBuiltins());
        Set<String> unpinned = new LinkedHashSet<>(current.unpinnedBuiltins());
        Set<String> disabled = new LinkedHashSet<>(current.disabledSkills());
        pinned.remove(normalized);
        unpinned.remove(normalized);
        disabled.remove(normalized);
        SkillPreferences next = new SkillPreferences(pinned, unpinned, disabled);
        save(next);
        return next;
    }

    private void save(SkillPreferences prefs) {
        Path file = prefsFile();
        Payload payload = new Payload(prefs.pinnedBuiltins().stream().sorted().toList(),
            prefs.unpinnedBuiltins().stream().sorted().toList(), prefs.disabledSkills().stream().sorted().toList());
        try {
            FileTrees.writeAtomic(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(payload));
        } catch (IOException e) {
            throw new UncheckedIOException("保存技能偏好配置失败：" + file, e);
        }
    }

    private Path prefsFile() {
        return dataDir.file("skills-prefs.json");
    }

    private static Set<String> toSet(Collection<String> values) {
        return values == null ? Set.of() : new LinkedHashSet<>(values);
    }

    private static Set<String> normalizeSet(Collection<String> values) {
        if (values == null || values.isEmpty()) {
            return Set.of();
        }
        List<String> cleaned = values.stream().filter(Objects::nonNull).map(SkillPreferencesStore::normalizeName)
            .filter(item -> !item.isEmpty()).distinct().sorted().toList();
        if (cleaned.isEmpty()) {
            return Set.of();
        }
        return Collections.unmodifiableSet(new LinkedHashSet<>(cleaned));
    }

    private static String normalizeName(String name) {
        return name == null ? "" : name.strip().toLowerCase(Locale.ROOT);
    }
}
