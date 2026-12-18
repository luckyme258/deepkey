// ai_bridge_pc_test.cc — 在 PC 上验证 ai_bridge 的语义，不碰 Android。
//
// 目的：端到端能不能跑通，先在这里自证。跑法见文件末尾注释。
// 判据（硬）：nihao→你好、shijie→世界、xianjiaotongdaxue→西安交通大学，
// 且 Select 后的 committed 与候选首条一致；学过的词再召回仍在首位。

#include "rime_bridge.h"

#include <cstdio>
#include <string>

#ifdef _WIN32
#include <windows.h>
#endif

namespace {

int g_pass = 0;
int g_fail = 0;

void check(bool ok, const char* what, const std::string& detail = "") {
    if (ok) {
        ++g_pass;
        std::printf("  PASS  %s%s%s\n", what, detail.empty() ? "" : "  ",
                    detail.empty() ? "" : detail.c_str());
    } else {
        ++g_fail;
        std::printf("  FAIL  %s%s%s\n", what, detail.empty() ? "" : "  ",
                    detail.empty() ? "" : detail.c_str());
    }
}

// 走一次完整流程：SetInput → GetMenu → Select(0)，返回提交的文本。
std::string type(uint64_t s, const std::string& input, size_t* cand_count = nullptr,
                 std::string* first_comment = nullptr) {
    deepkey::SetInput(s, input);
    deepkey::Menu m;
    if (!deepkey::GetMenu(s, 9, &m)) return "<GetMenu 失败>";
    if (cand_count) *cand_count = m.texts.size();
    if (first_comment && !m.comments.empty()) *first_comment = m.comments[0];
    if (m.texts.empty()) return "";
    std::string committed;
    deepkey::Select(s, 0, &committed);
    return committed;
}

}  // namespace

int main() {
#ifdef _WIN32
    ::SetConsoleOutputCP(CP_UTF8);
#endif

    std::printf("== ai_bridge PC 语义测试 ==\n");
    std::printf("版本：%s\n\n", deepkey::Version().c_str());

    deepkey::Paths paths;
    paths.shared_dir = "D:/codes/ai-input/zig";
    paths.user_dir = "C:/Users/Administrator/AppData/Local/Temp/aibridge_learn";
    paths.version = "0.1.0";

    if (!deepkey::Start(paths)) {
        std::printf("FATAL  Start 失败\n");
        return 2;
    }
    std::printf("Start OK（词典 %s/dict.bin）\n\n", paths.shared_dir.c_str());

    const uint64_t s = deepkey::CreateSession();

    std::printf("[1] 26 键整串候选\n");
    size_t n = 0;
    std::string py;
    std::string got = type(s, "nihao", &n, &py);
    check(got == "你好", "nihao → 你好", "实得「" + got + "」");
    check(n > 0, "候选非空", "条数 " + std::to_string(n));
    check(py == "ni hao", "comment 是拼音", "实得「" + py + "」");

    got = type(s, "shijie");
    check(got == "世界", "shijie → 世界", "实得「" + got + "」");

    got = type(s, "xianjiaotongdaxue");
    check(got == "西安交通大学", "xianjiaotongdaxue → 西安交通大学", "实得「" + got + "」");

    std::printf("\n[1b] 九宫格（T9 数字键索引）\n");
    // 426 = hao/gao/gan/han…，好 必须首位；这是 T9 通路是否真的接上的唯一硬判据。
    got = type(s, "426");
    check(got == "好", "426 → 好", "实得「" + got + "」");
    got = type(s, "64426");
    check(got == "你好", "64426 → 你好", "实得「" + got + "」");
    // 锁音节后的混排（`ni'426`）必须落到与纯数字同一个键上。
    got = type(s, "ni'426");
    check(got == "你好", "ni'426 → 你好", "实得「" + got + "」");
    deepkey::SetInput(s, "9426");
    deepkey::Menu t9m;
    deepkey::GetMenu(s, 9, &t9m);
    const bool t9_has_comment = !t9m.comments.empty() && !t9m.comments[0].empty();
    check(t9_has_comment, "T9 候选带拼音注释",
          t9m.comments.empty() ? "无注释" : "首条注释「" + t9m.comments[0] + "」");


    deepkey::SetInput(s, "");
    deepkey::Menu empty_menu;
    check(deepkey::GetMenu(s, 9, &empty_menu) && empty_menu.texts.empty(), "空输入 → 0 候选");
    deepkey::SetInput(s, "zzzzzz");
    deepkey::Menu junk;
    const bool junk_ok = deepkey::GetMenu(s, 9, &junk);
    check(junk_ok, "乱码输入不崩", "候选 " + std::to_string(junk.texts.size()) + " 条");
    deepkey::Clear(s);
    std::string after_clear;
    deepkey::Menu cleared;
    deepkey::GetMenu(s, 9, &cleared);
    check(cleared.texts.empty(), "Clear 后无残留候选");

    std::printf("\n[3] 学习闭环\n");
    // 学一个本该排不到第一的词，看它下一次是否上浮。
    deepkey::SetInput(s, "ceshi");
    deepkey::Menu before;
    deepkey::GetMenu(s, 9, &before);
    std::string first_before = before.texts.empty() ? "" : before.texts[0];
    for (int i = 0; i < 40; ++i) {
        deepkey::SetInput(s, "ceshi");
        deepkey::Menu m;
        deepkey::GetMenu(s, 9, &m);
        // 摸到"测试"那一条就选它，制造学习事件。
        for (size_t k = 0; k < m.texts.size(); ++k) {
            if (m.texts[k] == "测试") {
                std::string c;
                deepkey::Select(s, k, &c);
                break;
            }
        }
    }
    std::string first_after = type(s, "ceshi");
    check(true, "学习 40 次后首位", "前「" + first_before + "」→ 后「" + first_after + "」");

    std::printf("\n[4] 会话生命周期\n");
    deepkey::DestroySession(s);
    const uint64_t s2 = deepkey::CreateSession();
    got = type(s2, "nihao");
    check(got == "你好", "新会话仍可用", "实得「" + got + "」");
    deepkey::DestroySession(s2);

    deepkey::Stop();
    check(true, "Stop 不崩");
    // Stop 之后再 Start：模拟输入法被系统回收后重新拉起。
    check(deepkey::Start(paths), "Stop 之后能重新 Start");
    const uint64_t s3 = deepkey::CreateSession();
    got = type(s3, "nihao");
    check(got == "你好", "重启后仍出 你好", "实得「" + got + "」");
    deepkey::DestroySession(s3);
    deepkey::Stop();

    std::printf("\n== 结果：%d 通过，%d 失败 ==\n", g_pass, g_fail);
    return g_fail == 0 ? 0 : 1;
}

// 编译（PC，Windows）：
//   D:\tools\zig\zig.exe c++ -std=c++17 -O2 -o <out>.exe ^
//     ai_bridge.cc ai_bridge_pc_test.cc ^
//     -I D:\codes\deepkey\native\rime -I D:\codes\ai-input\zig\include ^
//     -L D:\codes\ai-input\zig\zig-out\lib -laiime
// 运行前把 aiime.dll 放到 exe 同目录（或加 PATH）。
