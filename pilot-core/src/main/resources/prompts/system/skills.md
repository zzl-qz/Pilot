## 技能
仅在任务明确命中或用户点名时用 `use_skill(name="...")` 加载（未预加载技能可用 `use_skill(query="关键词")` 按需检索）。技能不突破工具边界；Web UI 验收优先用内置 `browser_agent`，不要加载外部浏览器技能。

{{skills}}
