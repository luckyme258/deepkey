package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestCjkCount(t *testing.T) {
	cases := []struct {
		in   string
		want int
	}{
		{"", 0},
		{"ni", 0},
		{"你", 1},
		{"你好", 2},
		{"你好world世界", 4},
		{"，。！", 0},
		{"𠀀", 0}, // 扩展 B 区，不计入（脚本口径与 PS 版一致）
		{"㐀", 1}, // 扩展 A 区
		{"豈", 1}, // 兼容区
		{"abc你好123", 2},
	}
	for _, c := range cases {
		if got := cjkCount(c.in); got != c.want {
			t.Errorf("cjkCount(%q) = %d, want %d", c.in, got, c.want)
		}
	}
}

func TestParseInt(t *testing.T) {
	cases := []struct {
		in   string
		want int64
	}{
		{"1766000000000", 1766000000000},
		{" 12 ", 12},
		{"", 0},
		{"abc", 0},
		{"-1", -1},
	}
	for _, c := range cases {
		if got := parseInt(c.in); got != c.want {
			t.Errorf("parseInt(%q) = %d, want %d", c.in, got, c.want)
		}
	}
}

func TestSelRankOrder(t *testing.T) {
	got := []string{"4+", "0", "2", "1", "3"}
	want := []int{99, 0, 2, 1, 3}
	for i := range got {
		if selRank(got[i]) != want[i] {
			t.Errorf("selRank(%q) = %d, want %d", got[i], selRank(got[i]), want[i])
		}
	}
}

func TestComputeBasics(t *testing.T) {
	commits := []commit{
		{Ts: 1, Session: "s1", App: "a", Layout: "pinyin", Composing: "ni", CandCount: 5,
			Cands: []string{"你", "尼"}, SelIndex: 0, Committed: "你", Cjk: 1},
		{Ts: 2, Session: "s1", App: "a", Layout: "pinyin", Composing: "hao", CandCount: 5,
			Cands: []string{"好"}, SelIndex: 1, Committed: "好", Cjk: 1},
		{Ts: 3, Session: "s1", App: "a", Layout: "pinyin", Composing: "shi", CandCount: 3,
			Cands: []string{"是"}, SelIndex: 0, Committed: "世界", Cjk: 2},
		{Ts: 4, Session: "s2", App: "b", Layout: "english", Composing: "hi", CandCount: 0,
			SelIndex: 0, Committed: "hi", Cjk: 0},
	}
	lex := &lexicon{vocab: map[string]struct{}{"你": {}, "好": {}, "世界": {}}, pairs: map[string]struct{}{"你" + candSep + "好": {}}}
	undos := []undo{{Ts: 10, Session: "s1", Deleted: "好", Kind: "backspace", Cjk: 1}}

	s := compute(commits, undos, lex)

	if s.total != 4 {
		t.Fatalf("total = %d, want 4", s.total)
	}
	if s.sessionN != 2 {
		t.Errorf("sessionN = %d, want 2", s.sessionN)
	}
	if s.lenBuckets["1字"] != 2 || s.lenBuckets["2字"] != 1 || s.lenBuckets["无汉字"] != 1 {
		t.Errorf("lenBuckets = %v", s.lenBuckets)
	}
	if s.top1 != 3 { // ts=1/3/4 都是第 0 位，只有 ts=2 选了第 1 位
		t.Errorf("top1 = %d, want 3", s.top1)
	}
	// 词对：s1 内 你→好（命中）、好→世界（未命中）；s2 单条不成对 → 共 2 对 1 中
	if s.pairTotal != 2 || s.pairHit != 1 {
		t.Errorf("pair = %d/%d, want 1/2", s.pairHit, s.pairTotal)
	}
	if s.vocabHit != 3 {
		t.Errorf("vocabHit = %d, want 3", s.vocabHit)
	}
	if s.undoN != 1 || s.undoCjk != 1 {
		t.Errorf("undo = %d/%d", s.undoN, s.undoCjk)
	}
	if s.avgPinyin != 2.5 { // ni/hao/shi/hi → (2+3+3+2)/4
		t.Errorf("avgPinyin = %v, want 2.5", s.avgPinyin)
	}
}

func TestRunEndToEnd(t *testing.T) {
	dir := t.TempDir()

	// v2 表头：ts session app field layout composing candCount cands selIndex committed prefixFlag fromPrediction keystrokes candTotal effort
	commitTSV := strings.Join([]string{
		"# v2 ts session app field layout composing candCount cands selIndex committed prefixFlag fromPrediction keystrokes candTotal effort",
		"1766000000000\ts1\tcom.tencent.mm\ttext\tpinyin\tni\t8\t你\x1f尼\x1f呢\t0\t你\t0\t0\t2\t8\t0",
		"1766000001000\ts1\tcom.tencent.mm\ttext\tpinyin\thao\t8\t好\x1f号\t1\t好\t0\t0\t3\t8\t0",
		"1766000002000\ts1\tcom.tencent.mm\ttext\tpinyin\tma\t5\t吗\x1f妈\t2\t妈\t1\t1\t2\t40\t0",
		"1766000003000\ts1\tcom.tencent.mm\ttext\tt9\t426\t5\t好\x1f号\t0\t好\t0\t0\t4\t30\t1",
		"",
	}, "\n")
	if err := os.WriteFile(filepath.Join(dir, "commit-20261217.tsv"), []byte(commitTSV), 0o644); err != nil {
		t.Fatal(err)
	}
	undoTSV := "1766000002500\ts1\t妈\tbackspace\n1766000003500\ts1\t\tcomposing\n"
	if err := os.WriteFile(filepath.Join(dir, "undo-20261217.tsv"), []byte(undoTSV), 0o644); err != nil {
		t.Fatal(err)
	}

	var out strings.Builder
	if err := run(dir, "", "", &out); err != nil {
		t.Fatalf("run: %v", err)
	}
	report := out.String()

	for _, want := range []string{
		"# DeepKey 输入日志统计报告",
		"H1 上屏粒度",
		"H3 候选与重排空间",
		"H2 / H4 词表一致性",
		"按布局对比（26 键 / T9）",
		"| 改掉已上屏文本的删除 | 1 |",
		"| 缓冲内回退（未上屏） | 1 |",
		"上屏总数：4",
	} {
		if !strings.Contains(report, want) {
			t.Errorf("report 缺少 %q\n---\n%s", want, report)
		}
	}
}

// v1 老日志只有 "chinese_pinyin" 这种模式名，必须落进 legacy 桶，
// 绝不能和 v2 的 pinyin/t9 混在一起算首选率。
func TestV1LogsFallIntoTenantLegacy(t *testing.T) {
	dir := t.TempDir()
	v1 := "1766000000000\ts1\tcom.tencent.mm\ttext\tchinese_pinyin\tni\t8\t你\t0\t你\t0\t0\n"
	if err := os.WriteFile(filepath.Join(dir, "commit-20261216.tsv"), []byte(v1), 0o644); err != nil {
		t.Fatal(err)
	}

	commits, err := readCommits(dir)
	if err != nil {
		t.Fatal(err)
	}
	if len(commits) != 1 {
		t.Fatalf("commits = %d, want 1", len(commits))
	}
	if commits[0].Layout != "legacy" {
		t.Errorf("Layout = %q, want legacy", commits[0].Layout)
	}
	if commits[0].CandTotal != commits[0].CandCount {
		t.Errorf("v1 无 candTotal 列时应回退到 candCount：%d vs %d", commits[0].CandTotal, commits[0].CandCount)
	}
	if commits[0].Keystrokes != 0 || commits[0].Effort != 0 {
		t.Errorf("v1 应为零值：keys=%d effort=%d", commits[0].Keystrokes, commits[0].Effort)
	}
}

func TestLayoutStatsSplit(t *testing.T) {
	commits := []commit{
		{Layout: "pinyin", SelIndex: 0, CandCount: 8, CandTotal: 40, Cjk: 2, Keystrokes: 5},
		{Layout: "pinyin", SelIndex: 3, CandCount: 8, CandTotal: 40, Cjk: 1, Keystrokes: 7},
		{Layout: "t9", SelIndex: 0, CandCount: 0, CandTotal: 0, Cjk: 2, Keystrokes: 2},
	}
	rows := layoutStats(commits)
	if len(rows) != 2 {
		t.Fatalf("rows = %d, want 2", len(rows))
	}
	if rows[0].Layout != "pinyin" || rows[1].Layout != "t9" {
		t.Fatalf("顺序应为 pinyin 在前：%v", rows)
	}
	if rows[0].Top1 != 1 || rows[0].Total != 2 {
		t.Errorf("pinyin 首选率基数错：%+v", rows[0])
	}
	if rows[0].AvgKeys != 6 || rows[0].AvgCands != 40 {
		t.Errorf("pinyin 均值错：keys=%v cands=%v", rows[0].AvgKeys, rows[0].AvgCands)
	}
	if rows[1].NoCand != 1 {
		t.Errorf("t9 候选为空计数错：%+v", rows[1])
	}
}

func TestRunMissingDir(t *testing.T) {
	var out strings.Builder
	err := run(filepath.Join(t.TempDir(), "nope"), "", "", &out)
	if err == nil {
		t.Fatal("期望报错，实际成功")
	}
	if !strings.Contains(err.Error(), "日志目录不存在") {
		t.Errorf("错误信息不符：%v", err)
	}
}

func TestRunEmptyDir(t *testing.T) {
	var out strings.Builder
	err := run(t.TempDir(), "", "", &out)
	if err == nil || !strings.Contains(err.Error(), "没有读到任何 commit") {
		t.Fatalf("期望“没有记录”错误，实际：%v", err)
	}
}

func TestLoadLexicon(t *testing.T) {
	dir := t.TempDir()
	content := "你\t好\t们\n世\t界\n@START\t我\t你\n@COMMA\t但是\n"
	if err := os.WriteFile(filepath.Join(dir, "zh_predict.tsv"), []byte(content), 0o644); err != nil {
		t.Fatal(err)
	}
	lex, status := loadLexicon(dir)
	// 词条：你 好 们 世 界 + @START 的后续（我、你已存在）@COMMA 的后续（但是）= 7
	if len(lex.vocab) != 7 {
		t.Errorf("vocab = %v (len %d)", lex.vocab, len(lex.vocab))
	}
	if _, ok := lex.vocab["@START"]; ok {
		t.Error("伪句首标记 @START 不应进词表")
	}
	if _, ok := lex.pairs["@START"+candSep+"我"]; ok {
		t.Error("伪句首不应建词对")
	}
	// 词对只来自真实 head：你→好、你→们、世→界 = 3
	if len(lex.pairs) != 3 {
		t.Errorf("pairs = %v (len %d)", lex.pairs, len(lex.pairs))
	}
	if !strings.Contains(status, "词表 7 词") {
		t.Errorf("status = %q", status)
	}
}
