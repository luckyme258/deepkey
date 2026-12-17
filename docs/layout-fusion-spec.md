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
| 候选截断 `MAX_CANDS = 12` | `Telemetry.kt` | `candCount` 恒为 12，无法反映歧义度 |
| librime 自学习未启用（只跑 `installation_update`） | `rime_bridge.cc` | 真相只有我们自己的 TSV，不存在双写冲突 |
| 无衰减、无扣分、`lastUsedSec` 只做 tie-break | `FileChineseUserHistory` | 演进能力为 0，是本次改造主体 |

**关于行号的约定**：本文引用的行号以 v1.3.1 + 埋点提交（`8fcdae6`）为基准；实现时以符号名为准，行号仅作定位线索。

---

## 2. 融合模型

### 2.1 分层

| 层 | 内容 | 是否跨布局共享 | 存储 |
|---|---|---|---|
| L0 全局词频 | 词、词对、句首词 | **共享** | `zh_history.tsv`（沿用） |
| L1 场景 | App/字段 → 词 | **共享** | 同上，新增 section 或独立文件 |
| L2 上下文 | 前一词 → 词 | **共享** | 同上 |
| L3 布局证据 | 每词在 pinyin / t9 各自的观测次数 | 记录但不参与 v1 排序 | `zh_history.tsv` 第 4 字段 |
| L4 会话 | 本会话内出现次数 | 不落盘 | 内存 |

理由：中文输入的**输出**与布局无关（都是汉字），所以词知识必须共享；而**证据的产生方式**与布局有关（键数、候选数、是否经历选音节），所以布局只调制证据权重。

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

### 2.6 不做的事（硬约束）

- 不启用 librime 的 `user_dict`（避免两套真相、避免按 schema 分库的隐性不共享）。
- 不引入任何神经网络/推理运行时；本方案全部是计数 + 加权。
- 不改候选集，不改 rime 层字典。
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
| 追加 | `candTotal` | librime 真实候选总数（未截断）；取不到写 -1 | 整数 |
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
| A2.2 | 打开时集合不变 | 单测：对同一候选集开/关 | 集合相等（含重复项计数），仅顺序可变 |
| A2.3 | 稳定性 | 单测：分数相同 | 保持引擎原序 |
| A2.4 | 数据门槛 | 检查日志 | 开启前须有 ≥300 条**真实**（非注入）`prefixFlag=0` commit；不足则开关默认关闭 |
| A2.5 | 效果 | 离线报告（Go） | 在 A2.4 数据集上：MRR 相对提升 ≥3%，且 top1 命中率下降 ≤1pp；否则回滚 `θ` |
| A2.6 | 布局系数合法 | 代码审查 + 报告 | `θ_l=0`，除非离线拟合显示 ≥1% MRR 增益并在注释中给出拟合命令与数据版本 |
| A2.7 | 延迟 | debug 打点 | 单次重排 p95 ≤2ms（候选 12 条时） |

### Phase 3 · T9 回归能力

| ID | 验收项 | 判定方法 | 通过标准 |
|---|---|---|---|
| A3.1 | T9 注入可用 | 注入 `64426` + 指定下标 | 产生 commit 行 `layout=t9`，`committed` 为正确汉字 |
| A3.2 | 双布局学到同一批词 | 同一句 10 词，26 键打一遍、T9 打一遍（清空 `zh_history.tsv` 后各一次） | 两次学到的词集合重合率 ≥90%，且**两次都不含单字碎片**（除真实单字词） |
| A3.3 | 证据分离 | 检查 `zh_history.tsv` 第 4 字段 | 同词出现 `p:` 与 `t:` 两个来源计数，比例与实际输入次数一致（±2） |
| A3.4 | 负反馈口径可分 | 同一操作在两布局各做一次退格 | T9 记 `composing`/`syllable_unlock`，26 键记 `composing`，均不污染 `cjk` 密度 |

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

## 8. 明确不做

- 手写识别（另行立项，时间未定）。
- 内嵌小模型/推理运行时。
- 云端同步、跨设备记忆。
- 英文侧个性化改造（本轮只保证不被中文改动破坏）。
