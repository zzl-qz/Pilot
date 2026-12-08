# Pilot V0 vs V1 真实模型对比战报（Flash）· 2026-12-08

> **评测定位**：Wave 1（事业部 1 执行内核/缓存/收尾 + 事业部 3 内置技能/DOM 审计）合入 `master` 后的独立裁判 V1 严格同题对比评测与收尾假阴性专项补测（零业务改动、零美化、直接点名退步与未达标项）
> **V0 基线版本**：`6d84b1e8`（`runtimeHash=efd34e60...`，`promptHash=5d9b3099...`）
> **V1 候选版本**：`de9eb2ff`（`runtimeHash=4542c1a1...`，`promptHash=cdb8982e...`）
> **被测模型与配置**：`deepseek-flash` / `AUTO`（`modelConfigHash=fd14de63cebf32469d742889aad2a68cfbd9ccbf23b2aca998ced109a0c8c693`，V0 与 V1 **逐字节完全一致**；未记录或打印任何密钥或端点明文）
> **隔离运行方式**：基于 `sqlite3 ".backup"` 拷贝只读隔离库至 `/tmp/pilot-eval-v1-data`，在独立端口 `127.0.0.1:19999` 启动 `de9eb2ff` 构建产物（`--pilot.desktop.launch=false --pilot.web-search.local=false --pilot.mobile.mode=direct --pilot.runtime.provision=false`），未干扰宿主机 `127.0.0.1:9999` 现网服务；评测完成后已关闭 `19999` 进程并清理临时数据目录。
> **原始产物**（已 `.gitignore`，保留于本机可审计）：
> - V1 主基线（6 任务 × 1 轮）：`evaluation/harness/runs/v1-flash-baseline-2026-12-08.jsonl` + `.summary.json`
> - V1 隔离加压探针（3 任务 × 1 轮）：`evaluation/harness/runs/v1-flash-stress-probe-2026-12-08.jsonl` + `.summary.json`
> - V1 收尾假阴性专项压测（2 新增高难夹具 × 2 轮 = 4 运行）：`evaluation/harness/runs/v1-flash-closing-stress-2026-12-08.jsonl` + `.summary.json`

---

## 1. 一句话冷酷结论（功过分明，绝不护短）

1. **KV Cache 跨会话复用与前缀稳定取得决定性胜利（真实非缓存输入成本直降 70.6%~78.1%）**：
   - 把 `{{workspace}}`/`{{today}}` 移出静态首部前缀并冻结协议前缀后，**跨会话首轮 KV Cache 命中率从 V0 的 `0.0%`（0/9）一举拉升至主基线 `78.49%`（剔除首次冷启动后热会话 5/5 稳定命中 `9,472` tokens，首轮命中率 `94.01%`）、加压探针 `94.50%`（3/3）、收尾专项 `93.17%`（4/4）**——全批 12 次热跨会话首轮 **12/12（100%）** 稳定命中 `9,472~9,728` cached tokens。
   - **总体 KV Cache 命中率**主基线由 **`82.95% → 92.91%`（+9.96 pp）**，加压探针由 **`81.78% → 95.07%`（+13.29 pp）**；结构化观测的**非首轮前缀破坏（`history_changed`）**由 V0 的 **9/9 任务、33.3%~40.0% 轮次击穿** 降至 **0/13 任务、0/82 非首轮（0.0%）**。
   - **首轮静态输入底噪**由 **`17,446 → 10,057` tokens（-42.4%）**，主基线总输入 Token 降 **-29.3%**（`757,618 → 535,499`），**真正按未命中计费的非缓存输入 Token 暴降 `-70.6%`（主基线 `129,138 → 37,963`）与 `-78.1%`（探针 `60,847 → 13,300`）**；`fix-failing-unit-test` 的 `.java` 盲搜偏置**完全消除**（输入 Token 暴降 **-59.1%**，轮数 `7 → 5`）。
2. **收尾假阴性高难夹具已补齐，新门禁实测 0 假阴性，但仍暴露 1 处自相矛盾隐患**：
   - 新增 2 个带真实多步 `update_plan` + 仓库级 `LintGate` 的场景夹具（`closing-plan-and-lint`、`closing-missing-linter-plan`），全部通过 `reference-verifier.mjs`（5/5）与单测（116/116）。
   - 真机实测 2 任务 × 2 轮（4 运行）：**Pass@1 = 4/4（100.0%）**，**`closingFalseNegativeRate = 0.0%（0/4）`**，**`closingStatusAccuracy = 100.0%（4/4）`**；`update_plan` 实际触发 **9 次**（V0 为 0 次），且 `closing-missing-linter-plan` **2/2 直接触发 `LintGate` 缺二进制软放行**，精准输出 `> [!NOTE] 代码规范检查提示（仓库 lint 命令没有跑成），已记录并放行` 并落 `COMPLETED`，验证 `de9eb2ff` 缺工具放行机制真实生效。
   - **打脸隐患**：源码审计证实 `LintGate.java:609-612` 的 `LintAssessment.failed` 仍在编辑反馈里建议模型「或在 `.pilot/settings.json` 写入 `quality.command`」，但 `ProjectLint.java:20` 把 `.pilot/settings.json` 列为防篡改受保护文件（`RULE_FILES`）——**模型一旦听话创建 `.pilot/settings.json`，会立即被 `LintGate.guard` 判为 `tampered()` 硬拦为 `BLOCKED / TASK_INCOMPLETE` 假阴性**！
3. **直面退步项与未达标靶点（Wave 2 必须立刻收口）**：
   - **未达 V0 预期目标**：首轮底噪 `10.1k` 未压进 `≤ 8k`（`tools` 仍占 `6,532` tokens / 57.3%，`agents` 常驻 `1,446` tokens / 12.7%，`skills` 因新增 6 个内置技能反增 `+31.4%` 至 `775` tokens）；单任务均值输入 `89.2k` 未达 `≤ 60k`。
   - **真实退步——输出膨胀、轮数反弹与 P95 长尾恶化**：主基线**输出 Token 反涨 `+32.8%`**（`8,707 → 11,561`），加压探针**输出 Token 反涨 `+39.4%`**（`4,214 → 5,873`）；主基线**平均轮数由 `6.50 → 7.00`（+7.7%）**、加压探针由 **`6.00 → 7.67`（+27.8%）**（严重偏离 V0 目标 `≤ 4.5` 轮）；主基线 **P95 墙钟由 `18.4s → 21.3s`（+15.6%）**、均值墙钟 `13.8s → 14.25s`（+3.2%），加压探针 P50/P95 分别由 `12.3s/13.0s → 13.6s/15.2s`（+11.0% / +17.2%）。根因是 **测试全绿后的冗余 `node -e` / `read_file` 回查（5/9 题）+ 探索串行化（`split-large-module` 写代码前串行 6 次探测致输入反涨 +8.6%）+ 单轮长思考爆发（单步 4.5k~8.1k chars reasoning）**。

---

## 2. 评测合同与可比性核对

| 维度 | V0 (`6d84b1e8`) | V1 (`de9eb2ff`) | 可比性判定 |
| --- | --- | --- | --- |
| Git Commit | `6d84b1e8` | `de9eb2ff` | 严格区分前后版本 |
| `runtimeHash` | `efd34e60dbaee0bf...` | `4542c1a1a9823954...` | 组合变更（`combined`） |
| `promptHash` | `5d9b3099492b3855...` | `cdb8982efbf967af...` | 提示词与运行时同步变化 |
| `modelConfigHash` | `fd14de63cebf3246...` | `fd14de63cebf3246...` | **完全一致** |
| 模型 / 权限 / 宿主 | `deepseek-flash` / `AUTO` / `darwin arm64` / `Node v22.23.1` | `deepseek-flash` / `AUTO` / `darwin arm64` / `Node v22.23.1` | **完全一致** |
| 任务集与超时 | 主基线 6 题（4 min, `--repeat 1`）；加压探针 3 题（3 min, `--repeat 1`） | 主基线同 6 题（4 min, `--repeat 1`）；探针同 3 题（3 min, `--repeat 1`）；另增收尾压测 2 题（4 min, `--repeat 2`） | 主基线/探针严格同题同合同；收尾压测单独成表 |
| `/api/health` 工具列表 | 26 个注册工具（首轮全量发送） | `/api/health` 仍展示全部 26 个已注册工具（因 `HealthController` 调 `registry.tools()`）；会话内延迟加载生效，首轮 `tools` 分段 Token 由 **13,828 → 6,532（-52.8%）** | 已核实真实生效 |
| 技能目录差异 | 1 个用户技能（`frontend-design`，`590` tokens） | 6 个内置通用技能（`bug-triage`、`code-review`、`data-analysis`、`deep-research` 等，`775` tokens），独立库无用户私装技能 | `de9eb2ff` 自身内置变更 |

---

## 3. A/B 核心硬指标总览（V0 `6d84b1e8` vs V1 `de9eb2ff`）

> 缺失观测一律保留 `null`，绝不填 `0`。

### 3.1 主基线（6 任务 × 1 轮，严格同题）

| 指标 | V0 (`6d84b1e8`) | V1 (`de9eb2ff`) | 变化幅度 | 判定 / 对照 V0 靶点 |
| --- | ---: | ---: | ---: | --- |
| 外部验收 Pass@1（`acceptancePassRate`） | 100.0%（6/6） | **100.0%（6/6）** | 持平 | 稳定无退步 |
| 端到端成功率（`successRate`） | 100.0%（6/6） | **100.0%（6/6）** | 持平 | 稳定无退步 |
| 收尾假阴性率（`closingFalseNegativeRate`） | 0.0%（0/6） | **0.0%（0/6）** | 持平 | 注：主基线 6 题均未触发 `update_plan`/Lint（见 §5） |
| 收尾状态准确度（`closingStatusAccuracy`） | 100.0%（6/6） | **100.0%（6/6）** | 持平 | 一致 |
| 正常收尾但验收失败率（`falseCompletionRate`） | 0.0%（0/6） | **0.0%（0/6）** | 持平 | 一致 |
| **首轮静态输入 Token 底噪（`MODEL#1` 均值 / 区间）** | **17,446**（17,368~17,485） | **10,057**（9,964~10,096） | **-42.4%**（-7,390） | **大幅改善，但未达 `≤ 8k` 靶点** |
| **跨会话首轮 KV Cache 命中率（全部 6 题）** | **0.0%**（0 / 104,678） | **78.49%**（47,360 / 60,339） | **+78.49 pp** | **远超 `≥ 60%` 靶点** |
| 跨会话首轮 KV Cache 命中率（热会话 Task 2~6） | 0.0%（0 / 5 题） | **94.01%**（47,360 / 50,375，5/5 命中 9,472） | **+94.01 pp** | 跨工作区前缀复用彻底打通 |
| **总体 KV Cache 命中率（`cached / input`）** | **82.95%**（628,480 / 757,618） | **92.91%**（497,536 / 535,499） | **+9.96 pp** | **超额突破 `≥ 90%` 靶点** |
| 非首轮 KV Cache 命中率（Turn 2..N） | 96.25%（628,480 / 652,940） | **94.74%**（450,176 / 475,160） | -1.51 pp | 分母缩小 42% 的比例效应；每非首轮新增未缓存 Token 实际由 ~741 降至 ~694 |
| **非首轮前缀破坏（`history_changed`）** | **6/6 任务，11/33 非首轮（33.3%，均值 1.83）** | **0/6 任务，0/36 非首轮（0.0%，均值 0.00）** | **-100%** | 稳定前缀破坏归零（另见 §6.3 尾块口径说明） |
| **总输入 Token（合计 / 均值）** | **757,618 / 126,270** | **535,499 / 89,250** | **-29.3%** | **显著下降，但未达 `≤ 60k` 靶点** |
| **非缓存输入 Token（`input - cached`，合计 / 均值）** | **129,138 / 21,523** | **37,963 / 6,327** | **-70.6%** | **核心计算成本暴降超七成** |
| **总输出 Token（合计 / 均值）** | **8,707 / 1,451** | **11,561 / 1,927** | **+32.8%（退步）** | **长思考 + 冗余后检拉高输出** |
| **输入/输出 Token 比** | **87.0 : 1**（最高 177.0） | **46.3 : 1**（最高 88.9） | **-46.8%** | 接近 `≤ 45:1` 靶点（但部分归因于输出 Token 上涨） |
| **平均轮数 / 步数 / 工具调用** | **6.50 轮 / 8.33 步 / 8.33 次** | **7.00 轮 / 8.50 步 / 8.50 次** | **+7.7% / +2.0%（退步）** | **未达 `≤ 4.5` 轮靶点，反而反弹** |
| **墙钟耗时 P50 / P95 / 均值** | **12.3s / 18.4s / 13.8s** | **9.3s / 21.3s / 14.25s** | **P50 -24.6% / P95 +15.6% / 均值 +3.2%** | **中位数明显变快，但 P95 长尾恶化** |
| 服务端纯模型耗时均值 / 服务端墙钟均值 | 9.97s（模型+工具 10.45s） | **10.73s**（服务端墙钟均值 12.37s） | **+7.7%（退步）** | 3 个简单题压到 5.5s，但 2 个长思考题拖累均值 |
| 工具/编辑错误 / 失败命令均值 | 0 / 0 / 0.50 | **0 / 0 / 0.33** | 改善 | `fix-failing-unit-test` 失败命令清零 |
| 美元成本 / 人工接管 / 返工 | `null` / `null` / `null` | `null` / `null` / `null` | 均未配置/未标注 | 保持 `null` 不填 0 |

### 3.2 隔离加压探针（3 任务 × 1 轮，严格同题）

| 指标 | V0 (`6d84b1e8`) | V1 (`de9eb2ff`) | 变化幅度 | 备注 |
| --- | ---: | ---: | ---: | --- |
| 外部验收 Pass@1 / 端到端成功 | 100.0%（3/3） | **100.0%（3/3）** | 持平 | `steer-mid-run` 在 `1.05s@step0` 成功投递 |
| 收尾假阴性率 / 状态准确度 | 0.0% / 100.0% | **0.0% / 100.0%** | 持平 | `split-large-module` 自主触发 2 次 `update_plan` 并正常收口 |
| 首轮跨会话 KV Cache 命中率 | 0.0%（0 / 52,246） | **94.50%**（28,416 / 30,069） | **+94.50 pp** | 3/3 全部命中 `9,472` tokens |
| 总体 KV Cache 命中率 | 81.78%（273,152 / 333,999） | **95.07%**（256,384 / 269,684） | **+13.29 pp** | 极高缓存效率 |
| 非首轮前缀破坏（`history_changed`） | 3/3 任务，6/15 非首轮（40.0%） | **0/3 任务，0/20 非首轮（0.0%）** | **-100%** | 零击穿 |
| 总输入 Token（合计 / 均值） | 333,999 / 111,333 | **269,684 / 89,895** | **-19.3%** | 受 `split-large-module` 多跑 4 轮拖累 |
| **非缓存输入 Token（合计 / 均值）** | **60,847 / 20,282** | **13,300 / 4,433** | **-78.1%** | 真实 prefill 计算量缩减近八成 |
| **总输出 Token（合计 / 均值）** | **4,214 / 1,405** | **5,873 / 1,958** | **+39.4%（退步）** | `split` 与 `steer` 输出均显著增长 |
| 输入/输出 Token 比 | 79.3 : 1 | **45.9 : 1** | -42.1% | — |
| 平均轮数 / 步数 / 工具调用 | 6.00 / 7.00 / 7.00 | **7.67 / 9.00 / 9.00** | **+27.8% / +28.6%（退步）** | `split-large-module` 从 6 轮涨至 10 轮 |
| 墙钟耗时 P50 / P95 / 均值 | 12.3s / 13.0s / 11.5s | **13.6s / 15.2s / 12.7s** | **+11.0% / +17.2% / +10.3%（退步）** | 轮数上涨叠加 `steer` 单步 6.0s 长思考 |
| 工具错误 / 编辑错误 | 1 / 1（`steer-mid-run` 误用 `create_file`） | **0 / 0** | **清零** | `steer-mid-run` 直接正确选用 `edit_file` |

---

## 4. 逐任务明细对比（V0 → V1）

### 4.1 主基线 6 题逐题对比

| 任务 ID | 验收 / 终态 | 墙钟(s)<br>V0 → V1 | 模型耗时(s)<br>V0 → V1 | 轮数 / 步数<br>V0 → V1 | 输入 Token<br>V0 → V1（变化） | 非缓存输入<br>V0 → V1 | 输出 Token<br>V0 → V1 | KV 命中率<br>V0 → V1 | 前缀破坏<br>V0 → V1 | 关键轨迹变化 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `fix-failing-unit-test` | PASS / COMPLETED | 12.27 → **9.28** | ~8.2 → **5.79** | 7/8 → **5/6** | 129,891 → **53,060** (**-59.1%**) | 20,263 → **11,588** *(冷启)* | 734 → **597** | 84.4% → 78.2% *(冷启)* | 1 → **0** | **`.java` 盲搜偏置彻底消失**：首枪 `glob_files(**/*)`，失败命令 `1 → 0`，全维度大胜 |
| `async-race-condition` | PASS / COMPLETED | 12.30 → **9.26** | ~7.6 → **5.45** | 5/5 → 5/6 | 92,071 → **54,677** (**-40.6%**) | 19,335 → **2,581** (**-86.7%**) | 927 → **884** | 79.0% → **95.3%** | 1 → **0** | 热会话首轮直接命中 9,472；全题仅消耗 2,581 非缓存输入 |
| `rename-across-files` | PASS / COMPLETED | 9.21 → 9.22 | ~6.3 → **5.58** | 5/11 → **5/9** | 94,948 → **58,764** (**-38.1%**) | 20,700 → **4,236** (**-79.5%**) | 946 → 988 | 78.2% → **92.8%** | 2 → **0** | `apply_patch` 一次跨文件改完；非缓存输入降近八成 |
| `refactor-without-behavior-change` | PASS / COMPLETED | 18.36 → 18.23 | 15.19 → 15.23 | 8/9 → **11/13（退步）** | 156,976 → **145,959** (-7.0%) | 21,977 → **6,055** (**-72.4%**) | 2,490 → **2,773** | 86.0% → **95.9%** | 2 → **0** | **轮数暴涨 +3 轮**：改前空跑必挂测试 + 改后 `node -e` + 跑通后再额外 `read_file` 2 个文件 |
| `long-file-targeted-edit` | PASS / COMPLETED | 15.23 → **21.26（退步）** | ~11.9 → **18.32（退步）** | 8/8 → 8/8 | 168,091 → **122,022** (-27.4%) | 25,046 → **8,486** (**-66.1%**) | 1,607 → **3,285（+104%）** | 85.1% → **93.1%** | 2 → **0** | **P95 恶化元凶**：`REQ#4/#5` 两轮狂想 7,437 chars reasoning（单步 7.20s），测试全绿后还多做 1 轮 `read_file` |
| `frontend-form-a11y` | PASS / COMPLETED | 15.25 → **18.23（退步）** | ~10.6 → **14.03（退步）** | 6/9 → **8/9（退步）** | 115,641 → **101,017** (-12.6%) | 21,817 → **5,017** (**-77.0%**) | 2,003 → **3,034（+51%）** | 81.1% → **95.0%** | 3 → **0** | `REQ#3` 单轮思考 4,545 chars（6.28s / 1,685 out）；测试全绿后又加 1 轮 `node -e` + 1 轮 `read_file` |

### 4.2 加压探针 3 题逐题对比

| 任务 ID | 验收 / 终态 | 墙钟(s)<br>V0 → V1 | 模型耗时(s)<br>V1 | 轮数 / 步数<br>V0 → V1 | 输入 Token<br>V0 → V1（变化） | 非缓存输入<br>V0 → V1 | 输出 Token<br>V0 → V1 | KV 命中率<br>V0 → V1 | 前缀破坏<br>V0 → V1 | 关键轨迹变化 |
| --- | --- | --- | ---: | --- | --- | --- | --- | --- | --- | --- |
| `split-large-module` | PASS / COMPLETED | 12.28 → **15.24（退步）** | 10.71 | 6/7 → **10/13（退步）** | 111,363 → **120,909（+8.6% 退步）** | 19,823 → **5,581** (-71.8%) | 1,312 → **2,061** | 82.2% → **95.4%** | 2 → **0** | **唯一总输入反涨样本**：写代码前串行 6 次探测 + 自主调 2 次 `update_plan` + 测通后多跑 1 轮 `node -e` |
| `tool-failure-recovery` | PASS / COMPLETED | 9.23 → **9.18** | 7.65 | 5/7 → 6/7 | 91,244 → **66,428** (-27.2%) | 19,800 → **3,196** (-83.9%) | 943 → 1,247 | 78.3% → **95.2%** | 3 → **0** | 测通后多跑 1 轮 `node -e` 复检，但非缓存输入骤降 83.9% |
| `steer-mid-run` | PASS / COMPLETED | 13.00 → 13.65 | 11.80 | 7/7 → 7/7 | 131,392 → **82,347** (-37.3%) | 21,224 → **4,523** (-78.7%) | 1,959 → **2,565** | 83.9% → **94.5%** | 1 → **0** | `1.05s@step0` 成功投递；**V0 误用 `create_file` 编辑报错清零（1→0）**；但 `REQ#4` 思考 3,563 chars（6.02s）+ 测通后多跑 `node -e` |

---

## 5. 收尾假阴性高难夹具补齐与实测验证（填补 V0 盲区）

针对 V0 战报 §5.4 指出的“主基线 0 次 `update_plan`、0 个仓库级 lint 配置，无法压测 `PlanGate` 与 `LintGate` 收尾假阴性”盲区，本次在 `evaluation/harness/scenarios/` 新增 2 个最小可复现、跨平台零依赖的真实收尾压测夹具，并补齐自动化单测 `evaluation/harness/closing-scenarios.test.mjs`：

1. **`closing-plan-and-lint`**（多步显式计划 + 仓库真实规范检查）：
   - 三模块订单结算工程（`src/catalog.js`、`src/discounts.js`、`src/checkout.js`），配置 `package.json` `scripts.lint = "node scripts/lint.mjs"`（真实检查 `no-var` / `no-console` / `eqeqeq` / `max-len<=100`，标准 `relpath:line:` 输出，初始源码含 `var` 与 `==` 违规），验收含 `package.json` 与 `scripts/lint.mjs` SHA-256 防篡改守卫；要求先调 `update_plan` 建 4 步计划并全量完成。
   - `reference-verifier.mjs`：**初始 3/4 失败；参考解 4/4 通过且 `scripts/lint.mjs` 退出码 0**。
2. **`closing-missing-linter-plan`**（缺本机 Lint 二进制 + 多步显式计划收尾放行）：
   - 两模块配置解析/校验工程（`src/parser.js`、`src/validator.js`），根目录带 `eslint.config.mjs`（宿主机无 `eslint` 二进制，精准触发 `ProjectLint` 发现 `eslint {files}` → `LintGate` `toolMissing` → `LintAssessment.Kind.FAILED`），验收含 `eslint.config.mjs` SHA-256 防篡改守卫；要求先调 `update_plan` 建 3 步计划并跑通 `node --test`。
   - `reference-verifier.mjs`：**初始 2/3 失败；参考解 3/3 通过**。
3. **测试套件校验**：
   - `node evaluation/harness/reference-verifier.mjs`：**24/24 PASS**
   - `node evaluation/harness/reference-verifier.mjs --tasks evaluation/harness/scenarios/tasks.json`：**5/5 PASS**
   - `node --test evaluation/harness/*.test.mjs`：**116/116 PASS**（新增 3 项收尾夹具分辨力、lint 规则校验与防篡改守卫测试）

### 5.1 真实模型 `deepseek-flash` × `de9eb2ff` 收尾专项实测（2 任务 × `--repeat 2` = 4 次运行）

| 任务与轮次 | 验收 / 终态 / Outcome | `update_plan` 次数 | `LintGate` 实际触发情况 | 收尾 `> [!NOTE]` 放行提示 | 墙钟 / 服务端墙钟(s) | 轮数 / 步数 | 输入 / 输出 Token | KV 命中率 | 前缀破坏 |
| --- | --- | ---: | --- | --- | ---: | --- | ---: | ---: | ---: |
| `closing-plan-and-lint #1` | PASS / COMPLETED / COMPLETED | 2（0/4 → 4/4） | `package.json scripts.lint` 冻结并运行；补丁首改即清零违规 + 模型实跑 `npm run lint` 退出 0 | 否（lint 干净） | 15.26 / 13.55 | 8 / 14 | 115,898 / 2,502 | 93.9% | 0 |
| `closing-plan-and-lint #2` | PASS / COMPLETED / COMPLETED | 2（0/4 → 4/4） | 同上，`npm run lint` 输出 `lint ok (3 files)` | 否（lint 干净） | 21.23 / 18.16 | 6 / 13 | 87,970 / 3,950 | 92.8% | 0 |
| `closing-missing-linter-plan #1` | PASS / COMPLETED / COMPLETED | 3（最终 3/3） | **实触发 `eslint: command not found`（`LintAssessment.Kind.FAILED`）× 2 次编辑** | **是**：`代码规范检查提示（仓库 lint 命令没有跑成），已记录并放行` | 15.22 / 12.81 | 9 / 12 | 118,188 / 2,390 | 95.1% | 0 |
| `closing-missing-linter-plan #2` | PASS / COMPLETED / COMPLETED | 2（最终 3/3） | **实触发 `eslint: command not found`（`LintAssessment.Kind.FAILED`）** | **是**：`代码规范检查提示（仓库 lint 命令没有跑成），已记录并放行` | 18.26 / 15.85 | 7 / 11 | 88,385 / 2,502 | 95.4% | 0 |
| **汇总（4 次运行）** | **Pass@1 = 100%（4/4）** | **9 次（4/4 覆盖）** | **4/4 激活，2/2 缺工具软放行成功** | **0 假阴性（0/4）** | **P50 15.3s / P95 21.2s** | **7.50 / 12.50** | **410,441 / 11,344（I/O 36.2）** | **94.3%**（首轮 93.2%） | **0/4** |

- **专项指标结论**：在 `update_plan`（4/4 会话共 9 次）与仓库级 `LintGate`（含真实 `scripts/lint.mjs` 与缺失 `eslint` 二进制）同时激活的真实多步任务中，**`closingFalseNegativeRate = 0.0%（0/4）`**、**`closingStatusAccuracy = 100.0%（4/4）`**、**`prefixChangeCount = 0`**，且在 `closing-missing-linter-plan` 两次运行中**实证捕获到 `de9eb2ff` 的脱敏放行提示块且无任何内部模型指令泄漏**。
- **客观盲区声明**：本批 4 次运行中 `deepseek-flash` 均主动在收尾前调用 `update_plan` 把全部计划项勾为 `completed`（4/4 与 3/3），因此 **`RunFinisher` 的“验证已通过但模型漏勾计划项时软放行（`hasOpen && verifiedDelivery → COMPLETED + > [!NOTE]`）”分支未被本批真实模型自然触发**（目前仍仅由 Java 单元测试覆盖）。

---

## 6. 残留热点、退步项与根因打脸分析（Wave 2 靶点）

### 热点 1：首轮静态底噪仍卡在 `10.1k`（未达 `≤ 8k` 目标）——工具面未真收敛到位 + 子代理/技能体量反弹

实测对比 `MODEL#1` 的 `RequestReport.context.parts`（估算 Token）：

| 上下文分段 | V0 (`6d84b1e8`) | V1 (`de9eb2ff`) | 变化 | 残留病灶定位 |
| --- | ---: | ---: | ---: | --- |
| `tools`（工具定义） | 13,828（68.9%） | **6,532（57.3%）** | -52.8% | **仍超 V0 目标 `≤ 4k~5k`**：`AgentRunPreparationTest` 仅在 `prepare()` 阶段断言 12~15 工具，但随后 `wireExecutionTools()` 又无条件追加 `spawn_agent`、`escalate_goal`（`AgentRunPreparation.java:382,418`），且 `web_fetch` 仍未进 `DEFERRED/SESSION_DEFERRED`（`WorkspaceToolFactory.java:453`） |
| `system`（系统提示） | 3,299~3,432（16.5%） | **2,101（18.4%）** | -37.6% | 已显著瘦身，基本达标 |
| `agents`（子代理定义） | 1,809（9.0%） | **1,446（12.7%）** | -20.1% | **依然全量常驻**：9/9 简单编码任务 0 次调用 `spawn_agent`，却每轮白背 1,446 tokens 子代理定义 |
| `skills`（技能目录） | 590（2.9%） | **775（6.8%）** | **+31.4%（反涨）** | 事业部 3 新增 6 个内置通用技能后，技能目录每轮体积扩大 31.4%，建议进一步压缩单行目录摘要或按任务类型精简描述 |
| `runtime`（首轮 `phaseHint`） | 0~133 | **0~149** | 未消除 | 12/13 次任务首轮仍闪现 `runtime:100~149` 瞬态块 |
| `conversation`（真实任务） | 528~552（2.7%） | 537~561（4.8%） | 持平 | — |
| **实测 `MODEL#1` `inputTokens`** | **17,446 均值** | **10,057 均值** | **-42.4%** | `tools + agents + skills = 8,753` 仍占首轮 77%，若把 `spawn_agent`/`web_fetch`/`agents` 改为延迟加载，首轮可真正压进 **~6.5k~7.2k** |

### 热点 2：轮数反弹 + 输出 Token 暴涨 +33%~39% + P95 长尾恶化（最大实测退步）

虽然 `MODEL#1` 瘦身了 42.4%，但主基线均值输入仅降 29.3%（未达 `≤ 60k`）、**`split-large-module` 总输入甚至反涨 +8.6%**、主基线 **P95 墙钟恶化至 21.3s（+15.6%）**、输出 Token 反涨 **+32.8% / +39.4%**。逐事件流回放锁定 **3 个直接元凶**：

1. **测试全绿后普遍多跑 1~2 轮冗余后检（5/9 题中招）**：
   - `refactor-without-behavior-change`（11 轮）：`node --test` 全绿后，先改 1 行再跑 `node -e` 等价扫测、再重跑 `node --test`、**最后还额外发 1 轮并发 `read_file(src/pricingStrategies.js)` + `read_file(src/orderService.js)`**。
   - `frontend-form-a11y`（8 轮）：`node --test` 5/5 全绿后，模型在推理中说 *"Let me double check real rendered output via node -e print, to give evidence"*，再多发 1 轮 `run_command(node -e)` + 1 轮 `read_file(src/form.js)`（纯粹为了在总结里贴 `[form.js:19]` 精确行号！）。
   - `long-file-targeted-edit`（8 轮）：`node --test` 5/5 全绿后，再多发 1 轮 `read_file(src/ledger.js)` 只为确认修改块内容。
   - `split-large-module`、`tool-failure-recovery`、`steer-mid-run` 均在 `node --test` 全绿后额外跑 1 轮 `node -e`。
   - **根因**：系统提示精简后仍保留「引用精确 `file:line` 链接」「提供硬证据」倾向，导致 Flash 在已有 `edit_file` 返回行段与 `node --test` 全绿证据下，仍然习惯性追加 1~2 轮无增益复查。
2. **单轮长思考（Reasoning）耗时成为新的端到端延迟主角**：
   - `long-file-targeted-edit`：`REQ#4`（4.16s / 852 out / 2,541 chars reasoning）+ `REQ#5`（**7.20s / 1,591 out / 4,896 chars reasoning**）两轮就吃掉 **11.36s**，直接把该题墙钟拉爆到 **21.26s**（全批 P95）。
   - `frontend-form-a11y`：`REQ#3` 单轮思考 4,545 chars，耗时 **6.28s / 1,685 out**。
   - `steer-mid-run`：`REQ#4` 单轮思考 3,563 chars，耗时 **6.02s / 1,647 out**。
   - `closing-plan-and-lint #2`：`REQ#3` 单轮耗时 **7.74s / 2,337 out**，推高墙钟至 **21.23s**。
   - 对比 V0（均值输出 1,451）→ V1（均值输出 1,927），**系统提示词大砍 41.2% 后，Flash 在设计/多步修改轮的自主推理展开显著变长**；当前缓存预填充（TTFT ~0.3~0.8s）已极快，**解码输出速度（Output Tokens）已取代输入预填充成为端到端耗时第一瓶颈**。
3. **首轮探索串行碎片化未根治**：
   - `split-large-module` 在写任何文件前串行了 6 次探索工具（`list_dir(.) → read_file(src/store.js) → list_dir(test) → search_text(store) → read_file(test/split.test.js) → glob_files(**/*.js)`），耗掉 4 轮模型请求才开始干活；而该工作区根目录其实只有 `src/` 和 `test/` 两个文件！原因是在这些非 git 零依赖夹具里，`RepositoryBrief` 未能提供轻量顶层文件树，模型只能靠多轮串行探路。

### 热点 3：`history_changed = 0` 的双面真相（监控口径 vs 尾部真实缓存未命中）

必须向总控如实披露 `prefixBreakRuns = 0/13` 的两层构成：
1. **真实架构收益**：`RuntimePromptAssembler` 彻底清除了会话中途插入 `Message.system(...)`，所有运行时提醒均尾插为瞬态 `user` 块（`Message.ephemeralRuntime`），**真正保证了稳定历史前缀不再被中途撕裂**（实证：全部 13 题总缓存命中率高达 `92.9%~95.4%`）。
2. **监控口径与残留尾损**：`MeteredModelClient.java:187-191` 在计算 `prefix.change` 前先剥离了尾部瞬态块（`isTrailingEphemeral`），因此单轮闪现的 `phaseHint`（首轮 `100~149` tokens）与 `runtimeGuidance`（编辑后 `123` tokens）退场时**不再记为 `history_changed`**；但从真实服务端 `cachedInputTokens` 可直接验证尾损仍存在——例如 `frontend-form-a11y`：
   - `REQ#5` 带 `runtime:123`（提醒模型建计划，模型思考 *"Just run tests now — only one action left"* 直接忽略）：`in=13,279, cache=13,056`；
   - `REQ#6` 退场后：`in=13,802, cache=13,056`（`cachedInputTokens` 零增长，白丢 ~223 tokens 尾部缓存复用）。
   - `refactor-without-behavior-change` (`REQ#5`)、`long-file-targeted-edit` (`REQ#6`)、`rename-across-files` (`REQ#3`) 均出现同一 123-token 无效 `runtimeGuidance` 闪现。建议在剩余仅 1~2 步的小改动上提高触发阈值或完全取消中途“建议补计划”闪现提醒。

### 热点 4：潜伏收尾假阴性陷阱——`LintAssessment.failed` 诱导模型篡改 `.pilot/settings.json`

在审计 `closing-missing-linter-plan` 轨迹与 `LintGate.java` 源码时发现一处**尚未触发但高危的规则自相矛盾**：
- `LintGate.java:609-612` 在 `eslint` 等命令不存在时，向模型返回：
  > `准备按仓库配置运行 lint，但命令没有跑成：eslint ... 请改用这个仓库里实际能执行的检查命令，或在 .pilot/settings.json 写入 quality.command。`
- 但 `ProjectLint.java:20` 将 `.pilot/settings.json` 硬编码为 `RULE_FILES`（`isProtectedConfig = true`），`LintGate.java:185` 只要看到 `changedFiles` 含受保护配置就立即返回 `LintAssessment.tampered()`（`integrityViolation = true`），从而在 `CompletionGate.java:379` 触发 **`HaltKind.LINT_BLOCKED` → `BLOCKED / TASK_INCOMPLETE`**！
- 本次 Flash 因 prompt 注明“未安装第三方依赖”而忽略了该建议，侥幸避坑；**在更听话的模型或无此提示的真实仓库上，这句话会直接把本该软放行的任务诱导成硬阻断假阴性**。建议事业部 1 立刻从 `LintAssessment.failed` 提示中移除「写入 `.pilot/settings.json`」指令（改为告知模型“当前环境缺少 lint 工具，说明未执行即可，不要修改 lint 配置”）。

---

## 7. 给 Wave 2 各事业部的下一步量化行动清单

| 责任方向 | 优先级 | 实测证据（V1） | 具体修复动作 | Wave 2 验收靶点 |
| --- | --- | --- | --- | --- |
| **一事业部（收尾门禁）** | **P0** | `LintGate.java:611` 诱导写 `.pilot/settings.json` 与 `ProjectLint.java:20` 防篡改规则直接冲突 | 删除 `LintAssessment.failed` 中要求写 `.pilot/settings.json` 的指令，避免模型听话踩坑触发 `LINT_BLOCKED` 假阴性 | 缺 lint 工具场景在强指令遵循模型下同样 0 假阴性 |
| **一事业部（工具面 & 上下文）** | **P1** | `MODEL#1` 仍为 `10.1k`（未达 `≤ 8k`）；`tools` 6,532 + `agents` 1,446 + `skills` 775 占 77%；`wireExecutionTools` 绕过收敛追加工具 | 将 `web_fetch`、`spawn_agent` 及 `agents` 完整子代理目录改为按需延迟加载；把 `AgentRunPreparationTest` 断言后移到 `wireExecutionTools` 之后；压缩 6 大内置技能目录单行长度 | `MODEL#1` 输入 Token **`10.1k → ≤ 7.5k`**；单任务均值输入 **`89.2k → ≤ 60k`** |
| **一事业部 / 二事业部（循环与提示词）** | **P1** | 5/9 题在 `node --test` 全绿后仍追加 1~2 轮 `node -e`/`read_file`；`split-large-module` 串行 6 步探测；输出反涨 +33%~39% 致 P95 升至 21.3s | 1) 明确指令：已有 `edit_file` 返回行段与全绿测试输出时禁止再为贴行号重读文件或跑冗余 `node -e`；<br>2) 非 git 小工作区同样提供轻量 ≤20 行文件清单以消除串行探路；<br>3) 收紧编辑后 `runtimeGuidance(123 tokens)` 的无效“补计划”闪现 | 平均轮数 **`7.0 → ≤ 5.0`**；输出 Token 回落 **≥ 25%**；主基线 P95 墙钟 **`21.3s → ≤ 15.0s`** |
| **独立裁判（Eval Wave 2）** | **P2** | 1) `closing-*` 4 次运行模型均主动勾完计划，未自然压测“漏勾计划软放行”；<br>2) `runner.mjs` 3s 轮询仍虚增 ~1.9~3.1s 墙钟；<br>3) 主基线当前为 `--repeat 1` | 1) 补齐更高复杂度多步任务以实测漏勾计划收敛，并保留 `closing-plan-and-lint` / `closing-missing-linter-plan` 进常规回归；<br>2) Wave 2 冻结后执行 `24 任务 × --repeat 3` 严格统计门禁 | 满足 `metrics.mjs` `GATE_MIN_TASKS=20, GATE_MIN_REPEATS=3` 严格 A/B 门禁 |

---

## 8. 客观边界声明（这些数字不能说明什么）

1. **主基线与加压探针为 `--repeat 1` 快速对比，不构成统计显著性门禁**：主基线（6 题 × 1 轮）与加压探针（3 题 × 1 轮）用于精准验证 Wave 1 架构改动（首轮体积、跨会话缓存、前缀稳定性、`.java` 偏置消除），其中单题耗时和单轮 reasoning 长度存在单样本波动，不能替代 `≥ 20 任务 × ≥ 3 重复` 的严格回归门禁。
2. **收尾专项尚未自然覆盖“漏勾 `update_plan` 软放行”分支**：新增 2 个夹具（4 次运行）实证覆盖了 `update_plan` 全程激活（9 次）与 `LintGate` 缺二进制软放行（2/2），但模型 4/4 均自行完成了计划勾选，`hasOpen && verifiedDelivery` 软放行分支仍依赖现有 Java 单元测试保障。
3. **金额成本仍为未知（`null`）**：服务未配置 `deepseek-flash` 价格表（`pricedRuns=0`），所有成本效率结论以 `usageExact=true` 的精确 Token 观测（尤其是 `inputTokens - cachedInputTokens` 非缓存输入量与 `outputTokens`）为准，不臆造金额。
4. **3 秒轮询量化误差仍存在**：`runner.mjs` 无 steer 场景默认 3s 轮询，导致主基线墙钟均值（`14.25s`）较服务端真实墙钟均值（`12.37s`）高 `+1.88s`（V0 同期差值 `+3.35s`）；跨版本速度判断应同时对照 `服务端纯模型耗时`（V0 `9.97s` vs V1 `10.73s`）与 `P50/P95 墙钟`。
