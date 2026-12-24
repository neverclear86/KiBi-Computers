// C++ の例外を投げて受けるコマンド（#1272）。例外を受けて、デストラクターが動いたら 0 で終わる
#include <cstdio>
#include <stdexcept>
#include <string>

static int destroyed = 0;

struct Guard {
    ~Guard() { destroyed++; }
};

__attribute__((noinline)) static int parse(const std::string &text) {
    Guard guard;
    if (text.empty()) throw std::invalid_argument("empty");
    return static_cast<int>(text.size());
}

int main(int argc, char **) {
    try {
        // 引数の数で決めて、投げるかどうかをコンパイル時に決められないようにする
        std::printf("size=%d\n", parse(std::string(argc > 100 ? 1 : 0, 'x')));
    } catch (const std::invalid_argument &e) {
        std::printf("caught=%s destroyed=%d\n", e.what(), destroyed);
        return destroyed == 1 ? 0 : 1;
    }
    return 2;
}
