// Command telemetry 是 DeepKey 输入埋点日志的离线统计器（验证 H1–H4）。
//
// 用法：
//
//	go run ./tools/telemetry -log ./telemetry -assets ./app/src/main/assets/prediction -out report.md
//
// 输入：adb pull 出来的 telemetry 目录，内含
//
//	commit-YYYYMMDD.tsv: ts, sessionId, app, fieldClass, mode, composing, candCount,
//	                     cands(0x1F 分隔，最多 12 个), selIndex, committed, prefixFlag, fromPrediction
//	undo-YYYYMMDD.tsv:   ts, sessionId, deleted, kind
//
// 输出：Markdown 报告（H1 上屏粒度 / H2 静态词对覆盖率 / H3 首选率与重排天花板 / H4 词表命中率）。
package main

import (
	"bufio"
	"flag"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"
)

const candSep = "\x1f"

// commit 是一条“上屏”事件。
type commit struct {
	Ts         int64
	Session    string
	App        string
	FieldClass string
	Layout     string // pinyin / t9 / english；v1 老日志是 chinese，归入 legacy
	Composing  string
	CandCount  int
	Cands      []string
	SelIndex   int
	Committed  string
	PrefixFlag int
	FromPred   int
	Keystrokes int
	CandTotal  int
	Effort     int
	Cjk        int
}

// undo 是一条“删除”事件（负反馈信号）。
type undo struct {
	Ts      int64
	Session string
	Deleted string
	Kind    string
	Cjk     int
}

func main() {
	logDir := flag.String("log", "", "telemetry 目录（必填，递归扫描 commit-*.tsv / undo-*.tsv）")
	assetsDir := flag.String("assets", "", "assets/prediction 目录（可选，用于 H2/H4 词表）")
	outFile := flag.String("out", "", "报告输出路径（可选，缺省打印到 stdout）")
	flag.Parse()

	if *logDir == "" {
		fatalf("必须指定 -log")
	}
	if err := run(*logDir, *assetsDir, *outFile, os.Stdout); err != nil {
		fatalf("%v", err)
	}
}

func fatalf(format string, args ...any) {
	fmt.Fprintf(os.Stderr, "telemetry: "+format+"\n", args...)
	os.Exit(1)
}

func run(logDir, assetsDir, outFile string, stdout io.Writer) error {
	commits, err := readCommits(logDir)
	if err != nil {
		return err
	}
	if len(commits) == 0 {
		return fmt.Errorf("没有读到任何 commit-*.tsv 记录（目录：%s）", logDir)
	}
	undos, err := readUndos(logDir)
	if err != nil {
		return err
	}

	lex, lexStatus := loadLexicon(assetsDir)
	report := buildReport(logDir, commits, undos, lex, lexStatus)

	if outFile != "" {
		if err := os.WriteFile(outFile, []byte(report), 0o644); err != nil {
			return err
		}
		fmt.Fprintf(stdout, "报告已写入：%s\n", outFile)
		return nil
	}
	fmt.Fprint(stdout, report)
	return nil
}

// ---------- 读日志 ----------

func readCommits(dir string) ([]commit, error) {
	var out []commit
	err := walkLogs(dir, "commit-", func(fields []string) {
		if len(fields) < 12 {
			return
		}
		var c commit
		c.Ts = parseInt(fields[0])
		c.Session = fields[1]
		c.App = fields[2]
		c.FieldClass = fields[3]
		c.Layout = normalizeLayout(fields[4])
		c.Composing = fields[5]
		c.CandCount = int(parseInt(fields[6]))
		if fields[7] != "" {
			c.Cands = strings.Split(fields[7], candSep)
		}
		c.SelIndex = int(parseInt(fields[8]))
		c.Committed = fields[9]
		c.PrefixFlag = int(parseInt(fields[10]))
		c.FromPred = int(parseInt(fields[11]))
		if len(fields) >= 13 {
			c.Keystrokes = int(parseInt(fields[12]))
		}
		c.CandTotal = c.CandCount
		if len(fields) >= 14 {
			if n := int(parseInt(fields[13])); n > 0 {
				c.CandTotal = n
			}
		}
		if len(fields) >= 15 {
			c.Effort = int(parseInt(fields[14]))
		}
		c.Cjk = cjkCount(c.Committed)
		out = append(out, c)
	})
	if err != nil {
		return nil, err
	}
	sort.SliceStable(out, func(i, j int) bool { return out[i].Ts < out[j].Ts })
	return out, nil
}

func readUndos(dir string) ([]undo, error) {
	var out []undo
	err := walkLogs(dir, "undo-", func(fields []string) {
		if len(fields) < 3 {
			return
		}
		u := undo{Ts: parseInt(fields[0]), Session: fields[1], Deleted: fields[2]}
		if len(fields) >= 4 {
			u.Kind = fields[3]
		}
		u.Cjk = cjkCount(u.Deleted)
		out = append(out, u)
	})
	if err != nil {
		return nil, err
	}
	return out, nil
}

// walkLogs 递归找出 dir 下 prefix 开头、.tsv 结尾的文件（按路径排序保证可复现），逐行回调。
func walkLogs(dir, prefix string, fn func(fields []string)) error {
	info, err := os.Stat(dir)
	if err != nil {
		return fmt.Errorf("日志目录不存在：%s", dir)
	}
	if !info.IsDir() {
		return fmt.Errorf("不是目录：%s", dir)
	}

	var files []string
	err = filepath.WalkDir(dir, func(path string, d os.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if d.IsDir() {
			return nil
		}
		name := d.Name()
		if strings.HasPrefix(name, prefix) && strings.HasSuffix(name, ".tsv") {
			files = append(files, path)
		}
		return nil
	})
	if err != nil {
		return err
	}
	sort.Strings(files)

	for _, path := range files {
		if err := scanFile(path, fn); err != nil {
			return err
		}
	}
	return nil
}

func scanFile(path string, fn func(fields []string)) error {
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	defer f.Close()

	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 0, 64*1024), 1024*1024) // 候选串可能较长
	first := true
	for sc.Scan() {
		line := sc.Text()
		if first {
			line = strings.TrimPrefix(line, "\ufeff") // 容忍 BOM
			first = false
		}
		if strings.TrimSpace(line) == "" || strings.HasPrefix(line, "#") {
			continue
		}
		fn(strings.Split(line, "\t"))
	}
	return sc.Err()
}

// normalizeLayout 把 v2 的 layout 列收敛成三类；v1 老日志只有 "chinese"（26 键 + T9 混在一起），
// 无法切片，单独归为 legacy 桶，绝不与 pinyin/t9 合并统计。
func normalizeLayout(raw string) string {
	switch raw {
	case "pinyin", "t9", "english":
		return raw
	case "":
		return "unknown"
	default:
		return "legacy"
	}
}

func parseInt(s string) int64 {
	n, err := strconv.ParseInt(strings.TrimSpace(s), 10, 64)
	if err != nil {
		return 0
	}
	return n
}

// ---------- 基础工具 ----------

// cjkCount 统计字符串里的汉字个数（含扩展 A 与兼容区）。
func cjkCount(s string) int {
	n := 0
	for _, r := range s {
		switch {
		case r >= 0x3400 && r <= 0x4DBF,
			r >= 0x4E00 && r <= 0x9FFF,
			r >= 0xF900 && r <= 0xFAFF:
			n++
		}
	}
	return n
}

func rate(num, den int) string {
	if den <= 0 {
		return "n/a"
	}
	return fmt.Sprintf("%.1f%%", 100*float64(num)/float64(den))
}

func pct(ratio float64) string { return fmt.Sprintf("%.1f%%", 100*ratio) }

// lexicon 是静态预测词表 + 词对集合。
type lexicon struct {
	vocab map[string]struct{}
	pairs map[string]struct{}
}

func loadLexicon(assetsDir string) (*lexicon, string) {
	lex := &lexicon{vocab: map[string]struct{}{}, pairs: map[string]struct{}{}}
	if assetsDir == "" {
		return lex, "未提供 -assets，跳过 H2/H4"
	}
	path := filepath.Join(assetsDir, "zh_predict.tsv")
	f, err := os.Open(path)
	if err != nil {
		return lex, fmt.Sprintf("找不到 %s", path)
	}
	defer f.Close()

	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 0, 64*1024), 1024*1024)
	for sc.Scan() {
		line := sc.Text()
		if strings.TrimSpace(line) == "" || strings.HasPrefix(line, "#") {
			continue
		}
		parts := strings.Split(line, "\t")
		head := strings.TrimSpace(parts[0])
		// "@START" / "@COMMA" 是伪句首标记，不是真实词：不进程词表，也不建词对
		pseudoHead := head == "" || strings.HasPrefix(head, "@")
		if !pseudoHead {
			lex.vocab[head] = struct{}{}
		}
		for _, raw := range parts[1:] {
			w := strings.TrimSpace(raw)
			if w == "" {
				continue
			}
			lex.vocab[w] = struct{}{}
			if !pseudoHead {
				lex.pairs[head+candSep+w] = struct{}{}
			}
		}
	}
	return lex, fmt.Sprintf("词表 %d 词 / 词对 %d 条", len(lex.vocab), len(lex.pairs))
}

// ---------- 统计 ----------

type stats struct {
	total       int
	sessionN    int
	lenBuckets  map[string]int
	lenOrder    []string
	avgPinyin   float64
	top1        int
	top3        int
	emptyCand   int
	predTap     int
	prefixTap   int
	selHist     map[string]int
	vocabHit    int
	pairTotal   int
	pairHit     int
	appTop      []kv
	layoutTop   []kv
	undoN       int
	undoCjk     int
	bufferUndo  int // composing / syllable_unlock：编辑器缓冲回退，不算改动已上屏文本
	undoByKind  map[string]int
	layoutRows  []layoutStat
	firstTs     int64
	lastTs      int64
	totalPick   int // 用于计算比例时排除 selIndex<0 的异常行
	oneCharRate float64
	pairCov     float64
	pairCovOK   bool
}

type kv struct {
	K string
	V int
}

func compute(commits []commit, undos []undo, lex *lexicon) *stats {
	s := &stats{
		total:      len(commits),
		lenBuckets: map[string]int{"1字": 0, "2字": 0, "3-4字": 0, "5字+": 0, "无汉字": 0},
		lenOrder:   []string{"1字", "2字", "3-4字", "5字+", "无汉字"},
		selHist:    map[string]int{},
		undoByKind: map[string]int{},
		firstTs:    commits[0].Ts,
		lastTs:     commits[len(commits)-1].Ts,
	}

	pinyinChars := 0
	pinyinN := 0
	apps := map[string]int{}
	layouts := map[string]int{}
	sessions := map[string]struct{}{}

	for _, c := range commits {
		sessions[c.Session] = struct{}{}

		switch {
		case c.Cjk <= 0:
			s.lenBuckets["无汉字"]++
		case c.Cjk == 1:
			s.lenBuckets["1字"]++
		case c.Cjk == 2:
			s.lenBuckets["2字"]++
		case c.Cjk <= 4:
			s.lenBuckets["3-4字"]++
		default:
			s.lenBuckets["5字+"]++
		}

		if c.Composing != "" {
			pinyinChars += len([]rune(c.Composing))
			pinyinN++
		}

		if c.SelIndex == 0 {
			s.top1++
		}
		if c.SelIndex >= 0 {
			s.totalPick++
		}
		if c.SelIndex >= 0 && c.SelIndex <= 2 {
			s.top3++
		}
		if c.CandCount <= 0 {
			s.emptyCand++
		}
		if c.FromPred == 1 {
			s.predTap++
		}
		if c.PrefixFlag == 1 {
			s.prefixTap++
		}

		k := strconv.Itoa(c.SelIndex)
		if c.SelIndex >= 4 {
			k = "4+"
		}
		s.selHist[k]++

		if c.App != "" {
			apps[c.App]++
		}
		layouts[c.Layout]++

		if c.Cjk > 0 {
			if _, ok := lex.vocab[c.Committed]; ok {
				s.vocabHit++
			}
		}
	}

	s.sessionN = len(sessions)
	if pinyinN > 0 {
		s.avgPinyin = float64(pinyinChars) / float64(pinyinN)
	}

	// 相邻上屏构成的词对：同会话内、跳过非汉字上屏（视为断句）
	bySession := map[string][]commit{}
	for _, c := range commits {
		bySession[c.Session] = append(bySession[c.Session], c)
	}
	for _, list := range bySession {
		prev := ""
		for _, c := range list {
			if c.Cjk <= 0 {
				prev = ""
				continue
			}
			if prev != "" {
				s.pairTotal++
				if _, ok := lex.pairs[prev+candSep+c.Committed]; ok {
					s.pairHit++
				}
			}
			prev = c.Committed
		}
	}

	s.appTop = topN(apps, 10)
	s.layoutTop = topN(layouts, 0)

	for _, u := range undos {
		s.undoByKind[u.Kind]++
		switch u.Kind {
		case "composing", "syllable_unlock":
			// 只在编辑器缓冲里退格，没有真正改掉已上屏的字，不能算负反馈
			s.bufferUndo++
		default:
			s.undoN++
			s.undoCjk += u.Cjk
		}
	}

	s.layoutRows = layoutStats(commits)

	if s.total > 0 {
		s.oneCharRate = float64(s.lenBuckets["1字"]) / float64(s.total)
	}
	if s.pairTotal > 0 {
		s.pairCov = float64(s.pairHit) / float64(s.pairTotal)
		s.pairCovOK = true
	}
	return s
}

// layoutStat 是一套布局（26 键 / T9 / 英文）的横向对比行。
// 这是融合方案验收的核心表：同一指标必须能分布局读，否则 A0.1 不通过。
type layoutStat struct {
	Layout   string
	Total    int
	Top1     int
	Top3     int
	OneChar  int
	NoCand   int
	Keys     int
	Effort   int
	AvgKeys  float64
	AvgCands float64
}

func layoutStats(commits []commit) []layoutStat {
	byLayout := map[string]*layoutStat{}
	for _, c := range commits {
		row, ok := byLayout[c.Layout]
		if !ok {
			row = &layoutStat{Layout: c.Layout}
			byLayout[c.Layout] = row
		}
		row.Total++
		if c.SelIndex == 0 {
			row.Top1++
		}
		if c.SelIndex >= 0 && c.SelIndex <= 2 {
			row.Top3++
		}
		if c.Cjk == 1 {
			row.OneChar++
		}
		if c.CandCount <= 0 {
			row.NoCand++
		}
		row.Keys += c.Keystrokes
		row.Effort += c.Effort
		row.AvgCands += float64(c.CandTotal)
	}

	order := map[string]int{"pinyin": 0, "t9": 1, "english": 2, "legacy": 3, "unknown": 4}
	out := make([]layoutStat, 0, len(byLayout))
	for _, row := range byLayout {
		if row.Total > 0 {
			row.AvgKeys = float64(row.Keys) / float64(row.Total)
			row.AvgCands = row.AvgCands / float64(row.Total)
		}
		out = append(out, *row)
	}
	sort.Slice(out, func(i, j int) bool {
		oi, iok := order[out[i].Layout]
		oj, jok := order[out[j].Layout]
		if !iok {
			oi = 90
		}
		if !jok {
			oj = 90
		}
		if oi != oj {
			return oi < oj
		}
		return out[i].Layout < out[j].Layout
	})
	return out
}

// topN 按次数降序；n<=0 表示全部。同次数按 key 升序，保证可复现。
func topN(m map[string]int, n int) []kv {
	out := make([]kv, 0, len(m))
	for k, v := range m {
		out = append(out, kv{k, v})
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].V != out[j].V {
			return out[i].V > out[j].V
		}
		return out[i].K < out[j].K
	})
	if n > 0 && len(out) > n {
		out = out[:n]
	}
	return out
}

// ---------- 报告 ----------

func buildReport(logDir string, commits []commit, undos []undo, lex *lexicon, lexStatus string) string {
	s := compute(commits, undos, lex)
	var b strings.Builder

	fmt.Fprintf(&b, "# DeepKey 输入日志统计报告\n\n")
	fmt.Fprintf(&b, "- 日志目录：`%s`\n", logDir)
	fmt.Fprintf(&b, "- 词表状态：%s\n", lexStatus)
	avgPer := 0.0
	if s.sessionN > 0 {
		avgPer = float64(s.total) / float64(s.sessionN)
	}
	fmt.Fprintf(&b, "- 上屏总数：%d（%d 个会话，平均 %.1f 次/会话）\n", s.total, s.sessionN, avgPer)
	fmt.Fprintf(&b, "- 时间范围：%s ~ %s\n\n", fmtTime(s.firstTs), fmtTime(s.lastTs))

	// H1
	b.WriteString("## H1 上屏粒度\n\n")
	b.WriteString("| 粒度 | 次数 | 占比 |\n|---|---|---|\n")
	for _, k := range s.lenOrder {
		fmt.Fprintf(&b, "| %s | %d | %s |\n", k, s.lenBuckets[k], rate(s.lenBuckets[k], s.total))
	}
	fmt.Fprintf(&b, "\n- 平均拼音串长度：%.2f 字符\n\n", s.avgPinyin)

	// H3
	b.WriteString("## H3 候选与重排空间\n\n")
	b.WriteString("| 指标 | 数值 |\n|---|---|\n")
	fmt.Fprintf(&b, "| 首选率（第 1 位被选） | %s |\n", rate(s.top1, s.total))
	fmt.Fprintf(&b, "| 前 3 命中 | %s |\n", rate(s.top3, s.total))
	fmt.Fprintf(&b, "| 非首选（第 2 位及以后） | %d |\n", s.total-s.top1)
	fmt.Fprintf(&b, "| 候选为空 | %s |\n", rate(s.emptyCand, s.total))
	fmt.Fprintf(&b, "| 点联想词上屏 | %s |\n", rate(s.predTap, s.total))
	fmt.Fprintf(&b, "| 前缀上屏（未打完就上屏） | %s |\n\n", rate(s.prefixTap, s.total))

	b.WriteString("选中位置分布（第 1 位 = 首选）：\n\n| 位置 | 次数 | 占比 |\n|---|---|---|\n")
	keys := make([]string, 0, len(s.selHist))
	for k := range s.selHist {
		keys = append(keys, k)
	}
	sort.Slice(keys, func(i, j int) bool { return selRank(keys[i]) < selRank(keys[j]) })
	for _, k := range keys {
		fmt.Fprintf(&b, "| 第 %s 位 | %d | %s |\n", selLabel(k), s.selHist[k], rate(s.selHist[k], s.total))
	}
	b.WriteString("\n")

	// H2/H4
	b.WriteString("## H2 / H4 词表一致性\n\n")
	b.WriteString("| 指标 | 数值 |\n|---|---|\n")
	fmt.Fprintf(&b, "| 相邻上屏构成词对总数 | %d |\n", s.pairTotal)
	fmt.Fprintf(&b, "| 其中命中静态词对 | %d |\n", s.pairHit)
	cov := "n/a"
	if s.pairCovOK {
		cov = rate(s.pairHit, s.pairTotal)
	}
	fmt.Fprintf(&b, "| 词对覆盖率 | %s |\n", cov)
	fmt.Fprintf(&b, "| 上屏文本命中静态词表 | %s |\n\n", rate(s.vocabHit, s.total))

	// 布局对比（融合方案的核心验收面）
	b.WriteString("## 按布局对比（26 键 / T9）\n\n")
	if len(s.layoutRows) == 0 {
		b.WriteString("（没有可用数据）\n\n")
	} else {
		b.WriteString("| 布局 | 上屏数 | 首选率 | 前 3 命中 | 单字率 | 候选为空 | 平均按键数 | 平均候选总数 |\n")
		b.WriteString("|---|---|---|---|---|---|---|---|\n")
		for _, r := range s.layoutRows {
			fmt.Fprintf(&b, "| %s | %d | %s | %s | %s | %s | %.2f | %.1f |\n",
				r.Layout, r.Total,
				rate(r.Top1, r.Total), rate(r.Top3, r.Total), rate(r.OneChar, r.Total),
				rate(r.NoCand, r.Total), r.AvgKeys, r.AvgCands)
		}
		b.WriteString("\n")
		if hasLayout(s, "legacy") {
			b.WriteString("> `legacy` 是 v1 日志（当时 26 键与 T9 共用 `chinese` 标签），**不可用于对比**，只作为历史基线保留。\n\n")
		}
		if hasLayout(s, "english") {
			b.WriteString("> `english` 参与按键与删除统计，但不进入中文首选率/单字率结论。\n\n")
		}
	}

	// 场景
	b.WriteString("## 场景分布\n\n| App | 上屏次数 |\n|---|---|\n")
	for _, a := range s.appTop {
		fmt.Fprintf(&b, "| %s | %d |\n", a.K, a.V)
	}
	b.WriteString("\n| 布局 | 上屏次数 |\n|---|---|\n")
	for _, m := range s.layoutTop {
		fmt.Fprintf(&b, "| %s | %d |\n", m.K, m.V)
	}
	b.WriteString("\n")

	// 删除
	b.WriteString("## 删除 / 负反馈\n\n| 指标 | 数值 |\n|---|---|\n")
	perCommit := "n/a"
	if s.total > 0 {
		perCommit = fmt.Sprintf("%.2f", float64(s.undoN)/float64(s.total))
	}
	fmt.Fprintf(&b, "| 改掉已上屏文本的删除 | %d |\n", s.undoN)
	fmt.Fprintf(&b, "| 删掉的汉字总数 | %d |\n", s.undoCjk)
	fmt.Fprintf(&b, "| 删除事件 / 上屏次数 | %s |\n", perCommit)
	fmt.Fprintf(&b, "| 缓冲内回退（未上屏） | %d |\n", s.bufferUndo)
	fmt.Fprintf(&b, "| └ composing 退格 | %d |\n", s.undoByKind["composing"])
	fmt.Fprintf(&b, "| └ T9 音节解锁 | %d |\n\n", s.undoByKind["syllable_unlock"])

	// 结论
	b.WriteString("## 结论\n\n")
	for _, v := range verdicts(s) {
		fmt.Fprintf(&b, "- %s\n", v)
	}
	b.WriteString("\n")

	return b.String()
}

func verdicts(s *stats) []string {
	var out []string

	if s.oneCharRate >= 0.5 {
		out = append(out, fmt.Sprintf("H1：单字上屏占 %s —— 学习/预测的 head 必须按「字」建，不能只按词。", pct(s.oneCharRate)))
	} else {
		out = append(out, fmt.Sprintf("H1：单字上屏占 %s —— 词级 head 可行，字级只作回退。", pct(s.oneCharRate)))
	}

	switch {
	case !s.pairCovOK:
		out = append(out, "H2：未提供词表或没有可用词对，覆盖率无法计算。")
	case s.pairCov < 0.6:
		out = append(out, fmt.Sprintf("H2：静态词对覆盖率 %s —— 低于 60%%，字级 bigram 回退是强制的。", pct(s.pairCov)))
	default:
		out = append(out, fmt.Sprintf("H2：静态词对覆盖率 %s —— 覆盖尚可，字级回退可先只做兜底。", pct(s.pairCov)))
	}

	top1Rate := 0.0
	if s.total > 0 {
		top1Rate = float64(s.top1) / float64(s.total)
	}
	out = append(out, fmt.Sprintf("H3：首选率 %s，前 3 命中 %s —— 重排收益上限约 %.1f 个百分点。",
		pct(top1Rate), rate(s.top3, s.total), 100-100*top1Rate))

	out = append(out, fmt.Sprintf("H4：上屏文本命中静态词表 %s —— 越低说明分词粒度与用户上屏习惯越不一致。", rate(s.vocabHit, s.total)))

	for _, r := range s.layoutRows {
		switch r.Layout {
		case "pinyin", "t9":
		default:
			continue
		}
		if r.Total < 20 {
			out = append(out, fmt.Sprintf("布局 %s：样本 %d 次，太少（<20），暂不下结论。", r.Layout, r.Total))
			continue
		}
		out = append(out, fmt.Sprintf("布局 %s：上屏 %d 次，首选率 %s，前 3 %s，单字率 %s，平均按键 %.2f —— 该布局可单独验收。",
			r.Layout, r.Total, rate(r.Top1, r.Total), rate(r.Top3, r.Total), rate(r.OneChar, r.Total), r.AvgKeys))
	}
	return out
}

func hasLayout(s *stats, name string) bool {
	for _, r := range s.layoutRows {
		if r.Layout == name {
			return true
		}
	}
	return false
}

func selRank(k string) int {
	if k == "4+" {
		return 99
	}
	n, err := strconv.Atoi(k)
	if err != nil || n < 0 {
		return 100
	}
	return n
}

// selLabel 把内部 0 基下标转成人类可读的 1 基位次（"0" → "1"，"4+" → "5+"）。
func selLabel(k string) string {
	if k == "4+" {
		return "5+"
	}
	n, err := strconv.Atoi(k)
	if err != nil || n < -1 {
		return k
	}
	if n < 0 { // 无候选 / 未记录
		return "-"
	}
	return strconv.Itoa(n + 1)
}

func fmtTime(ms int64) string {
	if ms <= 0 {
		return "n/a"
	}
	return time.UnixMilli(ms).Format("2006-01-02 15:04")
}
