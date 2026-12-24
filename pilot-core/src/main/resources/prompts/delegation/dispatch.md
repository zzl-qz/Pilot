[主从会话委派任务]
- 来源主会话：{{masterTitle}} ({{masterId}})
- 委派编号：{{delegationId}}{{metaLines}}

### 任务目标
{{objective}}{{acceptanceSection}}

### 协同约束
- 严禁通过 delegate_session 反向派发回主会话（{{masterId}}）或其上游会话，防止形成循环委派。
- 完成后请给出清晰的结果摘要、改动文件清单与验证结论，看门狗将自动同步并唤醒主会话验收。
