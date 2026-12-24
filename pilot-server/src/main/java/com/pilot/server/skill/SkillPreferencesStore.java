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

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * 技能启用与预加载偏好的本地落盘存储（skills-prefs.json）：原子写入，文件缺失或损坏时回退默认空偏好。
 */
@Component
@Slf4j
public class SkillPreferencesStore {

    private static final ObjectMapper MAPPER =
        JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build(); // 忽略未知字段以兼容旧版本偏好文件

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

    private final PilotDataDir dataDir; // 应用数据目录

    public SkillPreferencesStore(PilotDataDir dataDir) {
        this.dataDir = Checks.isNotNull(dataDir, "dataDir 不能为空");
    }

    /** 读取当前持久化偏好；文件缺失或损坏时安全回退 {@link SkillPreferences#EMPTY}。 */
    public synchronized SkillPreferences load() {
        Path file = prefsFile();
        if (!Files.isRegularFile(file)) {
            return SkillPreferences.EMPTY;
        }
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            // 空文件和还没保存过偏好一样，继续使用技能自带的默认设置。
            if (raw.isBlank()) {
                return SkillPreferences.EMPTY;
            }
            Payload payload = MAPPER.readValue(raw, Payload.class);
            if (payload == null) {
                return SkillPreferences.EMPTY;
            }
            // 分开保存主动固定、主动取消固定和停用，不能把未选择当成取消固定。
            return new SkillPreferences(toSet(payload.getPinnedBuiltins()), toSet(payload.getUnpinnedBuiltins()),
                toSet(payload.getDisabledSkills()));
        } catch (IOException | RuntimeException e) {
            log.warn("读取技能偏好配置失败，已回退默认配置：{}", file, e);
            return SkillPreferences.EMPTY;
        }
    }

    /** 设置单个技能的启用或禁用状态。 */
    public synchronized SkillPreferences setEnabled(String name, boolean enabled) {
        return update(name, enabled, null);
    }

    /** 原子更新单个技能的启用与常驻预加载状态并落盘。 */
    public synchronized SkillPreferences update(String name, Boolean enabled, Boolean eager) {
        String normalized = normalizeName(name);
        Checks.isTrue(!normalized.isEmpty(), "技能名不能为空");
        SkillPreferences current = load();
        if (enabled == null && eager == null) {
            return current;
        }

        Set<String> pinned = new LinkedHashSet<>(current.pinnedBuiltins());
        Set<String> unpinned = new LinkedHashSet<>(current.unpinnedBuiltins());
        Set<String> disabled = new LinkedHashSet<>(current.disabledSkills());
        // 固定时撤掉之前的取消标记，除非明确停用，否则也会恢复启用。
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
        // 单独改启用状态时保留原来的固定选择。
        if (Boolean.TRUE.equals(enabled)) {
            disabled.remove(normalized);
        } else if (Boolean.FALSE.equals(enabled)) {
            disabled.add(normalized);
        }

        SkillPreferences next = new SkillPreferences(pinned, unpinned, disabled);
        save(next);
        return next;
    }

    /** 卸载技能后清理残留偏好条目；未命中时跳过磁盘写入。 */
    public synchronized SkillPreferences remove(String name) {
        String normalized = normalizeName(name);
        if (normalized.isEmpty()) {
            return load();
        }
        SkillPreferences current = load();
        // 这个名字从没改过偏好，就不用重写整个文件。
        if (!current.pinnedBuiltins().contains(normalized) && !current.unpinnedBuiltins().contains(normalized)
            && !current.disabledSkills().contains(normalized)) {
            return current;
        }

        // 卸载时三处记录都要清掉，避免以后同名技能继承旧选项。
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

    /** 各列表排好序再写，修改一个开关时不让其他技能跟着换位置。 */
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

    /** 旧文件里可能有空名字或重复项，清理后保留稳定顺序。 */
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

    @Getter
    @Setter
    private static class Payload {
        private List<String> pinnedBuiltins; // 手动置顶常驻的技能名列表
        private List<String> unpinnedBuiltins; // 手动取消常驻的技能名列表
        private List<String> disabledSkills; // 已禁用的技能名列表

        Payload() {
        }

        Payload(List<String> pinnedBuiltins, List<String> unpinnedBuiltins, List<String> disabledSkills) {
            this.pinnedBuiltins = pinnedBuiltins;
            this.unpinnedBuiltins = unpinnedBuiltins;
            this.disabledSkills = disabledSkills;
        }
    }
}
