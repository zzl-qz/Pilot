<system-update>
[策略重置要求] 连续 {{totalFailures}} 次验证未通过（{{context}}）：立即停止局部微调，对照已证伪假设重新核对原始日志与前提条件。
请切换实现/排查策略或仅精准回退误改（保留已验证正确的部分，不要用 git checkout -- 清空全部进度重来），若受环境/外部依赖阻塞则直接向用户汇报。{{worktreeHint}}
</system-update>
