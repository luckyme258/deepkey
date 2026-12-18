# DeepKey · custom Zig engine branch

This repository is a **fork** of [CopyDeep/deepkey](https://github.com/CopyDeep/deepkey). The keyboard UI, English input, clipboard and settings screens come from upstream; the **Chinese input engine has been replaced entirely**.

- `librime` + prebuilt `rime-ice` are gone.
- Chinese input now goes through a self-written Zig engine ([`ai-input`](https://github.com/luckyme258/ai-input)) behind a stable C ABI, with only a thin JNI adapter on the Android side.
- Goal: make "why is this candidate first" readable, testable and reproducible — the scoring table, the eval corpus and the on-device probes all live in the repo.

The upstream documentation is archived unchanged: [中文](upstream-readme.zh.md) · [English](upstream-readme.en.md).

## What differs from upstream

| | upstream | this branch |
|---|---|---|
| Chinese engine | librime 1.18.0 + rime-ice | `libaiime.so` (Zig, C ABI) |
| Dictionary | rime-ice schemas, yaml, leveldb | one `assets/rime/dict.bin` (6.0 MB) |
| APK size | ≈39.4 MB | ≈17.0 MB |
| Native deps | boost / yaml-cpp / leveldb / opencc | none besides the adapter |
| T9 (9-key) | rime T9 mapping | digit index inside the engine + digit-fit scoring |
| Learning | rime userdb | append-only TSV event log, replayed into weights |

UI behaviour (iOS 18 look, Canvas drawing, zero network permission, secure-field handling) is unchanged — see the archived upstream README.

## Build

Only `git`, `zig`, `adb` and `gh` are needed locally; Gradle/AGP/NDK run in CI.

```bash
# engine (in the ai-input repo)
zig build -Dtarget=aarch64-linux-android -Drelease=true --prefix zig-out-android
# copy zig-out-android/lib/libaiime.so into native/ai/prebuilt/arm64-v8a/
# and record the commit in native/ai/prebuilt/arm64-v8a/SOURCE.txt

# APK
gh workflow run ci.yml --repo <owner>/deepkey --ref main
gh run download <run-id> -n deepkey-debug-apk -D out/
adb install -r out/app-debug.apk
```

Note: pushes to this repository do **not** trigger Actions; always dispatch explicitly.

## Status

| mode | top-1 | MRR@10 |
|---|---|---|
| QWERTY pinyin | 75.2% (82/109) | 0.7889 |
| T9 nine-key | 67.0% (73/109) | 0.7167 |

Details, scoring weights, debugging commands and known limitations: [docs/engine.md](docs/engine.md) (Chinese).

## License

GNU GPL v3.0, inherited from upstream. Keyboard UI, assets and branding remain the work of the upstream authors — see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
