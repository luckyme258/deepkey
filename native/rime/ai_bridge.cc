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
    void* chunk = ai_ime_recall_c(g_engine, s.input.c_str(), nullptr,
                                 limit == 0 ? 9 : static_cast<int32_t>(limit));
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
    ai_ime_learn(g_engine, text.c_str(), 1.0);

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
    std::snprintf(buf, sizeof(buf), "ai-input %u.%u (abi 4)",
                  static_cast<unsigned>(v >> 16), static_cast<unsigned>(v & 0xFFFFu));
    return std::string(buf);
}

}  // namespace deepkey
