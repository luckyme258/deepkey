# ai-input 引擎接入（替换 librime）

这个目录放着"deepkey 用 ai-input 当拼音引擎"所需的东西。

## 结构

| 路径 | 作用 |
| --- | --- |
| `include/ai_ime.h` | 引擎的 C ABI（14 个导出），从 ai-input 仓库同步 |
| `prebuilt/arm64-v8a/libaiime.so` | Zig 交叉编译的引擎，`SOURCE.txt` 记着来自哪个提交 |
| `../rime/ai_bridge.cc` | **用 `ai_ime.h` 实现 `rime_bridge.h`** 的那 14 个函数 |
| `../rime/rime_jni.cc` | JNI 面，未改动 |
| `../rime/rime_bridge.cc` | librime 版实现，**保留作对照，不参与编译** |
| `../../tools/ai/build-android.sh` | 编出 `libdeepkey_rime.so` 并放进 jniLibs |

## 为什么不走 CMake

老的 `native/rime/CMakeLists.txt` 要拉 librime + boost + yaml-cpp + leveldb，编译十几分钟。
现在 native 只剩两个 `.cc`（JNI 壳 + 适配层）加一个预编译 `.so`，一条 `clang++` 就够。

## 语义差异（不是 bug，别当 bug 查）

1. **不做分段选择**：librime 的 `Menu.ends` 表示"每个候选覆盖到输入的哪个字节"，选一个字后面继续组词。我们是整串输入一次召回，所以每个候选的 `ends` 都填输入末尾，选中即整串提交。多段连续选择要等引擎做了整句切分再补。
2. **没有方案层**：`DeploySchema` / `DeployConfig` / `SelectSchema` / `SetOption` 全部空实现返回成功。我们没有 YAML 方案、没有 leveldb 用户词典。
3. **学习走 TSV**：上屏即 `ai_ime_learn`，先落盘再动内存；没有 `installation.yaml`、没有用户词典升级。
4. **候选注释是原始拼音**，不是反查编码。

## 复现

```bash
# 1. 引擎（在 ai-input 仓库，需 Zig 0.17）
zig build -Dtarget=aarch64-linux-android -Drelease=true --prefix zig-out-android
# 2. 头文件 + so 拷到这里
cp zig/include/ai_ime.h            deepkey/native/ai/include/
cp zig-out-android/lib/libaiime.so deepkey/native/ai/prebuilt/arm64-v8a/
git -C ai-input rev-parse --short HEAD > deepkey/native/ai/prebuilt/arm64-v8a/SOURCE.txt
# 3. 编适配层（需 NDK）
ANDROID_NDK_HOME=$ANDROID_HOME/ndk/27.2.12479018 bash tools/ai/build-android.sh
```

## 已知待办

- 词典还没进 APK：`Start()` 现在找 `<shared_dir>/dict.bin`，而 `RimeAssets` 解压的是 25 MB 的 `rime-ice-prebuilt.zip`。下一步改成只拷 `dict.bin`，把雾凇数据整个去掉。
- 只出了 `arm64-v8a`。老机多数是 armv7，且引擎侧还得验 4.4 内核。
