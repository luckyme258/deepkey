# 26 键与 T9 融合方案（个人记忆 + 候选重排）

> 状态：**已冻结，作为后续实现与验收的唯一依据**。任何偏离本文件的实现，必须先改本文件并说明理由。
> 版本：v1（2026-12-17）。适用范围：`com.copydeep.deepkey` 中文输入的个人词库、联想、候选重排三块；不含手写、不含英文侧改造。

---

## 0. 一句话原则

**词语记忆和上下文统计与布局无关，全用户共用一份；布局不拥有独立词库，只作为"证据特征"参与排序。**

由此推出三条不可违反的推论：

1. 同一句中文，26 键打的或 T9 打的，学到的词必须是同一批（验收 A3.2）。
2. 任何布局专属的常数（权重、阈值、先验强度）都必须由离线拟合产生并在代码里注明依据（验收 A2.6），不允许手调塞进来。
3. 布局只影响"怎么算证据强度"，不影响"证据本身的含义"。

---

## 1. 现状基线（代码事实，作为改动起点）

| 事实 | 位置 | 对本方案的含义 |
|---|---|---|
| `mode` 字段把 26 键和 T9 都写成 `chinese` | `DeepKeyService.kt:208` | 统计无法切片，必须先分家 |
| T9 走独立 librime schema（`t9` / `t9_exact`），26 键走 `rime_ice*` | `ChineseEngine.kt:25-28` | 候选生成器不同，位次不可跨布局比较 |
| T9 原始 token 是 `2–9`、字母、`'`，composing 显示为 `ni'hao 426` 形态 | `T9InputBuffer.kt:339`、`ComposingState.kt` | `composing` 列语义随布局改变，不能混算长度类指标 |
| 前缀上屏也调用 `notifyCommitted`，学习层不区分前缀 | `ChineseInputController.kt:159-174`、`ChineseLearningTracker.kt:38-60` | T9 普遍产生 1 字碎片，污染共享 `zh_history.tsv` |
| `isLearnableWord` 允许 1 个字 | `FileChineseUserHistory.kt:273-276` | 碎片确实会被写入，不是理论风险 |
| composing 期退格被 `t9PunctCycler.backspace()` / `chineseInput.delete()` 吞掉，走不到埋点 | `DeepKeyService.kt:746-770` | 负反馈系统性缺失，T9 更严重 |
| 空格上屏 `selIndex` 硬编码 0 | `ChineseInputController.commitPending` | 首选率被抬高，T9 更明显 |
| 候选查询上限 `MENU_LIMIT = 100`，日志只截断到 12 | `RimeChineseEngine.kt:972`、`Telemetry.kt` | 引擎侧拿得到真实候选数；"12"只是日志口径 |
| 显示下标与引擎下标已分离：`QueryResult.originalIndices`，`select()` 用 `origIndices[index]` 回查 | `RimeChineseEngine.kt:89-95`、`:357-359` | 重排**必须**同步置换这个映射，否则选错词 |
| **rime 自己在写 userdb**：`files/rime/user/rime_ice.userdb` 的 LevelDB 在 2026-12-17 18:39/18:40 增长（对应那批注入上屏） | 设备实测 `run-as ... ls -l` | 存在**两套记忆**，且 rime 侧按 schema 分库；原方案"唯一真相"的前提不成立 |
| librime 维护任务（`user_dict`）未跑，但**提交时仍直接写 userdb** | `rime_bridge.cc` + 设备实测 | "没跑维护任务"≠"没有自学习"，两者是两件事 |
| 无衰减、无扣分、`lastUsedSec` 只做 tie-break | `FileChineseUserHistory` | 演进能力为 0，是本次改造主体 |

**关于行号的约定**：本文引用的行号以 v1.3.1 + 埋点提交（`8fcdae6`）为基准；实现时以符号名为准，行号仅作定位线索。

---

## 2. 融合模型

### 2.1 分层

| 层 | 内容 | 是否跨布局共享 | 存储 |
|---|---|---|---|
| L0 全局词频 | 词、词对、句首词 | **共享** | `zh_history.tsv`（沿用） || L1 场景 | App/字段 → 词 | **共享** | 同上，新增 section 或独立文件 |
| L2 上下文 | 前一词 → 词 | **共享** | 同上 |
| L3 布局证据 | 每词在 pinyin / t9 各自的观测次数 | 记录但不参与 v1 排序 | `zh_history.tsv` 第 4 字段 |
| L4 会话 | 本会话内出现次数 | 不落盘 | 内存 |

理由：中文输入的**输出**与布局无关（都是汉字），所以词知识必须共享；而**证据的产生方式**与布局有关（键数、候选数、是否经历选音节），所以布局只调制证据权重。

> **§10.3 实测修正**：现有 `starters` 只在**句首**调用 `recordStarter`，因此它是"句首词表"而不是"全局词频表"，不能直接当 \(P_{global}\)。Phase 1 需要新增一个与位置无关的裸词计数（新 section `U <word> <count> <lastUsedSec>`，与 `S`/`B` 并列，读旧文件时缺省为空）。这是 Phase 1 的第一个待做项，不是可选优化。

### 2.2 有效分（替代裸 count）

\[
\mathrm{eff}(w) = \mathrm{count}(w)\cdot 0.5^{\,\mathrm{ageDays}(w)/H},\qquad H = 30\ \text{天}
\]

- 存储仍只存 `count` 与 `lastUsedSec`，衰减在**读取时**计算，不改文件格式、不改原子写逻辑。
- `H` 放在 `KeyboardTuning`，允许后续由数据调整；v1 固定 30。

### 2.3 负反馈

| 事件 | 处理 |
|---|---|
| 上屏后 **60 秒内**删除同一文本 | 该词 `count -= 0.5`（下限 0）；若该次上屏 `fromPrediction=1`，对应词对 `count -= 1.0` |
| composing 期退格（`kind=composing`） | 不计入词频，只记入"纠错密度"统计 |
| 选过联想词后又整词删除 | 该词对外联想权重额外乘 0.8（用 `penalty` 字段，缺省 1.0） |

### 2.4 淘汰

容量满时按 `eff` 升序淘汰（原实现是 count→lastUsed→字典序，改为衰减分单一判据），同分再按 `lastUsedSec`。上限不变（starters 500 / bigrams 2000）。

### 2.5 重排（rerank）

位置：**候选生成之后、渲染之前**，只改顺序，**绝不增删候选**。

**索引映射是硬要求**：`QueryResult` 已经带着 `originalIndices`（显示下标 → 引擎下标），`select(index)` 用 `origIndices[index]` 回查 librime。重排必须**同步置换** `texts`、`originalIndices`、`ends`、`isCorrectionFlags` 四个数组，任何只换 `texts` 的实现都会直接选错词，且 T9 的前缀上屏（按字节偏移切分）会跟着错。

\[
\text{score}(c)=\sum_i \theta_i f_i(c)
\]

| 特征 | 定义 |
|---|---|
| `f_g` | `log1p(eff_global(c))` |
| `f_p` | `log1p(eff_pair(prev, c))`，`prev` 为空时取 0 |
| `f_s` | `log1p(eff_scene(app, c))` |
| `f_t` | `log1p(本会话内该文本上屏次数)` |
| `f_0` | 引擎原始第 1 位则 1，否则 0 |
| `f_r` | `1 - idx / max(1, n-1)`，`n` 为本次候选条数 |
| `f_l` | 布局指示位（t9 为 1，pinyin 为 0）——**v1 系数必须为 0**，只有满足 A2.6 才允许非零 |

- `θ` 全部集中在 `RerankWeights` 对象，默认值：`θ_g=1.0, θ_p=1.2, θ_s=0.6, θ_t=0.4, θ_0=0.8, θ_r=0.5, θ_l=0`。
- 排序必须**稳定**：分数相同保持引擎原序，保证可复现。
- 全局开关 `Settings.enhancedRerank`，默认关闭，直到满足 A2.4 的样本量要求后才允许默认开启。

### 2.6 关于 rime 自带的 userdb（已修正）

设备实测：提交时 rime 会直接写 `files/rime/user/<schema>.userdb`（LevelDB，按 schema 分库；26 键是 `rime_ice.userdb`，T9 会是 `t9.userdb`）。所以现实是**两层记忆**：

| 层 | 谁写 | 作用 | 我们能否干预 |
|---|---|---|---|
| rime userdb | librime，提交即写 | 影响**引擎原始顺序**，对我们不可见 | 只能通过 schema 配置关 |
| 我们的 TSV | `ChineseLearningTracker` | 提供跨布局共享的词/词对/场景统计 | 完全可控 |

**决定（v1 采用 A 案）**：

- **A 案（采用）**：接受 rime 记忆作为底座，我们的重排只在它给出的顺序上叠加。理由：禁掉它要改 schema yaml 并重新部署，代价大且会丢掉基础自适应；而且它已经按 schema 分库，正好与我们"布局不下沉到词记忆"的设计不冲突。
- B 案（不采用）：在 schema 里设 `enable_user_dict: false`，把 rime 记忆彻底关掉，让我们的层成为唯一真相。留作将来若出现互相打架时的备选。

由此产生三条纪律：

1. **A2.5 的效果基线必须是"当前线上顺序"**（已含 rime 记忆），且比较时 userdb 状态必须固定（先备份 `files/rime/user` 再跑），否则两次评测不可比。
2. rime 记忆是**不可观测的混淆因素**，报告里必须显式列出，不能把它的功劳算给重排。
3. 跨布局"同一批词"的验收只看我们自己的 TSV（A3.2）；**不要求也不假设 rime 两侧一致**，事实上它不一致（`rime_ice.userdb` 与 `t9.userdb` 分离）。

### 2.7 不做的事（硬约束）

- 不改 rime 层字典，不改 schema 配置（B 案除外，且须单独立项）。
- 不引入任何神经网络/推理运行时；本方案全部是计数 + 加权。
- 不改候选集，只改顺序。
- 不使用注入语料做参数拟合（只做回归）。

---

## 3. 数据契约 v2

### 3.1 commit 事件（第 5 列改语义，末尾追加 3 列，其余不动）

```
# v2 ts session app field layout composing candCount cands selIndex committed prefixFlag fromPrediction keystrokes candTotal effort
```

| 变化 | 字段 | 含义 | 取值 |
|---|---|---|---|
| 第 5 列改语义 | `layout` | 原来的 `mode` 列 | `pinyin` / `t9` / `english` |
| 追加 | `keystrokes` | 距上次上屏的按键数（含退格、选字、翻页、选音节） | 整数 ≥0 |
| 追加 | `candTotal` | 本次候选真实条数，取 `candidates.size`（引擎上限 100，日志只截断到 12） | 整数 ≥1 |
| 追加 | `effort` | T9 专属：本词累计"选音节+循环拼音"次数；26 键恒 0 | 整数 ≥0 |

第 5 列的**列位置**保持不变（避免 v1 解析器整体错位），只是取值集合从 `chinese/english` 变为 `pinyin/t9/english`。已发生的 v1 数据里该列是 `chinese`，统计器按"未知布局"归入 `legacy` 桶，不参与 H3 比较。

### 3.2 undo 事件

```
# ts session deleted kind
```

`kind` 扩展为：`cjk` / `backspace` / `bulk` / `composing` / `syllable_unlock`。
`composing` 与 `syllable_unlock` 的 `deleted` 允许为空串，表示"删的是输入缓冲，不是文本"。

### 3.3 新事件：pinyin_pick（仅 T9）

```
# ts session raw lockedIndex lockedSyllable fromCycle
```

记录用户在 pinyin bar 上锁音节/循环选择的动作，用于量化"选拼音阶段"的成本。

### 3.4 兼容性

- 文件头第二列是版本标记，解析器按 `# v2` / 无标记（v1）分派。
- 保留期、隐私开关、单线程追加写等既有约定不变。

---

## 4. 学习层修正（先做，独立于重排）

1. **前缀不当词**：`selectCandidate` 的 prefix 分支改为 `notifyPartialCommitted(fragment)`，由 `ChineseLearningTracker` 累积 `pendingPrefix`（上限 4 字）；只有在 composing 结束（无剩余）时才把 `pendingPrefix + committed` 作为一个词学习。`reset()`/焦点切换/布局切换/整段删除时清空 `pendingPrefix`。
2. **短语边界不变**：整词上屏路径不变，`pendingPrefix` 为空时行为与现在完全一致。
3. **布局计数**：每次学习在 `zh_history.tsv` 第 4 字段累加 `p:12|t:3`，仅用于诊断，不参与 v1 排序。
4. **可选关闭**：`Settings.learnFromT9`，默认开；关闭后 T9 上屏不写入学习层（只写日志）。

---

## 5. 分阶段实施与验收

每个阶段独立可交付、独立可回滚。**验收不通过不得进入下一阶段。**

### Phase 0 · 可观测性（无功能变化）

改动：`modeProvider` 分家；commit v2 追加列；undo 增加 `composing`/`syllable_unlock`；`pinyin_pick` 事件；`keystrokes`/`effort` 计数；Go 统计器支持 v1/v2 并按布局切片。

| ID | 验收项 | 判定方法 | 通过标准 |
|---|---|---|---|
| A0.1 | 日志字段齐全 | 真机 40 条注入后检查首行 | 表头含 `# v2`、第 5 列为 `layout`、末尾 3 个新列；`layout=pinyin`；`keystrokes>0`；无空列错位 |
| A0.2 | v1 兼容 | Go 单测喂 v1 fixture | 解析成功，报告含"v1 数据，无布局切片"提示，指标与改动前一致 |
| A0.3 | 布局切片 | 报告结构检查 | 输出含"按布局"段，H1/H2/H4 可合并、H3 分列 |
| A0.4 | composing 退格可见 | 单测 + 真机各一次 | undo 行出现 `kind=composing`，且 `cjk` 计数不受影响 |
| A0.5 | 学习不学碎片 | Kotlin 单测：模拟 T9 锁"我"+选"们" | 落盘只有 `我们`；不含 `我` 作为 starter，不含 `(我,们)` 词对 |
| A0.6 | 真机冒烟不回归 | 注入 40 条 | 上屏 40/40；候选非空率 100%；结束 `mWakefulness=Dozing` |
| A0.7 | 双记忆可见 | `run-as` 查 `files/rime/user/` 体积与 mtime | 报告里记录本期 userdb 体积变化，作为重排归因的基线证据 |

### Phase 1 · 记忆演进（衰减 + 负反馈 + 淘汰）

| ID | 验收项 | 判定方法 | 通过标准 |
|---|---|---|---|
| A1.1 | 衰减正确 | 单测：count=10、90 天前 | `eff=1.25±1e-6` |
| A1.2 | 负反馈生效 | 单测：上屏后 30s 删除 | 该词 `eff` 下降 ≥30%，且不为负 |
| A1.3 | 联想撤回惩罚 | 单测：选联想词后整词删 | 该词 `penalty=0.8`，对外排序下降 |
| A1.4 | 淘汰按衰减分 | 单测：容量满时插入新词 | 被淘汰的是 `eff` 最小者（构造 count 相等、时间差 60 天的用例） |
| A1.5 | 旧数据可读 | 用现有 `zh_history.tsv` 副本启动 | 无崩溃、无全量丢弃（条目数差 ≤1） |

### Phase 2 · 重排

| ID | 验收项 | 判定方法 | 通过标准 |
|---|---|---|---|
| A2.1 | 关闭时零变化 | golden test：固定候选集 + 关闭开关 | 输出顺序与改动前逐条一致 |
| A2.2 | 打开时集合不变 | 单测：对同一候选集开/关 | 集合相等（含重复项计数），仅顺序可变；且 `originalIndices` 随 `texts` 同步置换（断言按新序选第 k 个，落到与置换前同一引擎下标） |
| A2.3 | 稳定性 | 单测：分数相同 | 保持引擎原序 |
| A2.4 | 数据门槛 | 检查日志 | 开启前须有 ≥300 条**真实**（非注入）`prefixFlag=0` commit；不足则开关默认关闭 |
| A2.5 | 效果 | 离线报告（Go） | 在 A2.4 数据集上：MRR 相对提升 ≥3%，且 top1 命中率下降 ≤1pp；基线必须是"同一 userdb 状态下的线上顺序"（先备份 `files/rime/user`），否则结论作废 |
| A2.6 | 布局系数合法 | 代码审查 + 报告 | `θ_l=0`，除非离线拟合显示 ≥1% MRR 增益并在注释中给出拟合命令与数据版本 |
| A2.7 | 延迟 | debug 打点 | 单次重排 p95 ≤2ms（候选 12 条时） |

### Phase 3 · T9 回归能力

| ID | 验收项 | 判定方法 | 通过标准 |
|---|---|---|---|
| A3.1 | T9 注入可用 | 注入 `64426` + 指定下标 | 产生 commit 行 `layout=t9`，`committed` 为正确汉字 |
| A3.2 | 双布局学到同一批词 | 同一句 10 词，26 键打一遍、T9 打一遍（清空 `zh_history.tsv` 后各一次） | 两次学到的词集合重合率 ≥90%，且**两次都不含单字碎片**（除真实单字词） |
| A3.3 | 证据分离 | 检查 `zh_history.tsv` 第 4 字段 | 同词出现 `p:` 与 `t:` 两个来源计数，比例与实际输入次数一致（±2） |
| A3.4 | 负反馈口径可分 | 同一操作在两布局各做一次退格 | T9 记 `composing`/`syllable_unlock`，26 键记 `composing`，均不污染 `cjk` 密度 |
| A3.5 | 下层分库事实留档 | T9 打几句后查 `files/rime/user/` | 出现独立的 `t9.userdb`，证明 rime 记忆不跨布局共享；报告记录，不作为缺陷 |

---

## 6. 证据要求（验收留痕）

每个验收项必须留下三类证据之一，并在提交信息或 PR 描述里给出定位：

1. **单测**：测试名 + CI run id。
2. **离线报告**：报告文件路径 + 关键段落（例如"按布局"表）。
3. **真机日志**：`/sdcard/Android/data/com.copydeep.deepkey/files/telemetry/` 下的文件名 + 行数 + 抽样 3 行。

真机操作纪律不变：非截屏类操作在息屏下做；亮屏动作合并成一次；结束核对 `mWakefulness=Dozing`。

---

## 7. 风险与回滚

| 风险 | 缓解 | 回滚 |
|---|---|---|
| 重排把高频错词顶上去 | A2.5 双指标门槛（MRR 升、top1 不降） | 关闭 `Settings.enhancedRerank` 即回原序 |
| 衰减过激导致冷门词永久消失 | 衰减只影响排序与淘汰，不删条目；`H=30` 可调 | 改 `H` 后重启生效 |
| T9 学习污染（若 Phase 0 未合入先上了 Phase 1） | 阶段顺序强制：Phase 0 必须先过 A0.5 | 关闭 `Settings.learnFromT9` |
| 日志体积 | 既有 7 天保留 + 12 候选截断 | 无 |

---

## 8. 验证前置（Gate V）——先验证，再定参数

本方案里只有三类东西：**代码可证的事实**（已写入 §1）、**设计选择**（可辩论但不必实测）、**经验常数**（必须用数据定）。第三类没验证就落进代码，等于把猜测伪装成标准。

| ID | 待验证假设 | 方法 | 判据 | 不成立时怎么改方案 | 状态 |
|---|---|---|---|---|---|
| V1 | 重排能否在不破坏引擎语义的前提下插在生成之后 | 代码审查 | 存在 `originalIndices` 且 `select()` 回查它 | 若不存在，Phase 2 直接取消 | **已核实：可行**（`RimeChineseEngine.kt:89-95,357-359`），代价是四数组同步置换 |
| V2 | 候选真实条数是否可得 | 代码审查 | 有 `candidates.size` 且引擎上限 100 | 否则删掉 `candTotal` 列 | **已核实：可得**（`MENU_LIMIT=100`），日志 12 只是截断 |
| V3 | rime 是否存在独立自学习 | 设备实测 userdb | userdb 有写入 | 若存在则必须处理双记忆 | **已核实：存在**（`rime_ice.userdb` 18:39/18:40 增长）→ §2.6 A/B 案 |
| V4 | T9 与本方案的相关度（布局混用率） | 只上 Phase 0 观测，正常使用 2–3 天 | T9 上屏占比 | 占比 **<5%** → 砍掉 `f_l` 与 A2.6，T9 只保留"修脏数据"（碎片 + 退格），工期减半 | 待验证，需真实数据 |
| V5 | 重排有多少可捞的空间 | 同一批真实日志离线算位次分布 | 真实首选率 | 首选率 **≥97%** → Phase 2 收益 <3pp，取消 Phase 2，只做 Phase 1 | 待验证，需 ≥300 条 |
| V6 | 共享一份记忆 vs 分布局各一份，哪个更好 | 同一批日志做 held-out 下一词预测，两模型同分数函数比 MRR@10 | ΔMRR | 分布局显著更好（**>5%**）→ 方案改为"双库 + 共享冷启动"，A3.2 判据改写 | 待验证，需 ≥300 条 |
| V7 | 衰减半衰期 30 天、负反馈窗口 60 秒是否合理 | 算词的复现间隔分布、提交后删除延迟分布 | — | 复现中位数 <3 天 → `H` 改 7；删除延迟中位数 <10 秒 → 窗口改 30 秒 | 待验证，需真实数据 |

**执行纪律**：V4–V7 全部依赖真实日志，因此 **Phase 0 必须先单独上线并自己用几天**，拿到数据再定 Phase 1/2 的常数；在此之前 Phase 1/2 的默认值一律保持"关闭/不生效"（`enhancedRerank=false`）。

---

## 9. 明确不做

- 手写识别（另行立项，时间未定）。
- 内嵌小模型/推理运行时。
- 云端同步、跨设备记忆。
- 英文侧个性化改造（本轮只保证不被中文改动破坏）。

---

## 10. Phase 0 落地记录（2026-12-17）

### 10.1 已完成并过 CI

| 项 | 状态 | 证据 |
|---|---|---|
| 日志升 v2（`layout` 分家 + `keystrokes`/`candTotal`/`effort`） | 完成 | CI `50039969036` 绿 |
| 学习层去碎片（前缀上屏只累计，拼成整词再学） | 完成 | 同上 |
| Go 统计按布局切片 + v1 归 legacy 桶 | 完成 | 单测 9 项全绿 |
| 注入通道支持 T9 token 与锁音节 | 完成 | CI `50041822766` 绿 |
| T9 注入前先切 `chinese_layout` 设置 | 完成 | CI `50043947691` 绿 |

### 10.2 真机实测（小米 13，debug 包，注入样本，**不作 H1–H4 结论**）

v2 日志实测（4 条，26 键 1 条 + T9 3 条）：

| layout | composing | candCount | candTotal | committed |
|---|---|---|---|---|
| t9 | hao | 12 | 100 | 好 |
| t9 | gan' | 12 | 28 | 感（前缀上屏） |
| t9 | ni | 12 | 61 | 你 |
| pinyin | nihao | 12 | 30 | 你好 |

**三条被实测证实的事实**：

1. **`candTotal` 是必要的**：`candCount` 恒 12（`MAX_CANDS` 截断），真实候选量 28–100。用 `candCount` 算"候选空间"会系统性低估 2–8 倍。
2. **两套布局上屏粒度天然不同**：同一轮里 pinyin 单字率 0%、T9 单字率 100%。这不是用户习惯差异，是 T9 按音节上屏的机制差异 → **H1 必须分布局统计，合并统计会得出错误结论**。
3. **碎片未污染 starters**：前缀上屏 `感` 只出现在 bigram 头（`B 感 你 1`），没有作为可推荐词进 starters；`zh_history.tsv` 里唯一单字 starter 是 `好`（T9 整音节上屏，属正常）。

### 10.3 实测纠正的一个设计前提

- **`starters` 不是"词频表"，是"句首词表"**：`ChineseLearningTracker.onChineseCommitted` 只在 `isSentenceStartContext(contextBeforeWord)` 为真时调 `recordStarter`，其余情况只 `recordPair`。
  - 实测对照：`好`（输入框为空、句首）落了 `S 好`；`你`（跟在 `感` 后面、句中）只落了 `B 感 你`，没有 `S 你`。这不是落盘 bug。
  - **对方案的影响**：§2 的 \(P_{global}\) 若直接用 starters 当"全局词频"，会系统性偏向句首词（"今天""谢谢"被高估，"的""了"这类句中高频词被低估）。**必须补一张与位置无关的 unigram 表**（记录每次上屏的裸词计数），不能复用 starters。
- **注入样本的 `keystrokes` 已非 0（4/3/5/8），但 `effort` 仍恒 0**：锁音节调用确实发生（`lock=0` 已进请求），但 `syllableEffortSinceCommit` 在写日志时为 0。下一步先查 `startSession()` 是否在 T9 切布局/视图重建时把计数器清零，再决定是否改用"记录到 event 里"而不是全局计数器。
- T9 注入必须先写 `chinese_layout` 设置，否则 `resolveInputMode` 立刻把模式拉回 QWERTY（`inputT9Token` 全 false）。这条是 debug 通道特性，正式包无此入口。
- **T9 多音节构造需实测**：`4264` 被引擎解析成单音节 `hang`（h-a-n-g），拿不到"锁一个音节 + 剩余 composing"的前缀上屏。A0.5 的"合并成词"验证需要先确认一个能稳定产出 `gan'gan` 这类多音节串的 token 组合。

### 10.4 A0 验收现状

| 项 | 状态 |
|---|---|
| A0.1 日志能按布局切片 | ✅ 实测通过 |
| A0.2 candTotal 记录截断前总量 | ✅ 实测通过 |
| A0.3 v1 老日志不污染 v2 统计 | ✅ 单测通过 |
| A0.4 T9 前缀上屏不产生学习事件 | ✅ 实测通过（`感` 未进 starters） |
| A0.5 不学碎片 + 单字正常学 | ⚠️ 一半通过：碎片未进 starters；"合并成词"未验 |
| A0.6 keystrokes/effort 有值 | ⚠️ keystrokes ✅（4/3/5/8）；effort ❌ 恒 0 |
| A0.7 删除/负反馈分布局可读 | ⚠️ 需真实删字数据 |
