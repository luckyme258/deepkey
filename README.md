# DeepKey · 自研 Zig 引擎分支

<p align="center">
  <img src="https://img.shields.io/badge/version-v1.3.1--fork-007AFF" alt="v1.3.1-fork">
  <img src="https://img.shields.io/badge/Android-9%2B-3DDC84?logo=android&logoColor=white" alt="Android 9+">
  <img src="https://img.shields.io/badge/license-GPL--3.0-blue" alt="GPL-3.0">
  <img src="https://img.shields.io/badge/offline-100%25-success" alt="100% Offline">
</p>

本仓库是 [CopyDeep/deepkey](https://github.com/CopyDeep/deepkey) 的 **fork**。键盘 UI、英文输入、剪贴板、设置页等界面层沿用上游；**中文输入引擎被整体替换**：

- 移除 `librime` + 预编译 `rime-ice`（雾凇拼音）方案；
- 接入自研 Zig 引擎 [`ai-input`](https://github.com/luckyme258/ai-input)，通过稳定 C ABI 调用，Android 侧只保留一层极薄 JNI 适配；
- 目的是让「候选怎么排」从黑盒变成**可读、可测、可复现**：打分项、权重、评测集、真机探针全部在仓库里。

上游原文档原样归档，未删除：[中文](docs/upstream-readme.zh.md) · [English](docs/upstream-readme.en.md)。

---

## 与上游的差异

| 方面 | 上游 deepkey | 本分支 |
|---|---|---|
| 中文引擎 | librime 1.18.0 + rime-ice | 自研 Zig 引擎 `libaiime.so` |
| 词库资源 | `shared/` 下的 rime-ice 方案、yaml、leveldb | 单个 `assets/rime/dict.bin`（6.0 MB） |
| APK 体积 | ≈39.4 MB | ≈17.0 MB |
| 原生依赖 | boost / yaml-cpp / leveldb / opencc | 无第三方原生库，仅 C++ 适配层 |
| 九宫格（T9） | 走 rime 的 T9 映射 | 引擎内建数字键索引 + 贴合度打分 |
| 排序 | rime 内部 | 可读权重表，见 [docs/engine.md](docs/engine.md) |
| 学习 | rime userdb | append-only TSV 事件流 + 权重回放 |
| 构建 | 本地 CMake + NDK | 本机不装 JDK/SDK/NDK，APK 一律由 CI 产出 |

界面特性（iOS 18 观感、Canvas 自绘、零联网权限、快捷粘贴、密码框处理等）与上游一致，细节见归档的上游 README。

---

## 快速开始

```bash
# 1. 引擎（在 ai-input 仓库内，产物需先交叉编译）
zig build -Dtarget=aarch64-linux-android -Drelease=true --prefix zig-out-android
# 产出的 libaiime.so 拷到本仓库：
#   native/ai/prebuilt/arm64-v8a/libaiime.so
#   native/ai/prebuilt/arm64-v8a/SOURCE.txt   ← 写 ai-input 的 commit
#   native/ai/include/ai_ime.h                ← 同步头文件

# 2. 出 APK（不要在本机装 Android SDK）
gh workflow run ci.yml --repo <owner>/deepkey --ref main
gh run download <run-id> -n deepkey-debug-apk -D out/
adb install -r out/app-debug.apk
```

本机只需要：`git`、`zig`、`adb`、`gh`。Gradle/AGP/NDK 全部在 CI 里。

---

## 工程结构

```
app/src/main/java/com/copydeep/deepkey/
  ime/chinese/           中文输入：RimeChineseEngine（现为 ai-input 引擎壳）、T9InputBuffer
  ime/keyboard/          Canvas 键盘与候选栏绘制
native/
  rime/rime_jni.cc       JNI 入口（沿用上游文件名，不再是 librime）
  rime/ai_bridge.cc      实现 rime_bridge.h ↔ ai_ime.h 的适配（14 个函数 + T9 召回）
  rime/rime_bridge.h     引擎无关的桥接口
  ai/prebuilt/arm64-v8a/ 预编译 libaiime.so + 来源标记
  ai/include/ai_ime.h    引擎 C ABI
app/src/main/assets/rime/dict.bin   唯一的中文词库资源
docs/engine.md          ← 引擎接入手册（本分支新增）
```

---

## 九宫格（T9）现状

- 数字键索引：每个词的拼音按音节压成 `2~9` 数字串，与全拼共用同一套「区间二分 + 定长 top-K + 打分」。**不做「数字串→拼音串枚举」**，避免 9 位输入 4⁹ 条路径。
- 打分：`base + user + learn + context + recent`，T9 额外加 `t9_fit`（候选拼音字母数与已敲键数之差），解决「3 个键却把 6 字母的词排进前排」。
- 锁音节：级联音节锁定后重新以 `ni'426` 形式送引擎，bridge 按是否含数字分流。
- 指标（109 条同语料，见下）：

| 模式 | top-1 | MRR@10 | 空候选 | 按键/字 |
|---|---|---|---|---|
| 全拼 26 键 | 75.2% | 0.7889 | 11.9% | 2.98 |
| 九宫格 | 67.0% | 0.7167 | 13.8% | 3.01 |

复现命令见 [docs/engine.md](docs/engine.md#评测)；数字键的进一步排序需要词频，当前靠个人学习权重逐用户补齐。

---

## 数据与隐私

- 不申请 `INTERNET` 权限，无任何联网代码路径。
- 词库只有 `assets/rime/dict.bin`，首次启动复制到 `files/rime/shared/dict.bin`。
- 学习事件写在 `files/rime/user/study-YYYYMMDD.tsv`，append-only，启动时回放成权重；格式见 [docs/engine.md](docs/engine.md#学习数据)。
- 关闭系统备份与换机迁移，密码框、无痕输入框跳过个性化学习。

---

## 已知限制

- **仅 `arm64-v8a`**；`minSdk 28`，`targetSdk 36`，`compileSdk 37`。
- 词库 `base_freq` 大面积被归一化成 1.0，**同音同长候选实际靠词条下标排序**；没有可用的词频表，这是当前 T9 与全拼差距的主因。
- 引擎的 `Menu.ends` 对每个候选都填整串长度，**分段连续选择**未实现。
- `Deploy*/SelectSchema/SetOption` 仍是空实现返回 `true`（当前单方案，够用）。
- 学习是事件流回放，无 leveldb、无资源版本握手；多设备同步没有实现（也刻意不做）。
- 仓库里仍保留 `native/rime/rime_bridge.cc`（librime 版实现）作为对照，**不参与编译**。

---

## 许可证与归属

- 本仓库整体沿用上游 **GNU GPL v3.0**（见 [LICENSE](LICENSE)）。
- 键盘 UI、资源、品牌素材的著作权归上游作者，见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
- `ai-input` 引擎为独立仓库，同样以 GPL-3.0 发布。
- 归档的上游 README 仅作历史参考，其中的 librime / rime-ice 描述**已不适用于本分支**。
