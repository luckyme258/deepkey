# 引擎接入手册：ai-input（Zig）→ DeepKey（Android）

本文件描述**本分支特有的部分**：中文输入引擎怎么接进来、怎么改、怎么验证。上游键盘 UI 的说明见归档文档 [upstream-readme.zh.md](upstream-readme.zh.md)。

---

## 1. 调用链

```
Kotlin  RimeChineseEngine / ChineseInputController
          │  纯 Java 侧：缓冲区、锁音节、候选状态、学习事件
          ▼
JNI     app/src/main/cpp? → native/rime/rime_jni.cc        （Java_com_copydeep_deepkey_..._nativeXxx）
          ▼
适配层  native/rime/ai_bridge.cc
          │  把 rime_bridge.h 的语义翻译成 ai_ime.h 的调用
          │  · 有无 2~9 数字 → 分流 recall / recall_t9
          │  · 拼音注释、分段 ends、候选去重
          ▼
引擎    native/ai/prebuilt/arm64-v8a/libaiime.so（Zig 编译，C ABI）
          ▼
数据    assets/rime/dict.bin → files/rime/shared/dict.bin
        files/rime/user/study-YYYYMMDD.tsv（学习事件）
```

上游是「Kotlin ↔ librime」，本分支把中间那层换成 `libaiime.so`。**Java 侧的 `RimeChineseEngine` 名字保留**，避免大范围改名；它现在只是一个引擎壳。

---

## 2. C ABI 约定

头文件：`native/ai/include/ai_ime.h`（与 ai-input 仓库 `zig/include/ai_ime.h` 保持逐字节一致）。

| 出口 | 作用 |
|---|---|
| `ai_ime_open` / `ai_ime_close` | 句柄生命周期，`open` 时加载 dict.bin 并回放学习事件 |
| `ai_ime_recall_c` | 全拼召回 + 打分，返回定长 chunk 结构体数组 |
| `ai_ime_recall_t9` | **九宫格召回**，参数是纯数字串（`2~9`），其余同 `recall_c` |
| `ai_ime_chunk_*` | 逐字节读取 chunk 字段，避免结构体 ABI 抖动 |
| `ai_ime_learn_*` | 追加一条学习事件（pick / correct） |
| `ai_ime_version` | 引擎版本串 |

约定：

1. **返回的字符串归引擎所有**，壳侧不得释放；下一次查询后失效。
2. 结构体一律按字段名扩展，**只加尾部字段**；老壳忽略新字段即可。
3. `SOURCE.txt` 记录 `libaiime.so` 对应的 ai-input commit，改引擎必须同步更新，否则「APK 里到底是哪版引擎」无从追溯。

---

## 3. 资源层

| 文件 | 说明 |
|---|---|
| `assets/rime/dict.bin` | 唯一词库（6,287,548 B）。`dict.zig` 的 pack 格式，含词条、拼音键、热门表 |
| `files/rime/shared/dict.bin` | 首次启动复制，之后只读 |
| `files/rime/user/study-YYYYMMDD.tsv` | 学习事件，append-only |

上游那套 `shared/*.yaml`、`*.bin`（leveldb）、`opencc` 词典在本分支**全部不再需要**，`RimeAssets` 只装 `dict.bin` 一个文件。这也是 APK 从 39.4 MB 掉到 17.0 MB 的原因。

---

## 4. 九宫格实现

### 4.1 为什么不在壳侧枚举

数字串 → 拼音串枚举的路径数是 `4^位数`：9 位输入就是 262,144 条候选拼音串，单次按键就是几十毫秒，而且各路合并缺少共同基准（各切法的 base/syl 不可比），排序会随切法抖动。

### 4.2 数字键索引

`dict.zig` 在加载时额外构建一套 `t9: []KeyItem`：

```
ni'hao  →  64426     （逐音节字母映射 2~9，丢弃隔音符与空格）
hao     →  426
xian    →  9426
```

召回走与全拼完全相同的「区间二分（key ≤ 条目 < key@0xFF） + 定长 top-300 + 降序插入」，复杂度同阶。区间的上界技巧见 `dict.zig` 中 `recall` 的注释。

**该索引当前只在内存里构建，不写入 dict.bin**：这样 pack 格式和版本号不动，改索引逻辑不需要重新出词库。代价是每次 `open` 多花约 15 ms（78667 条）。

### 4.3 打分

`rank.zig` 对候选逐个累加：

```
score = base*base_freq
      + user*profile.wordFreq
      + learn*learnWeight          // 学习事件回放
      + context*(bigram + trigram)  // log10(1+count)
      + recent*inRecentWords
      + t9_fit/(1+fit)              // 仅九宫格：weights.t9_fit = 2.0
```

- `t9_fit` = |候选拼音字母数 − 已敲键数|。`fit=0` 表示这一串按键刚好读完一个音。
- 取 2.0 的理由：一个 fit 台阶差值 ≥1.0，比 `base` 的整个 0~1 区间还大，所以「键数刚好」永远压过「base 恰好 1.0」，但连选几次的学习分（≈1.2+）仍能翻过来。
- **教训**：只在 `recallT9` 里排顺序是无效的——`rank()` 会按 score 真排序，base=1.0 的长词会被重新提上去。贴合度必须进分数。

### 4.4 锁音节

级联锁定第 n 个拼音后，查询串变成 `ni'426` 这种混排形式。`ai_bridge.cc` 的 `hasT9Digit / t9DigitsOf` 负责：字母压成数字、保留已有数字、丢掉 `'` 与空格，最终与纯数字串落同一个键，因此锁定不会丢候选。

---

## 5. 评测

引擎自带离线评测，**同一份语料可以横向对比两种模式**：

```bash
# 26 键基线
aiime eval dict.bin eval/corpus-26.tsv 10
# 九宫格：把每条拼音压成 2~9 再查，期望文本不变
aiime eval dict.bin eval/corpus-26.tsv 10 --t9
```

当前数字（109 条）：

| 模式 | top-1 | MRR@10 | 空候选 | 按键/字 | P50 / P95 |
|---|---|---|---|---|---|
| 全拼 | 75.2% (82/109) | 0.7889 | 11.9% | 2.98 | 0.010 / 0.127 ms |
| 九宫格 | 67.0% (73/109) | 0.7167 | 13.8% | 3.01 | 0.006 / 0.747 ms |

改打分前后必须同时看这两行：**26 键不许退**，T9 只认数字涨。

已知天花板：`426` 前四名（好/高/号/干）全是 `base=1.0`、`fit=0` 的单字，再往上排只能靠词频，而词库里没有可用词频。这块缺口由个人学习权重逐用户补齐。

---

### 4.5 真机回归清单（每轮必跑）

八条，一次亮屏窗口内跑完（26 键 5 条 + 九宫格 3 条，`select=-1` 即空格选首选）：

| 输入 | 模式 | 期望 |
|---|---|---|
| `nihao` | 26 键 | 你好 |
| `xianjiaotongdaxue` | 26 键 | 西安交通大学 |
| `beijingdaxue` | 26 键 | 北京大学 |
| `shijie` | 26 键 | 世界 |
| `er` | 26 键 | 而 |
| `64426` | T9 | 你好 |
| `9426` | T9 | 小 |
| `426` | T9 | 好 |

最近一次：8/8 通过（引擎 `a7c9872`，学习库清零后）。

读上屏文本的坑：`uiautomator dump` 里 `text=` 属性在 `class=` **前面**，按 `class="...EditText".*text="..."` 顺序匹配会永远取到空串；XML 是 UTF-8，必须按 UTF-8 解码。

## 6. 调试手段

| 手段 | 用法 |
|---|---|
| CLI | `aiime recall dict.bin nihao` / `aiime t9 dict.bin 426 20` / `aiime eval ... [--t9]` |
| 探针日志 | `RimeT9Probe` tag：输入分流、查询结果、候选首条、注释、组字文本、锁音节触发 |
| 注入器 | `am broadcast -a com.copydeep.deepkey.DEBUG_INPUT -n com.copydeep.deepkey/.debug.DebugInputReceiver --es text 64426 --ei select -1 --ez t9 true --ei lock 1` |
| 读界面 | `uiautomator dump` 读 EditText（Canvas 自绘的候选栏读不到，只能看日志/截图） |

> 装包或 `force-stop` 后，系统常把默认输入法切回别的应用，需重新 `ime set com.copydeep.deepkey/.ime.DeepKeyService`。

---

## 7. 维护流程

改引擎（ai-input 仓库）：

```bash
zig build test                       # 单测
zig build -Drelease=true             # PC 产物
aiime eval dict.bin eval/corpus-26.tsv 10        # 26 键基线
aiime eval dict.bin eval/corpus-26.tsv 10 --t9   # 九宫格
zig build -Dtarget=aarch64-linux-android -Drelease=true --prefix zig-out-android
```

同步到本仓库：拷 `libaiime.so` → `native/ai/prebuilt/arm64-v8a/`，`SOURCE.txt` 写新 commit，`ai_ime.h` 同步；提交后 `gh workflow run ci.yml`，从产物装包真机核。

改壳侧（本仓库）：只动 `native/rime/ai_bridge.cc`、`rime_jni.cc` 与 Kotlin；PC 侧语义测试 `native/rime/ai_bridge_pc_test.cc` 用 `zig c++` 编译即可跑，不需要 Android 工具链。

### CI 说明

- 仓库是 public，Actions 分钟数不设限。
- **push 不会触发 workflow**（本仓库的 SSH 部署密钥推送不产生 run），必须显式 `gh workflow run ci.yml`，并以返回的 run id 为准。
- 三个 job 并行：`build-and-test`（单测 + 出包）、`lint`（单独跑，避免串行拖尾）、`telemetry-tool`（Go 侧离线分析器）。NDK 目录做了缓存。

---

## 8. 待办

- 词频：为 `dict.bin` 引入可用词频（哪怕是粗粒度分级），这是 T9 排序继续提升的唯一硬约束。
- 分段连续选择（`Menu.ends` 逐候选真实长度）。
- 探针代码（`RimeT9Probe`、`probeLog`、`lock fire`）在正式版前需要收进 `BuildConfig.DEBUG` 分支。
- `native/rime/rime_bridge.cc`（librime 对照实现）与 `app/src/main/jniLibs/**/libdeepkey_rime.so` 的陈旧副本需要清理或明确标注。
