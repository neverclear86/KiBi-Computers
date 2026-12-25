//! シェルの小物（#101）
const kibi = @import("kibi");
const io = kibi.io;

/// シェルの中のエラー
/// - `OutOfMemory`: シェルの領域が足りない
/// - `Syntax`: 構文の誤り（知らせは書いた）
/// - `Incomplete`: 入力が途中で切れている（続きを読んでからもう一度読む）
/// - `Abort`: 今のコマンドをやめる（展開の誤りなど。知らせは書いた）
/// - `Interrupted`: 会話的なシェルで、前面の子が Ctrl+C・Ctrl+\ で止まった。打った行の残りをやめる（`$?` は 130・131 を入れてある。#1275）。
///   `Abort` はパイプラインの段の中で飲み込むので、分ける
pub const Error = error{ OutOfMemory, Syntax, Incomplete, Abort, Interrupted };

/// 入れ子（関数の呼び出し・複合コマンド・構文の読み）を1段深くするときに、残っていてほしいスタック（バイト。#514）。
/// 入れ子を深くしない処理（組み込み・外のプログラムを起こす・子を待つ・誤りを知らせる）が、この中に収まる大きさにする
pub const STACK_RESERVE = 32 * 1024;

/// 入れ子で使ってよい、WASM を動かすホストのスレッドのスタックの見積もり（[Frame] の単位。約 4.5 MiB。#1266）。
/// 線形メモリのスタックをほとんど使わない入れ子（`{ { { ...` など）でも、ホストのスタックは 1 段ごとに減り、尽きるとシェルごと落ちる
/// （`call stack exhausted`）ので、その前に誤りにして止まる。ワーカーのスタックの既定（5 MiB。`scheduler.workerStackKiB`）に収まり、
/// 中身が 1 コマンドずつの複合コマンドが 5 重にある関数が、100 段まで届く大きさにする（どの段にも 2 つ以上の並びがあると 90 段ほどで止まる）。
/// C1 だけの JVM では 5 MiB の 9 割ほどまで使うので、値や再帰する道のコードを変えたら測り直す
pub const HOST_STACK_BUDGET = 46_500;

/// 再帰する所ごとの、1 段のホストのスタックの見積もり（約 100 バイト単位）。フレームがいちばん大きい JVM の設定（C1 だけ）で測って
/// 決めた（値は `docs/design/resources.md` の「ワーカーのスタック」、測るのは `WorkerStackMeasurementTest`）
pub const Frame = enum(usize) {
    /// `test` の `!`・`(`
    test_expr = 10,
    /// 構文の読みのコマンド
    parse = 19,
    /// コマンドを動かす（単純なコマンド・並び・`&&`・`!` など）
    run = 20,
    /// 算術式の単項演算子
    unary = 21,
    /// 算術式の代入・`?:`
    assign = 30,
    /// `$( )` の終わりを探す読み、パスの展開
    scan = 40,
    /// `{ }`・`if`・`while` を動かす（中のコマンドが 2 つ以上の並びは、並びの [run] を別に数える）
    compound = 49,
    /// 関数の呼び出し
    call = 50,
    /// `$` の終わりを探す読み（`${ }` と `"` の中を通る）
    dollar = 51,
    /// `for`・`case` を動かす（[compound] より少し大きい）
    for_case = 52,
    /// リダイレクトの付いた複合コマンドを動かす
    redirected = 55,
    /// `eval`・`.`（組み込みを通って文字列を動かすまで。[charge] で数える）
    eval = 95,
    /// 算術式の括弧（優先順位ごとの関数を通る）
    paren = 160,
    /// 語の展開
    expand = 200,
};

var host_stack: usize = 0;

/// 入れ子を 1 段深くする。見積もりが [HOST_STACK_BUDGET] を超えるか、スタックの残りが [STACK_RESERVE] より少なければ、何も変えずに
/// `false`（これ以上深くすると、シェルが落ちうる）。`true` なら、抜けるときに同じ [frame] で [leave] を呼ぶ
pub fn enter(frame: Frame) bool {
    const cost = @intFromEnum(frame);
    if (host_stack + cost > HOST_STACK_BUDGET or kibi.stack.remaining() < STACK_RESERVE) return false;
    charge(frame);
    return true;
}

/// 確かめずに 1 段分を数える（抜けるときに [leave]）。この先の再帰が必ず [enter] を通り、超えていればそこで止まる所で使う
pub fn charge(frame: Frame) void {
    host_stack += @intFromEnum(frame);
}

pub fn leave(frame: Frame) void {
    host_stack -= @intFromEnum(frame);
}

pub fn eql(a: []const u8, b: []const u8) bool {
    if (a.len != b.len) return false;
    for (a, b) |x, y| if (x != y) return false;
    return true;
}

pub fn startsWith(s: []const u8, p: []const u8) bool {
    return s.len >= p.len and eql(s[0..p.len], p);
}

pub fn indexOf(s: []const u8, c: u8) ?usize {
    for (s, 0..) |x, i| if (x == c) return i;
    return null;
}

pub fn isDigit(c: u8) bool {
    return c >= '0' and c <= '9';
}

pub fn isAlpha(c: u8) bool {
    return (c >= 'a' and c <= 'z') or (c >= 'A' and c <= 'Z') or c == '_';
}

pub fn isAlnum(c: u8) bool {
    return isAlpha(c) or isDigit(c);
}

/// 変数の名前として正しいか
pub fn isName(s: []const u8) bool {
    if (s.len == 0 or !isAlpha(s[0])) return false;
    for (s) |c| if (!isAlnum(c)) return false;
    return true;
}

/// 符号つき整数を 10 進で書く
pub fn formatSigned(buf: []u8, v: i64) []const u8 {
    if (v >= 0) return io.formatUnsigned(buf, @intCast(v));
    buf[0] = '-';
    const mag: u64 = @as(u64, @bitCast(-%v));
    const rest = io.formatUnsigned(buf[1..], mag);
    return buf[0 .. rest.len + 1];
}

/// 10 進の整数（先頭の `+`・`-` と前後の空白を許す）。読めなければ null
pub fn parseSigned(s0: []const u8) ?i64 {
    var s = trim(s0);
    var neg = false;
    if (s.len > 0 and (s[0] == '-' or s[0] == '+')) {
        neg = s[0] == '-';
        s = s[1..];
    }
    const v = io.parseUnsigned(s) orelse return null;
    if (v > @as(u64, @intCast(std_max_i64)) + @intFromBool(neg)) return null;
    if (neg) return -%@as(i64, @bitCast(v));
    return @intCast(v);
}

const std_max_i64: i64 = 0x7fff_ffff_ffff_ffff;

pub fn trim(s: []const u8) []const u8 {
    var a: usize = 0;
    var b = s.len;
    while (a < b and isBlank(s[a])) a += 1;
    while (b > a and isBlank(s[b - 1])) b -= 1;
    return s[a..b];
}

pub fn isBlank(c: u8) bool {
    return c == ' ' or c == '\t' or c == '\n' or c == '\r';
}

// ---- 知らせ（標準エラー出力） ----

/// 知らせに入れる、入力から取った部分（式・コマンドなど）の長さの上限（バイト。#521）
pub const CLIP_LEN = 40;

/// 知らせに入れる [s] の頭。先頭の空白と改行を飛ばし、最初の改行か [CLIP_LEN] バイトの手前までにする
/// （UTF-8 の字の途中では切らない。#521・#524）。切ったかは [clipMark] で知らせる
pub fn clip(s: []const u8) []const u8 {
    const r = clipRange(s);
    return s[r.start..r.end];
}

/// [clip] で [s] の後ろを切ったなら `...`、そうでなければ空（後ろに空白と改行しか残らないときは切ったとみなさない）
pub fn clipMark(s: []const u8) []const u8 {
    const r = clipRange(s);
    for (s[r.end..]) |c| if (!isBlank(c)) return "...";
    return "";
}

const ClipRange = struct { start: usize, end: usize };

fn clipRange(s: []const u8) ClipRange {
    var a: usize = 0;
    while (a < s.len and isBlank(s[a])) a += 1;
    var b = a;
    while (b < s.len and b - a < CLIP_LEN and s[b] != '\n') b += 1;
    if (b < s.len and s[b] == '\n') {
        // 改行の前の空白（`\r` など）は出さない
        while (b > a and isBlank(s[b - 1])) b -= 1;
    } else {
        // 字の途中で止めたなら、その字の頭まで戻る
        while (b < s.len and b > a and (s[b] & 0xc0) == 0x80) b -= 1;
    }
    return .{ .start = a, .end = b };
}

/// 知らせを書く fd（外のコマンドを起こすときは、そのコマンドの `2>` の先。null なら書かない）
pub var err_fd: ?io.Fd = io.STDERR;

/// `sh: ` に続けて書く（最後に改行）
pub fn complain(parts: []const []const u8) void {
    const fd = err_fd orelse return;
    var b: [512]u8 = undefined;
    var n: usize = 0;
    const head = "sh: ";
    @memcpy(b[0..head.len], head);
    n = head.len;
    for (parts) |p| {
        const k = @min(p.len, b.len - 1 - n);
        @memcpy(b[n..][0..k], p[0..k]);
        n += k;
    }
    b[n] = '\n';
    n += 1;
    io.writeAll(fd, b[0..n]) catch {};
}
