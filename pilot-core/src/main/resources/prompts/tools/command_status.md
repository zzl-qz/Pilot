查询当前会话中 run_command 返回的任务 ID，返回运行状态和终态退出码；不会重新执行命令。

- waitSeconds 可设 0 到 180；长测试一次等 60–120 秒（命令提前结束会立刻返回），避免高频短轮询。
- RUNNING 或 STOPPING 不表示验证通过；只有 COMPLETED 且退出码为 0 才可报告命令成功。失败、超时、取消、输出超限或服务重启中断要明确说明。
- 使用 command_logs 和上次返回的 nextOffset 继续读取日志。开发服务通常需要保持运行；长测试必须等到终态后再总结验证结果。
- 任务不属于当前会话时（换会话接手、command_tasks 里看到的旧任务），把它的会话 ID 作为 `ownerSessionId` 一起传。
