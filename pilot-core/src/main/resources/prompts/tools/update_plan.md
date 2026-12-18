维护多步骤任务计划（纯问答或单文件小改免用）。**调用 `update_plan` 须与同轮只读定位、编辑或验证并行发出，勿单独占一整轮空转**；需审批计划每步须填 `verification`。
同一时间最多一个步骤为 `in_progress`；标 `completed` 前须已通过对应验证，全部完成时置为 `completed`；受阻标 `blocked` 或同意跳过标 `skipped` 并在 `note` 写明原因。
处于 PLANNING 阶段时经 `request_plan_approval` 提交清单，获批后只需更新进度。
