//! ページ送り（#106・#1193）。`man` と `less`（`more`）が使う。代替画面に入り、画面の行数 − 1 行ずつ本文を描き、最後の行に
//! `--More--(nn%)` を出す。
//!
//! TTY は raw（出力の LF → CR LF だけ残す。nano と同じ）にする。シグナルも切るので、Ctrl+C・`q` を自分で終わりとして扱う
//! （シグナルで殺されて raw のまま残らないように）。キーを待つ間は、キーの fd の読み込みか、その fd と「保存から戻った」の
//! キューの `poll_oneoff`（#87）で止まるだけ（時計で起きない）。戻ったら、代替画面に入り直して描き直す（ADR 0087）。
//! 画面の大きさが変わっていたら、次に描くときに組み直す（幅が変われば折り直す）。
//!
//! 探す（`/` 前向き・`?` 後ろ向き・`n` 同じ向きでもう一度・`N` 逆向きでもう一度）は、描く行の文字列に部分文字列として
//! 合うかで見る（SGR などの制御シーケンスは文字に数えないので、太字の切り替えをまたいだ語句にも合う）。パターンに大文字が
//! なければ、ASCII の大小を区別しない（less の既定と同じ）。合った行をいちばん上にする（最後のページを超えない）。
//! 合った行が最後のページの中で、いちばん上が動かなくても、その行は反転して見せ、次の探しはその行から続ける。
const io = @import("io.zig");
const tty = @import("tty.zig");
const keys = @import("keys.zig");
const events = @import("events.zig");
const cli = @import("cli.zig");
const regex = @import("regex.zig");

/// 幅 [columns] で全部の行を組み直す（呼び手が持つ）
pub const Layout = *const fn (columns: usize) void;
/// 行の数と行を取り出す
pub const Lines = struct {
    count: *const fn () usize,
    /// i 行目。次に `get` を呼ぶまで読める（呼び手の静的な領域でよい）
    get: *const fn (i: usize) []const u8,
};

pub const Options = struct {
    /// キーを読む fd（TTY。標準入力が本文のパイプのときは `/dev/tty`）
    input: io.Fd = io.STDIN,
    /// 最後の行まで見せたら閉じ、最後の画面を元の画面に書き残す（`more`）
    exit_at_end: bool = false,
};

var reader = keys.Reader.init(io.STDIN);
var input_fd: io.Fd = io.STDIN;
var restored: ?events.Queue = null;
var size: tty.Size = .{ .columns = 80, .rows = 25, .generation = 0 };
var top: usize = 0;

/// 探すパターン（前に探したもの。空なら無し）
var pattern: [64]u8 = undefined;
var pattern_len: usize = 0;
var pattern_forward = true;
/// 打っている途中のパターン（[prompting] の間だけ最後の行に出す）
var typed: [64]u8 = undefined;
var typed_len: usize = 0;
var typed_forward = true;
var prompting = false;
/// 最後に合った行。[top] がそのときのままの間だけ、その行を反転して見せる。画面をずらしたら忘れる（同じ [top] に戻っても戻さない）
var match_line: usize = 0;
var match_top: usize = 0;
var match_set = false;
/// 最後の行の案内の代わりに出す知らせ（次のキーで消える）
var message: []const u8 = "";

fn out(s: []const u8) void {
    cli.stdout.write(s);
}

fn enter() void {
    // 代替画面に入り、右端で折り返さない（1 行が画面の 1 行になる）
    out("\x1b[?1049h\x1b[?7l");
}

fn leave() void {
    out("\x1b[0m\x1b[?7h\x1b[?1049l");
    cli.stdout.flush();
}

/// 本文に使う行の数（最後の行は案内）
fn pageRows() usize {
    return if (size.rows > 1) size.rows - 1 else 1;
}

fn maxTop(lines: Lines) usize {
    const n = lines.count();
    const page = pageRows();
    return if (n > page) n - page else 0;
}

/// 最後の行（案内・知らせ・探すパターンの入力）だけを描く
fn drawStatus(lines: Lines) void {
    const n = lines.count();
    const page = pageRows();
    out("\x1b[");
    cli.stdout.uint(size.rows, 0);
    out(";1H\x1b[7m");
    if (prompting) {
        out(if (typed_forward) "/" else "?");
        out(typed[0..typed_len]);
    } else if (message.len > 0) {
        out(message);
    } else if (top + page >= n) {
        out("(END)");
    } else {
        out("--More--(");
        cli.stdout.uint(@min((top + page) * 100 / @max(n, 1), 99), 0);
        out("%)");
    }
    out("\x1b[0m\x1b[K");
    cli.stdout.flush();
}

/// 行を反転して書く（行の中の SGR のリセットのあとも反転に戻す）。探して合った行を見せるのに使う
fn outReversed(line: []const u8) void {
    out("\x1b[7m");
    var start: usize = 0;
    var i: usize = 0;
    while (i < line.len) {
        const e = skipEscape(line, i);
        if (e == i) {
            i += 1;
            continue;
        }
        const seq = line[i..e];
        i = e;
        const reset = (seq.len == 3 and seq[2] == 'm') or (seq.len == 4 and seq[2] == '0' and seq[3] == 'm');
        if (reset) {
            out(line[start..i]);
            out("\x1b[7m");
            start = i;
        }
    }
    out(line[start..]);
}

fn draw(lines: Lines) void {
    const n = lines.count();
    const page = pageRows();
    if (top > maxTop(lines)) top = maxTop(lines);
    out("\x1b[H\x1b[2J");
    var i: usize = 0;
    const marked = matchValid();
    while (i < page and top + i < n) : (i += 1) {
        if (marked and top + i == match_line) outReversed(lines.get(top + i)) else out(lines.get(top + i));
        out("\x1b[0m\n");
    }
    // 最後の行へ（本文が短くても同じ位置に案内を出す）
    drawStatus(lines);
}

/// 大きさを読み直す。幅が変わったら組み直す（いちばん上の行は、全体の中の割合を保つ）
fn refreshSize(layout: Layout, lines: Lines) void {
    const s = tty.getSize(io.STDOUT) catch return;
    if (s.generation == size.generation and s.columns == size.columns and s.rows == size.rows) return;
    const old_cols = size.columns;
    size = s;
    if (s.columns != old_cols) {
        const before = lines.count();
        match_set = false; // 折り直すと行の番号が変わる
        layout(s.columns);
        const after = lines.count();
        if (before > 0) top = top * after / before;
    }
}

/// 読んだバイトが残っていなければ、入力か「保存から戻った」を待つ。戻ったら代替画面に入り直して描き直す
fn awaitInput(lines: Lines) void {
    while (restored) |q| {
        if (!reader.idle()) return;
        const ready = events.waitInputOrQueue(input_fd, q) catch {
            restored = null; // 不正なハンドルは閉じずに手放す（drop はトラップする。nano と同じ）
            return;
        };
        if (ready.queue) {
            const redraw = q.drainRestored() catch {
                restored = null;
                return;
            };
            if (redraw) {
                enter();
                draw(lines);
            }
        }
        if (ready.input) return;
    }
}

// ---- 探す ----

fn hasUpper(s: []const u8) bool {
    for (s) |c| if (c >= 'A' and c <= 'Z') return true;
    return false;
}

/// [line] の [i] が SGR などの制御シーケンス（`ESC [` … 終わりの文字）の頭なら、その次の位置。そうでなければ [i]
fn skipEscape(line: []const u8, i: usize) usize {
    if (i + 1 >= line.len or line[i] != 0x1b or line[i + 1] != '[') return i;
    var j = i + 2;
    while (j < line.len and line[j] >= 0x20 and line[j] <= 0x3f) j += 1;
    if (j < line.len and line[j] >= 0x40 and line[j] <= 0x7e) return j + 1;
    return i;
}

/// [line] の [start] から [pat] が続くか。制御シーケンスは飛ばして数える（語の途中の太字の切り替えをまたいで合う）
fn matchAt(line: []const u8, start: usize, pat: []const u8, fold: bool) bool {
    var j = start;
    for (pat) |b| {
        while (true) {
            const e = skipEscape(line, j);
            if (e == j) break;
            j = e;
        }
        if (j >= line.len) return false;
        const a = line[j];
        if (if (fold) regex.lower(a) != regex.lower(b) else a != b) return false;
        j += 1;
    }
    return true;
}

/// [line] の中に [pat] があるか（[fold] なら ASCII の大小を区別しない。制御シーケンスは文字に数えない）
fn contains(line: []const u8, pat: []const u8, fold: bool) bool {
    if (pat.len == 0) return true;
    var i: usize = 0;
    while (i < line.len) {
        const e = skipEscape(line, i);
        if (e != i) {
            i = e;
            continue;
        }
        if (matchAt(line, i, pat, fold)) return true;
        i += 1;
    }
    return false;
}

/// 最後の探しで合った行（画面の位置が、そのとき決めた [top] のままなら有効。ずらしたら外れる）。
/// ずれたのを見たら忘れるので、あとで同じ [top] に戻っても有効にならない
fn matchValid() bool {
    if (match_set and match_top != top) match_set = false;
    return match_set;
}

/// 今のパターンで、前に合った行（なければ [top]）の次の行から [forward] の向きに探して、合った行を [top] にする。
/// 合った行が最後のページの中なら [top] は動かないが、次の探しは合った行から続ける（同じ行に止まらない）
fn search(lines: Lines, forward: bool) void {
    if (pattern_len == 0) {
        message = "No previous search pattern";
        return;
    }
    const pat = pattern[0..pattern_len];
    const fold = !hasUpper(pat);
    const n = lines.count();
    const from = if (matchValid()) match_line else top;
    var found: ?usize = null;
    if (forward) {
        var i = from + 1;
        while (i < n) : (i += 1) {
            if (contains(lines.get(i), pat, fold)) {
                found = i;
                break;
            }
        }
    } else {
        var i = from;
        while (i > 0) {
            i -= 1;
            if (contains(lines.get(i), pat, fold)) {
                found = i;
                break;
            }
        }
    }
    if (found) |i| {
        top = @min(i, maxTop(lines));
        match_line = i;
        match_top = top;
        match_set = true;
    } else {
        message = "Pattern not found";
    }
}

/// 最後の行でパターンを打たせる。Enter で決めたら true（`pattern` に入れる）、Esc・Ctrl+C・入力の終わりで取り消したら false。
/// 何も打たずに Enter なら、前のパターンのまま
fn prompt(lines: Lines, forward: bool) bool {
    typed_len = 0;
    typed_forward = forward;
    prompting = true;
    defer prompting = false;
    while (true) {
        drawStatus(lines);
        if (!reader.pending()) awaitInput(lines);
        const k = reader.next() orelse return false;
        switch (k.kind) {
            .text => {
                const s = k.slice();
                if (typed_len + s.len <= typed.len) {
                    @memcpy(typed[typed_len..][0..s.len], s);
                    typed_len += s.len;
                }
            },
            .ctrl => switch (k.c) {
                '\r', '\n' => {
                    if (typed_len > 0) {
                        @memcpy(pattern[0..typed_len], typed[0..typed_len]);
                        pattern_len = typed_len;
                    }
                    pattern_forward = forward;
                    return true;
                },
                0x03 => return false,
                0x7f, 0x08 => {
                    // UTF-8 の 1 文字（続きのバイトと先頭）を消す。消すものがなければ取り消す
                    if (typed_len == 0) return false;
                    typed_len -= 1;
                    while (typed_len > 0 and typed[typed_len] & 0xc0 == 0x80) typed_len -= 1;
                },
                0x15 => typed_len = 0, // Ctrl+U
                else => {},
            },
            .escape => return false,
            else => {},
        }
    }
}

/// [top] から始まる最後の画面を、元の画面に書き残す（`more` が閉じるとき）
fn dumpPage(lines: Lines) void {
    const n = lines.count();
    var i = top;
    const end = @min(top + pageRows(), n);
    while (i < end) : (i += 1) {
        out(lines.get(i));
        out("\x1b[0m\n");
    }
    cli.stdout.flush();
}

/// ページを送りながら見せる。q・Ctrl+C・入力の終わりで戻る
pub fn run(layout: Layout, lines: Lines, initial: tty.Size, options: Options) void {
    size = initial;
    top = 0;
    match_set = false;
    message = "";
    input_fd = options.input;
    reader = keys.Reader.init(options.input);
    const saved = tty.getMode(options.input) catch tty.Mode.cooked;
    tty.setMode(options.input, .{ .nl_to_crnl = true }) catch {};
    defer tty.setMode(options.input, saved) catch {};
    enter();
    restored = events.openRestored();
    defer if (restored) |q| q.close();

    const dump = loop(layout, lines, options);
    leave();
    if (dump) dumpPage(lines);
}

/// 画面を送るループ。最後まで見せて閉じるとき（[Options.exit_at_end]）だけ true
fn loop(layout: Layout, lines: Lines, options: Options) bool {
    while (true) {
        refreshSize(layout, lines);
        if (options.exit_at_end and top >= maxTop(lines)) return true;
        if (!reader.pending()) {
            draw(lines);
            awaitInput(lines);
        }
        const k = reader.next() orelse return false;
        message = "";
        refreshSize(layout, lines);
        const page = pageRows();
        const last = maxTop(lines);
        switch (k.kind) {
            .text => switch (k.slice()[0]) {
                'q', 'Q' => return false,
                ' ', 'f' => {
                    if (top >= last) return false;
                    top = @min(top + page, last);
                },
                'j', 'e' => top = @min(top + 1, last),
                'k', 'y' => top -|= 1,
                'b' => top -|= page,
                'd' => top = @min(top + page / 2, last),
                'u' => top -|= page / 2,
                'g', '<' => top = 0,
                'G', '>' => top = last,
                '/', '?' => {
                    const forward = k.slice()[0] == '/';
                    if (prompt(lines, forward)) search(lines, forward);
                },
                'n' => search(lines, pattern_forward),
                'N' => search(lines, !pattern_forward),
                else => {},
            },
            .ctrl => switch (k.c) {
                0x03 => return false, // Ctrl+C
                '\r', '\n', 0x0e, 0x05 => top = @min(top + 1, last), // Enter・^N・^E
                0x10, 0x19 => top -|= 1, // ^P・^Y
                0x06, 0x16 => top = @min(top + page, last), // ^F・^V
                0x02 => top -|= page, // ^B
                0x04 => top = @min(top + page / 2, last), // ^D
                0x15 => top -|= page / 2, // ^U
                else => {},
            },
            .down => top = @min(top + 1, last),
            .up => top -|= 1,
            .page_down => top = @min(top + page, last),
            .page_up => top -|= page,
            .home => top = 0,
            .end => top = last,
            else => {},
        }
        // キーごとに確かめる（描かずに続けて読んだキーで、ずらして戻したときも忘れる）
        _ = matchValid();
    }
}
