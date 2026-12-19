// ai_bridge.cc — deepkey 的 rime_bridge.h 接口，实现在 ai-input 引擎上。
//
// 为什么要这一层：deepkey 的 Kotlin 侧和 rime_jni.cc 只认 rime_bridge.h 里那
// 14 个函数，跟 librime 没有任何别的关系。所以移植 = 换掉这一层的实现，
// JNI 面、界面、按键流程一行都不用改。
//
// 语义差异（必须写清楚，免得以后当成 bug 查）：
// 1. librime 的 [Menu.ends] 是"每个候选覆盖到输入的哪个字节"——它天然支持
//    分段：选了第一个词，后面的拼音继续组词。我们是"整串输入一次召回"，
//    所以每个候选都覆盖到输入末尾，选中即整串提交。这正是当前输入法该有的
//    行为（26 键直接出整句候选），但**多段连续选择**要等引擎做整句切分后再补。
// 2. Deploy/Schema/Option 全部空实现：我们没有 YAML 方案、没有 leveldb 用户
//    词典，学习是 append-only 的 TSV。保留函数只为满足头文件。
// 3. 候选的 comments 用拼音填。librime 那边是反查编码，我们就是原始拼音。

#include "rime_bridge.h"
#include "ai_ime.h"

#include <cstdio>
#include <mutex>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

namespace deepkey {
namespace {

std::mutex g_mu;
void* g_engine = nullptr;

struct Session {
    std::string input;
    // GetMenu 时缓存下来，Select 直接用；否则 Select 要重跑一次召回，
    // 在小内存机器上是白花的钱。
    std::vector<std::pair<std::string, std::string>> cands;  // (text, pinyin)
};
std::unordered_map<uint64_t, Session> g_sessions;
uint64_t g_next_id = 1;

// 九宫格判定：输入里只要出现 2~9 的数字，就说明这一串是 T9 按键流。
// 为什么不是"纯数字才算"：用户锁了音节之后 rimeInput 会变成 `ni'426` 这种
// 拼音与数字混排（T9InputBuffer.rimeInput），那仍然是九宫格输入。
bool hasT9Digit(const std::string& s) {
    for (char c : s) {
        if (c >= '2' && c <= '9') return true;
    }
    return false;
}

// 字母 → 九宫格数字。与引擎 `dict.digitOf` 必须一致（两边各写一份，是为了
// 不改 C ABI：ABI 每加一个导出都要同步头文件、版本号与 self-check 脚本）。
char digitOfLetter(char c) {
    switch (c) {
        case 'a': case 'b': case 'c': return '2';
        case 'd': case 'e': case 'f': return '3';
        case 'g': case 'h': case 'i': return '4';
        case 'j': case 'k': case 'l': return '5';
        case 'm': case 'n': case 'o': return '6';
        case 'p': case 'q': case 'r': case 's': return '7';
        case 't': case 'u': case 'v': return '8';
        case 'w': case 'x': case 'y': case 'z': return '9';
        default: return 0;
    }
}

// 把 T9 按键流压成纯数字串：字母按九宫格映射成数字，已有的数字原样保留，
// 分隔符（' 与空格）丢掉。字典侧的 t9 键就是"无声节边界的纯数字串"，
// 所以 `ni'426` 与 `64426` 会落到同一个键上。
std::string t9DigitsOf(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    for (char c : s) {
        char d = 0;
        if (c >= '2' && c <= '9') {
            d = c;
        } else if (c >= 'a' && c <= 'z') {
            d = digitOfLetter(c);
        } else if (c >= 'A' && c <= 'Z') {
            d = digitOfLetter(static_cast<char>(c - 'A' + 'a'));
        }
        if (d) out.push_back(d);
    }
    return out;
}

// AiCand 的布局必须与引擎一致；不一致就是内存里按错偏移读字符串，
// 表现为"候选全是乱码"，很难查，所以在编译期钉死。
static_assert(sizeof(AiCand) == 40, "AiCand 布局与 engine.abi.Cand 不一致");

Session* find(uint64_t id) {
    auto it = g_sessions.find(id);
    return it == g_sessions.end() ? nullptr : &it->second;
}

// 把输入整串召回一次，填进 session 的缓存。
bool refresh(Session& s, size_t limit) {
    s.cands.clear();
    if (s.input.empty()) return true;
    const int32_t cap = limit == 0 ? 9 : static_cast<int32_t>(limit);
    void* chunk = nullptr;
    if (hasT9Digit(s.input)) {
        // 九宫格：数字按键流走音节树 DP 召回（同一串里可全拼可首字母、可多词）。
        // 不按 UI 的 9 条截断 —— 用户真要打的词经常排在第 10~20 名
        // （95464 的「眼镜」在第 13），截断就永远选不到，学习也不会发生。
        const std::string digits = t9DigitsOf(s.input);
        if (digits.empty()) return true;
        chunk = ai_ime_recall_t9(g_engine, digits.c_str(), nullptr, 32);
    } else {
        chunk = ai_ime_recall_c(g_engine, s.input.c_str(), nullptr, cap);
    }
    if (!chunk) return false;
    const uint32_t n = ai_ime_chunk_count(chunk);
    AiCand* items = ai_ime_chunk_items(chunk);
    if (items) {
        s.cands.reserve(n);
        for (uint32_t i = 0; i < n; ++i) {
            s.cands.emplace_back(items[i].text ? items[i].text : "",
                                 items[i].pinyin ? items[i].pinyin : "");
        }
    }
    ai_ime_chunk_free(chunk);
    return true;
}

}  // namespace

bool Start(const Paths& paths) {
    std::lock_guard<std::mutex> lock(g_mu);
    if (g_engine) return true;

    std::string dict = paths.shared_dir + "/dict.bin";
    void* h = ai_ime_open(dict.c_str(), nullptr);
    if (!h) {
        // 退一步：shared_dir 本身就是词典（TSV 目录形态），方便调试。
        h = ai_ime_open(paths.shared_dir.c_str(), nullptr);
    }
    if (!h) {
        std::fprintf(stderr, "[ai_bridge] 打开词典失败：%s（%s）\n", dict.c_str(),
                     ai_ime_last_error() ? ai_ime_last_error() : "?");
        return false;
    }
    // 学习目录接不上不算启动失败：新装机第一次没有目录是正常的。
    if (!paths.user_dir.empty() && ai_ime_study(h, paths.user_dir.c_str()) == 0) {
        std::fprintf(stderr, "[ai_bridge] 学习目录不可用：%s\n", paths.user_dir.c_str());
    }
    g_engine = h;
    return true;
}

void Stop() {
    std::lock_guard<std::mutex> lock(g_mu);
    g_sessions.clear();
    if (g_engine) {
        ai_ime_close(g_engine);
        g_engine = nullptr;
    }
}

void BeginDeploy(const Paths&) {}
bool DeploySchema(const std::string&) { return true; }
bool DeployConfig(const std::string&, const std::string&) { return true; }

uint64_t CreateSession() {
    std::lock_guard<std::mutex> lock(g_mu);
    const uint64_t id = g_next_id++;
    g_sessions[id] = Session{};
    return id;
}

void DestroySession(uint64_t session) {
    std::lock_guard<std::mutex> lock(g_mu);
    g_sessions.erase(session);
}

bool SelectSchema(uint64_t, const std::string&) { return true; }
void SetOption(uint64_t, const std::string&, bool) {}

bool SetInput(uint64_t session, const std::string& input) {
    std::lock_guard<std::mutex> lock(g_mu);
    Session* s = find(session);
    if (!s) return false;
    s->input = input;
    s->cands.clear();
    return true;
}

bool GetMenu(uint64_t session, size_t limit, Menu* menu, bool include_comments) {
    if (!menu) return false;
    std::lock_guard<std::mutex> lock(g_mu);
    Session* s = find(session);
    if (!s || !g_engine) return false;

    if (!refresh(*s, limit)) return false;

    menu->start = 0;
    menu->texts.clear();
    menu->comments.clear();
    menu->ends.clear();
    const size_t n = limit && s->cands.size() > limit ? limit : s->cands.size();
    menu->texts.reserve(n);
    menu->comments.reserve(n);
    menu->ends.reserve(n);
    for (size_t i = 0; i < n; ++i) {
        menu->texts.push_back(s->cands[i].first);
        menu->comments.push_back(include_comments ? s->cands[i].second : std::string());
        // 整串提交：每个候选都覆盖到输入末尾（见文件头"语义差异 1"）。
        menu->ends.push_back(static_cast<int32_t>(s->input.size()));
    }
    return true;
}

bool Select(uint64_t session, size_t index, std::string* committed) {
    if (committed) committed->clear();
    std::lock_guard<std::mutex> lock(g_mu);
    Session* s = find(session);
    if (!s || !g_engine) return false;

    if (s->cands.empty() && !refresh(*s, 9)) return false;
    if (index >= s->cands.size()) return false;

    const std::string text = s->cands[index].first;
    // 上屏即学习：先落盘，成功才动内存（引擎侧保证）。失败不影响上屏。
    // 九宫格要多记一层：同一串数字上屏的是哪句话。首字母打法天生歧义大，
    // 光靠打分永远压不过四音节词条，只能靠「选过一次就记住」把它顶到前面。
    bool learned = false;
    if (hasT9Digit(s->input)) {
        const std::string digits = t9DigitsOf(s->input);
        if (!digits.empty()) learned = ai_ime_learn_t9(g_engine, digits.c_str(), text.c_str(), 1.0) != 0;
    }
    if (!learned) ai_ime_learn(g_engine, text.c_str(), 1.0);

    if (committed) *committed = text;
    s->input.clear();
    s->cands.clear();
    return true;
}

void Clear(uint64_t session) {
    std::lock_guard<std::mutex> lock(g_mu);
    Session* s = find(session);
    if (!s) return;
    s->input.clear();
    s->cands.clear();
}

std::string Version() {
    const uint32_t v = ai_ime_version();
    char buf[64];
    std::snprintf(buf, sizeof(buf), "ai-input %u.%u (abi 5)",
                  static_cast<unsigned>(v >> 16), static_cast<unsigned>(v & 0xFFFFu));
    return std::string(buf);
}

}  // namespace deepkey
