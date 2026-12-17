# telemetry — DeepKey 输入日志离线统计

验证「个人词库自动演进」改造前的四条假设。纯 Go 标准库，单文件，无第三方依赖。

放进仓库的位置：`deepkey/tools/telemetry/`（`go.mod` 独立，不影响 Gradle 构建）。

## 跑法

```bash
cd tools/telemetry          # 仓库根目录没有 go.mod，必须进模块目录

# 直接跑（不需要预编译）
go run . -log <日志目录> -assets ..\..\app\src\main\assets\prediction -out report.md

# 或者编译成单文件二进制
go build -o telemetry.exe .
.\telemetry.exe -log <日志目录> -assets ..\..\app\src\main\assets\prediction
```

| 参数 | 必填 | 说明 |
|---|---|---|
| `-log` | 是 | telemetry 目录，递归扫描 `commit-*.tsv` / `undo-*.tsv` |
| `-assets` | 否 | 指向 `app/src/main/assets/prediction`，用于 H2/H4；缺省时报告标注「跳过」 |
| `-out` | 否 | 报告写入文件；缺省打印到 stdout |

## 从手机取日志

```bash
adb pull /sdcard/Android/data/com.copydeep.deepkey/files/telemetry ./telemetry
```

日志只保留最近 7 天，`PersonalDataActivity` 里"清除个人数据"会一并删掉。

## 日志格式（app 侧必须按此写）

`commit-YYYYMMDD.tsv`，表头以 `#` 开头可留可省，12 列、`\t` 分隔：

```
ts  sessionId  app  fieldClass  mode  composing  candCount  cands  selIndex  committed  prefixFlag  fromPrediction
```

- `cands`：候选词列表，用 `0x1F`（ASCII Unit Separator）连接，最多截 12 个，避免候选里含 `\t`
- `selIndex`：被选候选的 0 基下标；直接上屏未选候选记 `-1`
- `prefixFlag`：1 = 拼音没打完就上屏（说明候选没帮上忙）
- `fromPrediction`：1 = 点的是联想词而非拼音候选

`undo-YYYYMMDD.tsv`，4 列：

```
ts  sessionId  deleted  kind
```

`kind` 用来区分 `backspace`（逐字）/ `selectAllDelete`（整段回删）/ `swipeDelete`。

## 报告指标与判据

| 假设 | 指标 | 判据 |
|---|---|---|
| H1 上屏粒度 | 汉字数 1 / 2 / 3–4 / 5+ 分布 | 单字 ≥50% → head 必须按字建 |
| H2 静态词对覆盖 | 相邻上屏构成的词对，命中 `zh_predict.tsv` 的比例 | <60% → 字级 bigram 回退是强制的 |
| H3 重排天花板 | 首选率、前 3 命中、选中位置分布、候选空率 | `100% − 首选率` ≈ 重排最多能捞回多少 |
| H4 分词一致性 | 上屏文本整串命中静态词表比例 | 越低说明用户上屏粒度与词表差得越远 |

另外附 App / 输入模式分布与删除事件密度（负反馈强度）。

## 测试

```bash
# 仓库根目录没有 go.mod，进到模块目录再跑
cd tools/telemetry

go test ./...
go build -o telemetry.exe .
.\telemetry.exe -log <日志目录> -assets ..\..\app\src\main\assets\prediction -out report.md
```

## 已知口径

- 汉字判定只算 `U+3400–4DBF`、`U+4E00–9FFF`、`U+F900–FAFF`（与 PS 参考稿一致）；扩展 B 区（`𠀀` 等）不计。
- 词对统计按会话分组，遇到非汉字上屏视为断句，`prev` 清空。
- 时间戳是毫秒 Unix time，报告按本地时区格式化。
