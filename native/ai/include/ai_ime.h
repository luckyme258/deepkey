// ai_ime.h — ai-input 引擎的 C ABI。
//
// 设计原则：调用方（C#/JNI/CLI）只需要这一个头文件，不需要知道 Zig。
// 所有字符串都是 UTF-8 且 NUL 结尾；所有返回值的内存归属都在注释里写明。
//
// 线程：句柄内部有锁，可以在多个宿主线程里同时调（TSF 的 ActivateEx /
// OnKeyDown 不保证同线程）。但句柄本身不能跨进程。

#ifndef AI_IME_H
#define AI_IME_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// 版本：高位 16 位 major，低 16 位 build。壳侧启动时比对，避免 dll 与壳错配。
// 2：新增 ai_ime_learn / learn_bigram / learn_trigram
// 3：新增 ai_ime_study（接学习目录，重放 TSV 事件）
// 4：新增结构体数组出口 ai_ime_recall_c / ai_ime_chunk_*（JSON 出口仍在）
// 5：新增 ai_ime_learn_t9（九宫格整句记忆：同一串数字学一次，下次置顶）
uint32_t ai_ime_version(void);

// 一条候选。字段顺序与对齐必须与引擎侧 engine.abi.Cand 完全一致：
// extern struct，8 字节对齐，sizeof = 40。
typedef struct AiCand {
    const char* text;    // 候选词，UTF-8，NUL 结尾（指进 chunk 内部）
    const char* pinyin;  // 该词的拼音，同上
    double score;        // 最终得分（用于展示/调试）
    double base;         // 静态部分得分（不含个人学习加成）
    uint8_t exact;       // 1 = 拼音完全匹配
    uint8_t seg;         // 切分段数
    uint8_t syl;         // 音节数
    uint8_t _pad;
} AiCand;

// 打开引擎。dict_path 可以是 dict.bin / TSV / 词典目录。
// profile_path 传 NULL 或空串 = 没有个人记忆（纯静态词典）。
// 失败返回 NULL，原因用 ai_ime_last_error() 取。
void* ai_ime_open(const char* dict_path, const char* profile_path);

// 关闭句柄。传 NULL 安全。
void ai_ime_close(void* h);

// 召回 + 排序，返回 JSON 数组（UTF-8，NUL 结尾），用 ai_ime_free 释放。
// 格式：[{"t":"你好","p":"nihao","s":7.07,"e":true}, …]
// max <= 0 按 9 处理，内部硬顶 300。
char* ai_ime_recall(void* h, const char* pinyin, const char* prev, int32_t max);

// 结构体数组出口（推荐）。返回 chunk，读完必须 ai_ime_chunk_free。
// prev 可以是 NULL（无上文）。
void* ai_ime_recall_c(void* h, const char* pinyin, const char* prev, int32_t max);

// T9 九宫格出口：`digits` 是用户按下的数字串（'2'~'9'，中间夹的 '\''/空格忽略）。
// 语义为「数字键前缀匹配」：字典里每个词的拼音先按音节映射成数字键（hao→426），
// 再按前缀扫描，排序规则与全拼完全一致。返回的 chunk 结构与 ai_ime_recall_c 相同，
// 其中 AiCand.pinyin 是该词的真实全拼，可直接当九宫格的拼音注释。
// 复杂度与全拼召回同阶（区间二分 + 定长 top-K），不做数字→拼音路径枚举。
void* ai_ime_recall_t9(void* h, const char* digits, const char* prev, int32_t max);

// chunk 里的候选条数。
uint32_t ai_ime_chunk_count(void* chunk);

// 候选数组首地址；按 AiCand* 读，步长 sizeof(AiCand)。chunk 为 NULL 时返回 NULL。
AiCand* ai_ime_chunk_items(void* chunk);

// 释放 chunk。传 NULL 安全。
void ai_ime_chunk_free(void* chunk);

// 接学习目录：重放该目录下所有 study-*.tsv，把衰减权重装进内存。
// 1 = 已接上；0 = 参数/IO 失败。目录不存在不算失败（首次学习时自动创建）。
int32_t ai_ime_study(void* h, const char* dir);

// 释放 ai_ime_recall 返回的 JSON 串。传 NULL 安全。
void ai_ime_free(char* s);

// 学一个词：delta 为加成权重，普通上屏 1.0，手动纠正 2.0。
// 先落盘、成功才动内存。1 = 成功。
int32_t ai_ime_learn(void* h, const char* word, double delta);

// 学一次九宫格整句：`digits` 是当时的数字串（只认 2~9），`text` 是上屏的整句。
// 同一串数字下次再打，这句话直接置顶。1 = 成功。
int32_t ai_ime_learn_t9(void* h, const char* digits, const char* text, double delta);

// 学一次二元搭配（prev → next 连用）。1 = 成功。
int32_t ai_ime_learn_bigram(void* h, const char* prev, const char* next);

// 学一次三元搭配。1 = 成功。
int32_t ai_ime_learn_trigram(void* h, const char* a, const char* b, const char* c);

// 最近一次失败的原因（UTF-8，NUL 结尾，不需要释放，按线程隔离）。成功调用会清空。
const char* ai_ime_last_error(void);

#ifdef __cplusplus
}
#endif

#endif  // AI_IME_H
