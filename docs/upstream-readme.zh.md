# DeepKey

<p align="center">
  <a href="docs/branding/cover-16x9.png"><img src="docs/branding/cover-16x9.png" alt="DeepKey — Android 极简离线原生输入法" width="100%"></a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/version-v1.3.1-007AFF" alt="v1.3.1">
  <img src="https://img.shields.io/badge/Android-9%2B-3DDC84?logo=android&logoColor=white" alt="Android 9+">
  <img src="https://img.shields.io/badge/license-GPL--3.0-blue" alt="GPL-3.0">
  <img src="https://img.shields.io/badge/offline-100%25-success" alt="100% Offline">
</p>

<p align="center">
  <b>简体中文</b> · <a href="README_EN.md">English</a>
</p>

面向 Android 的极简、完全离线原生输入法（IME）。以 **iOS 18 经典扁平风格** 为视觉与交互基线，纯 Kotlin + Android Views 单 `Canvas` 自绘实现，无 Compose，无任何联网权限，仅面向常规直板手机。

| 项目 | 说明 |
|---|---|
| **当前版本** | `v1.3.1` |
| **包名** | `com.copydeep.deepkey` |
| **系统支持** | Android 9+（`minSdk 28` / `targetSdk 36`） |
| **架构支持** | `arm64-v8a`（现代 64 位直板手机） |
| **开源协议** | [GNU GPL v3.0](LICENSE) |

---

## 界面预览

| 深色 · English（长按重音） | 浅色 · 简体中文 |
|---|---|
| <img src="docs/screenshots/keyboard-dark.png" alt="深色英文键盘" width="420"> | <img src="docs/screenshots/keyboard-light.png" alt="浅色中文键盘" width="420"> |

60 秒宣传片：[deepkey-promo-1080p60.mp4](docs/media/deepkey-promo-1080p60.mp4)（1080p60，GitHub 内可直接播放）

---

## 核心特性

### 隐私与完全离线
- **零联网权限**：不申请 `INTERNET` 权限，全部输入引擎、词频学习与剪切板记录仅在本机运行和保存。
- **禁止云备份与换机迁移**：全局关闭系统备份与数据迁移，密码及无痕输入框自动跳过个性化学习与敏感剪切板记录。
- **本地数据透明可控**：「本地数据」页集中展示英/中词库、表情、颜文字与剪切板记录，支持分项清除或一键重置。

### 中英文双语输入
- **英文全键盘**：字母 / 数字 / 符号三平面；离线 QuickType 智能预测与本机学习，支持原文候选格、无撇号缩略词提示（如 `dont → don't`、`im → I'm`）、候选级单步拼写建议与自动大小写（不做未经选择的自动改写）。
- **中文全键盘（全拼）**：内置 `librime 1.18.0` 与预编译 `rime-ice`（雾凇拼音），开箱即用免本机编译；支持平翘舌（`zh/z`、`ch/c`、`sh/s`）与部分前后鼻音（`en/eng`、`in/ing`）双向模糊音、触点感知 26 键拼音纠错（顺序打反、邻键按偏与非法连按，均支持设置内即时独立开关）、展开候选网格、前缀上屏与离线上下文联想。
- **中文九宫格（T9）**：在「键盘布局」中与中文全键盘二选一；支持竖屏与横屏分栏布局、级联音节锁定与「选拼音」循环、四向快划与长按十字盘、常用标点连击及数字「更多」页。
- **输入框智能适配**：自动识别密码、邮箱、地址栏、数字/电话、多行文本及终端等场景，切换合适键盘形态与 Return 动作键。

### 高频手势与效率工具
- **空格长按轨迹板**：全键盘与九宫格均支持长按空格精细移动光标，按字素簇步进不拆乱复合 Emoji，首尾边界不失焦。
- **完整手势体系**：地球键点按切换语言、长按呼出「剪切板 / 表情 / 收起」菜单；支持 Shift 单击/大写锁定/和弦/斜滑、临时切页滑选与双指和弦、加速连删及横竖屏旋转状态保持。
- **表情、颜文字与本地剪切板**：内置 Unicode 17.0 基础 Emoji 整页（按系统字体动态过滤）与常用颜文字条；本地剪切板支持「收藏 / 最近」双页卡片、全文查看、底栏原地确认删除以及复制后键盘顶边悬浮胶囊一键快捷粘贴（密码框自动隐藏）。
- **独立设置中心**：支持应用界面中/英切换、键盘布局选择、声音/触感/快捷粘贴/模糊拼音/拼音纠错独立开关、横竖屏底部留白与字号实时调节，以及完整离线开源协议阅读。

---

## 安装与启用

1. 前往 [Releases](https://github.com/CopyDeep/deepkey/releases) 下载最新安装包（`deepkey-v1.3.1-arm64-v8a-release.apk`）。
2. 安装后打开 **DeepKey**，点击 **启用键盘** 在系统设置中勾选 DeepKey，并在输入法切换器中设为当前输入法。
3. 可选使用 `adb` 安装（部分 ROM 如 ColorOS 需加 `--no-streaming`）：
   ```bash
   adb install --no-streaming -r deepkey-v1.3.1-arm64-v8a-release.apk
   adb shell ime enable com.copydeep.deepkey/.ime.DeepKeyService
   adb shell ime set com.copydeep.deepkey/.ime.DeepKeyService
   ```

---

## 从源码构建

### 环境要求
- JDK 25（字节码编译目标 Java 17），Android SDK（`compileSdk 37`，`build-tools 36.0.0`）。
- 仓库已内置预编译的 `libdeepkey_rime.so` 与 `rime-ice-prebuilt.zip`，常规构建无需 NDK / CMake。

### 构建与测试
```bash
# 运行全部 JVM 单元测试
./gradlew :app:testDebugUnitTest --console=plain

# 构建 Debug APK（arm64-v8a，或用 tools/build-apk.sh 输出至 dist/）
./gradlew :app:assembleDebug --console=plain
tools/build-apk.sh
```

连接已解锁的 `arm64-v8a` 真机后可运行仪器测试（设备需保持前台）：
```bash
./gradlew :app:connectedDebugAndroidTest --console=plain
```

### 构建签名 Release APK
复制 [keystore.properties.example](keystore.properties.example) 为 `keystore.properties` 并填写签名信息（或配置 `DEEPKEY_STORE_FILE`、`DEEPKEY_STORE_PASSWORD`、`DEEPKEY_KEY_ALIAS`、`DEEPKEY_KEY_PASSWORD`），然后运行：
```bash
tools/build-apk.sh release
```

> 可选重建：仅在升级 `librime` 或更新离线词库/图标数据时，参考 `tools/rime/`、`tools/prediction/`、`tools/emoji/`、`tools/kaomoji/` 与 `tools/icon/` 下的构建脚本。

---

## 开源许可与免责声明

- 本项目源代码基于 **GNU General Public License v3.0** 开源，完整文本见 [LICENSE](LICENSE)。
- 全部第三方开源组件、词库与数据来源的完整署名与协议见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 及应用内「关于 → 开源许可」。
- **免责声明**：DeepKey 为独立的开源实现，与 Apple Inc. 无任何隶属、授权或背书关系。应用不包含任何 Apple 专有字体、音效、图片或代码资源；全部字体、Emoji 字形与按键音效均由设备系统提供。
