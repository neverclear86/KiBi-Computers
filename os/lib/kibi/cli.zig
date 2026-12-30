//! コマンドを書くための小物（#103・#475）: 文字列・知らせ・まとめて書く出力・オプションの読み方・行の読み方・パスの組み立て・
//! ほかのプログラムを動かすこと（`env`・`xargs`）。
//!
//! 知らせは `プログラムの名前: 対象: 説明` の形で標準エラー出力に書く。名前は [setName] で決める（既定は `argv[0]` の最後の部分）。
const io = @import("io.zig");
const errno = @import("errno.zig");
const process = @import("process.zig");
const fs = @import("fs.zig");
const tty = @import("tty.zig");

pub const Error = errno.Error;

/// 使い方の誤りの終了コード
pub const USAGE: u8 = 2;

// ---- 文字列 ----

pub fn eql(a: []const u8, b: []const u8) bool {
    if (a.len != b.len) return false;
    for (a, b) |x, y| if (x != y) return false;
    return true;
}

pub fn startsWith(s: []const u8, p: []const u8) bool {
    return s.len >= p.len and eql(s[0..p.len], p);
}

/// バイトの辞書順で [a] が [b] より前か
pub fn lessThan(a: []const u8, b: []const u8) bool {
    const n = @min(a.len, b.len);
    for (a[0..n], b[0..n]) |x, y| {
        if (x != y) return x < y;
    }
    return a.len < b.len;
}

/// 名前の順に並べる
pub fn sort(items: [][]const u8) void {
    sortBy([]const u8, items, lessThan);
}

/// [less] の順に並べる（シェルソート。数千個までを想定。安定ではない）
pub fn sortBy(comptime T: type, items: []T, comptime less: fn (T, T) bool) void {
    var gap: usize = items.len / 2;
    while (gap > 0) : (gap /= 2) {
        var i = gap;
        while (i < items.len) : (i += 1) {
            const v = items[i];
            var j = i;
            while (j >= gap and less(v, items[j - gap])) : (j -= gap) items[j] = items[j - gap];
            items[j] = v;
        }
    }
}

/// UTF-8 の文字の数（続きのバイトを数えない。表示の幅のおおよそ）
pub fn charCount(s: []const u8) usize {
    var n: usize = 0;
    for (s) |c| n += @intFromBool(c & 0xc0 != 0x80);
    return n;
}

/// パスの最後の部分（末尾の `/` は除く。`/` だけなら `/`）
pub fn basename(path: []const u8) []const u8 {
    var end = path.len;
    while (end > 1 and path[end - 1] == '/') end -= 1;
    var start = end;
    while (start > 0 and path[start - 1] != '/') start -= 1;
    if (start == end) return if (path.len > 0 and path[0] == '/') "/" else path;
    return path[start..end];
}

/// パスの親の部分（`dirname`。末尾の `/` は除く。`/` を含まなければ `.`、根の直下なら `/`）
pub fn dirname(path: []const u8) []const u8 {
    var end = path.len;
    while (end > 1 and path[end - 1] == '/') end -= 1;
    while (end > 0 and path[end - 1] != '/') end -= 1;
    if (end == 0) return ".";
    while (end > 1 and path[end - 1] == '/') end -= 1;
    return path[0..end];
}

/// [dir] と [name] を `/` でつないで [buf] に書く
pub fn join(buf: []u8, dir: []const u8, name: []const u8) Error![]const u8 {
    const slash = dir.len > 0 and dir[dir.len - 1] != '/';
    const n = dir.len + @intFromBool(slash) + name.len;
    if (n > buf.len) return error.NAMETOOLONG;
    @memcpy(buf[0..dir.len], dir);
    if (slash) buf[dir.len] = '/';
    @memcpy(buf[n - name.len .. n], name);
    return buf[0..n];
}

/// 書き足して使うパス（再帰で名前を足し、戻るときに切る）
pub const PathBuf = struct {
    buf: [fs.MAX_PATH]u8 = undefined,
    len: usize = 0,

    pub fn set(self: *PathBuf, path: []const u8) Error!void {
        if (path.len > self.buf.len) return error.NAMETOOLONG;
        @memcpy(self.buf[0..path.len], path);
        self.len = path.len;
    }

    /// 名前を足す。戻すときは前の長さを [truncate] に渡す
    pub fn push(self: *PathBuf, name: []const u8) Error!usize {
        const old = self.len;
        const joined = try join(self.buf[0..], self.buf[0..old], name);
        self.len = joined.len;
        return old;
    }

    pub fn truncate(self: *PathBuf, len: usize) void {
        self.len = len;
    }

    pub fn slice(self: *const PathBuf) []const u8 {
        return self.buf[0..self.len];
    }
};

// ---- 知らせ ----

var name_buf: []const u8 = "";

/// 知らせに使うプログラムの名前を決める
pub fn setName(name: []const u8) void {
    name_buf = name;
}

fn progName() []const u8 {
    if (name_buf.len > 0) return name_buf;
    const argv = process.args() catch return "?";
    return if (argv.len > 0) basename(argv[0]) else "?";
}

/// `名前: [対象: ]説明` を標準エラー出力に書く
pub fn warn(subject: ?[]const u8, message: []const u8) void {
    warnAs(progName(), subject, message);
}

/// [warn] の、名前を指定する形
pub fn warnAs(prog: []const u8, subject: ?[]const u8, message: []const u8) void {
    // 順が混ざらないように、ためた標準出力を先に書く。書けなくても、この知らせを出してから扱う
    const lost = stdout.drain();
    io.err(prog);
    io.err(": ");
    if (subject) |s| {
        io.err(s);
        io.err(": ");
    }
    io.err(message);
    io.err("\n");
    if (lost) |e| writeFailed(e);
}

/// エラーの説明（strerror 相当）で [warn] する
pub fn warnErr(subject: ?[]const u8, err: Error) void {
    warn(subject, errno.describe(err));
}

/// 使い方の誤りを知らせて [USAGE] を返す
pub fn usage(message: []const u8, synopsis: []const u8) u8 {
    return usageAs(progName(), message, synopsis);
}

/// [usage] の、名前を指定する形（シェルの組み込みが、同じ名前のコマンドと同じ文を出すのに使う）
pub fn usageAs(prog: []const u8, message: []const u8, synopsis: []const u8) u8 {
    warnAs(prog, null, message);
    io.err("usage: ");
    io.err(synopsis);
    io.err("\n");
    return USAGE;
}

/// 知らないオプションを知らせて [USAGE] を返す
pub fn badOption(c: u8, synopsis: []const u8) u8 {
    var msg = "unknown option -?".*;
    msg[msg.len - 1] = c;
    return usage(&msg, synopsis);
}

// ---- 標準出力に書けなかったとき（#1442） ----
//
// 扱いはここの 1 か所にまとめる（設計書 stage1-basic-os.md の決定 13）。`PIPE`（読み手が先に閉じた）は黙ってやめ、
// ほかは `<コマンド>: write error: <理由>` を標準エラー出力に書いて、0 でない終了コードで終わる。
// コマンドは、標準出力には [stdout]（か、fd が標準出力の [Writer]）か [put] で書く（`io.writeAll` を直に使わない）

/// 標準出力に書けなかったときの終了コード。終了コード 1 が結果を表すコマンド（`diff` の「違う」・`grep` の「合う行がない」）は、
/// `main` の始めに、誤りのコードにする
pub var write_error_status: u8 = 1;

/// 標準出力に書けなかった理由を知らせる。`PIPE` は黙る。知らせたら true（ほかの出力先があって終わらない `tee` が使う）
pub fn warnWriteError(err: Error) bool {
    if (err == error.PIPE) return false;
    warnErr("write error", err);
    return true;
}

/// 標準出力に書けなかったときの扱い: `PIPE` なら何もせず戻る（呼び手が黙ってやめる）。ほかは知らせて [write_error_status] で終わる
pub fn writeFailed(err: Error) void {
    if (warnWriteError(err)) process.exit(write_error_status);
}

/// 標準出力に、ためずに全部書く。読み手が閉じていたら false（呼び手は黙ってやめる）。ほかの失敗は、知らせて終わる
pub fn put(bytes: []const u8) bool {
    io.writeAll(io.STDOUT, bytes) catch |e| {
        writeFailed(e);
        return false;
    };
    return true;
}

// ---- まとめて書く出力 ----

/// 小さな書き込みをまとめて fd に書く。書けなかったら [failed] を立て、以後は捨てる。fd が標準出力なら、[writeFailed] で扱う
/// （`PIPE` のほかは、そこで終わる）。ほかの fd（出力のファイル）は、呼び手が [reason] を知らせる
pub const Writer = struct {
    fd: io.Fd,
    buf: []u8,
    len: usize = 0,
    failed: bool = false,
    /// 書けなかった理由（[failed] のとき）
    reason: Error = error.IO,

    pub fn write(self: *Writer, bytes: []const u8) void {
        if (self.failed) return;
        if (self.len + bytes.len > self.buf.len) {
            self.flush();
            if (self.failed) return;
            if (bytes.len >= self.buf.len) {
                if (self.send(bytes)) |e| self.report(e);
                return;
            }
        }
        @memcpy(self.buf[self.len..][0..bytes.len], bytes);
        self.len += bytes.len;
    }

    /// ほかのプログラムやカーネルが決めた文字列（argv・マウントの位置など）を書く。制御文字（0x00〜0x1F・0x7F）は `?` にする
    /// （端末に ESC や改行をそのまま送らない）
    pub fn printable(self: *Writer, bytes: []const u8) void {
        var start: usize = 0;
        for (bytes, 0..) |c, i| {
            if (c < 0x20 or c == 0x7f) {
                self.write(bytes[start..i]);
                self.byte('?');
                start = i + 1;
            }
        }
        self.write(bytes[start..]);
    }

    pub fn byte(self: *Writer, c: u8) void {
        self.write(&[_]u8{c});
    }

    /// 符号なし整数を 10 進で、[width] に満たなければ左を空白で埋めて書く
    pub fn uint(self: *Writer, v: u64, width: usize) void {
        var tmp: [20]u8 = undefined;
        const s = io.formatUnsigned(&tmp, v);
        self.pad(s.len, width);
        self.write(s);
    }

    /// 符号なし整数を 10 進で、[width] 桁に満たなければ左を `0` で埋めて書く（日時の欄に使う）
    pub fn uintZero(self: *Writer, v: u64, width: usize) void {
        var i = digits(v);
        while (i < width) : (i += 1) self.byte('0');
        self.uint(v, 0);
    }

    /// [used] が [width] に満たない分の空白を書く
    pub fn pad(self: *Writer, used: usize, width: usize) void {
        var i = used;
        while (i < width) : (i += 1) self.byte(' ');
    }

    pub fn flush(self: *Writer) void {
        if (self.drain()) |e| self.report(e);
    }

    /// ためた分を書く。今回の書き込みが失敗したら、その理由（扱いは呼び手）
    fn drain(self: *Writer) ?Error {
        const n = self.len;
        self.len = 0;
        if (self.failed or n == 0) return null;
        return self.send(self.buf[0..n]);
    }

    fn send(self: *Writer, bytes: []const u8) ?Error {
        io.writeAll(self.fd, bytes) catch |e| {
            self.failed = true;
            self.reason = e;
            return e;
        };
        return null;
    }

    fn report(self: *const Writer, e: Error) void {
        if (self.fd == io.STDOUT) writeFailed(e);
    }
};

var stdout_buf: [4096]u8 = undefined;
/// 標準出力（終わる前に `flush` する）
pub var stdout: Writer = .{ .fd = io.STDOUT, .buf = &stdout_buf };

/// 10 進の桁数
pub fn digits(v: u64) usize {
    var n: usize = 1;
    var x = v;
    while (x >= 10) : (x /= 10) n += 1;
    return n;
}

// ---- オプション ----

/// 短いオプション（`-a`・`-abc`・`-n 5`・`-n5`）を順に読む。`--` か、`-` で始まらない引数（`-` だけを含む）でやめる
pub const Args = struct {
    argv: []const []const u8,
    i: usize = 1,
    /// 今読んでいる引数の中の位置（0 なら次の引数から）
    pos: usize = 0,

    pub fn init(argv: []const []const u8) Args {
        return .{ .argv = argv, .i = @min(1, argv.len) };
    }

    /// 次のオプションの文字。もうなければ null（残りは [rest]）
    pub fn next(self: *Args) ?u8 {
        if (self.pos == 0) {
            if (self.i >= self.argv.len) return null;
            const a = self.argv[self.i];
            if (eql(a, "--")) {
                self.i += 1;
                return null;
            }
            if (a.len < 2 or a[0] != '-') return null;
            self.pos = 1;
        }
        const a = self.argv[self.i];
        const c = a[self.pos];
        self.pos += 1;
        if (self.pos >= a.len) {
            self.i += 1;
            self.pos = 0;
        }
        return c;
    }

    /// 今のオプションの値（同じ引数の残りか、次の引数）。なければ null
    pub fn value(self: *Args) ?[]const u8 {
        if (self.pos > 0) {
            const v = self.argv[self.i][self.pos..];
            self.i += 1;
            self.pos = 0;
            return v;
        }
        if (self.i >= self.argv.len) return null;
        const v = self.argv[self.i];
        self.i += 1;
        return v;
    }

    /// オプションの後ろの引数
    pub fn rest(self: *const Args) []const []const u8 {
        return self.argv[@min(self.i, self.argv.len)..];
    }
};

// ---- 行の読み方 ----

/// fd から 1 行ずつ読む。[buf] より長い行は、[buf] の大きさで切って返す（続きは次の行として返す）
pub const LineReader = struct {
    fd: io.Fd,
    buf: []u8,
    start: usize = 0,
    end: usize = 0,
    eof: bool = false,

    pub fn init(fd: io.Fd, buf: []u8) LineReader {
        return .{ .fd = fd, .buf = buf };
    }

    pub const Line = struct {
        /// 改行を除いた中身
        text: []const u8,
        /// 改行で終わっていた
        newline: bool,
    };

    /// 次の行。もうなければ null
    pub fn next(self: *LineReader) Error!?Line {
        while (true) {
            var i = self.start;
            while (i < self.end) : (i += 1) {
                if (self.buf[i] == '\n') {
                    const line = self.buf[self.start..i];
                    self.start = i + 1;
                    return .{ .text = line, .newline = true };
                }
            }
            if (self.eof or self.end - self.start == self.buf.len) {
                if (self.start == self.end) return null;
                const line = self.buf[self.start..self.end];
                self.start = self.end;
                return .{ .text = line, .newline = false };
            }
            // 残りを前に寄せて読み足す
            const left = self.end - self.start;
            if (self.start > 0) {
                var k: usize = 0;
                while (k < left) : (k += 1) self.buf[k] = self.buf[self.start + k];
                self.start = 0;
                self.end = left;
            }
            const n = try io.read(self.fd, self.buf[self.end..]);
            if (n == 0) self.eof = true;
            self.end += n;
        }
    }
};

/// 入力を開く（`-` は標準入力）
pub fn openInput(path: []const u8) Error!io.Fd {
    if (eql(path, "-")) return io.STDIN;
    const fd = try fs.open(path, .{});
    errdefer io.close(fd) catch {};
    const st = try fs.fstat(fd);
    if (st.kind == .directory) return error.ISDIR;
    return fd;
}

/// [openInput] で開いた fd を閉じる（標準入力は閉じない）
pub fn closeInput(fd: io.Fd) void {
    if (fd != io.STDIN) io.close(fd) catch {};
}

// ---- ほかのプログラムを動かす ----

/// 既定の `PATH`（環境変数がないとき。シェルと同じ。`/home/bin` は利用者のコマンドの置き場。#1186）
pub const DEFAULT_PATH = "/bin:/sbin:/home/bin";

/// [name] のプログラムを探して、絶対パスを [buf] に書く。`/` を含めばそのまま（cwd につなぐ）、
/// 含まなければ [search]（`:` で区切ったディレクトリ。空の要素は `.`）から普通のファイルを探す。見つからなければ null
pub fn findProgram(buf: []u8, name: []const u8, search: []const u8) ?[]const u8 {
    for (name) |c| {
        if (c == '/') return fs.absolute(buf, name) catch null;
    }
    if (name.len == 0) return null;
    var rest = search;
    while (true) {
        var end: usize = 0;
        while (end < rest.len and rest[end] != ':') end += 1;
        const dir = if (end == 0) "." else rest[0..end];
        var tmp: [fs.MAX_PATH]u8 = undefined;
        if (join(&tmp, dir, name)) |joined| {
            if (fs.stat(joined)) |st| {
                if (st.kind == .file) return fs.absolute(buf, joined) catch null;
            } else |_| {}
        } else |_| {}
        if (end == rest.len) break;
        rest = rest[end + 1 ..];
    }
    return null;
}

/// 子の終わり方を終了コードにする（シェルの `$?` と同じ。正常な終わりは下位 8 ビット、シグナルは 128 + 番号、
/// クラッシュは 139。表は ADR 0046 の「追記（#1196）」と `docs/syscalls/*/kibi-process.md` の「終了コード」）
pub fn exitCode(s: process.ExitStatus) u8 {
    return switch (s) {
        .exited => |c| @truncate(c),
        .killed => |sig| if (sig) |x| switch (x) {
            .interrupt => 130,
            .quit => 131,
            .terminate => 143,
            .kill => 137,
        } else 137,
        .crashed => 139,
    };
}

/// 異常な終わり方の短い説明（英語。対話型のシェルが 1 行で知らせる。#1196）。正常な終わりと、
/// Ctrl+C（打った人が分かっているので知らせない）は null
pub fn abnormalExitText(s: process.ExitStatus) ?[]const u8 {
    return switch (s) {
        .exited => null,
        .killed => |sig| if (sig) |x| switch (x) {
            .interrupt => null,
            .quit => "quit by SIGQUIT",
            .terminate => "terminated by SIGTERM",
            .kill => "killed by SIGKILL",
        } else "killed",
        .crashed => "crashed",
    };
}

/// 子を起こせなかったときの終了コード（見つからない 127、ほか 126。シェルと同じ）
pub fn spawnFailureCode(err: Error) u8 {
    return if (err == error.NOENT) 127 else 126;
}

/// 引数の数の上限（[run]。スクリプトとして動かすときインタプリタを前に足すので、[process.MAX_SPAWN_ARGS] より 1 つ少ない）
pub const MAX_RUN_ARGS = process.MAX_SPAWN_ARGS - 1;

/// [run] がスクリプトをインタプリタに渡す引数の並び（スタックに置くと 32 KiB になるので静的に置く）
var run_list: [process.MAX_SPAWN_ARGS][]const u8 = undefined;

// ---- WASM でないファイル（スクリプト） ----

/// スクリプトの先頭を見るバイト数（シバンの行と、バイナリの見分け。カーネルのシバンの行の上限と同じ）
pub const SCRIPT_HEAD = 256;

/// [path] が Lua のスクリプトの名前（`.lua` で終わる）か
pub fn isLuaName(path: []const u8) bool {
    const suffix = ".lua";
    return path.len >= suffix.len and eql(path[path.len - suffix.len ..], suffix);
}

/// [path] の先頭（最大 [SCRIPT_HEAD] バイト）を [buf] に読む（読めなければ空）
pub fn readHead(path: []const u8, buf: *[SCRIPT_HEAD]u8) []const u8 {
    const fd = fs.open(path, .{}) catch return buf[0..0];
    defer io.close(fd) catch {};
    const n = io.readAll(fd, buf) catch 0;
    return buf[0..n];
}

/// スクリプトを動かすプログラムと、シバンの引数
pub const Interpreter = struct {
    path: []const u8,
    arg: ?[]const u8 = null,
    /// カーネルが自分でたどる形のシバンの行（256 バイト以内で終わり、NUL がない）から取った。このとき spawn の `NOEXEC` は、
    /// このインタプリタの先で断られたものなので、起こし直さない（起こし直すと、カーネルの理由の行が 2 回出る。#1333）
    followed: bool = false,
};

/// `NOEXEC` のファイル [path]（先頭は [head]）を何に渡すか（#19。sh と [run] が使う）:
/// シバン（`#!`。引数は 1 つまで）→ 名前が `.lua` で終わるなら `/bin/lua` → [sh]。
/// 返すものは [head] の中を指すことがある
pub fn interpreterFor(path: []const u8, head: []const u8, sh: []const u8) Interpreter {
    if (startsWith(head, "#!")) {
        var end: usize = 2;
        while (end < head.len and head[end] != '\n') end += 1;
        const line = trimBlanks(head[2..end]);
        var i: usize = 0;
        while (i < line.len and line[i] != ' ' and line[i] != '\t') i += 1;
        if (i > 0) {
            const rest = trimBlanks(line[i..]);
            var followed = end < head.len or head.len < SCRIPT_HEAD;
            for (head[2..end]) |c| {
                if (c == 0) followed = false;
            }
            return .{ .path = line[0..i], .arg = if (rest.len > 0) rest else null, .followed = followed };
        }
    }
    return .{ .path = if (isLuaName(path)) "/bin/lua" else sh };
}

/// 前後の空白・タブ・CR を落とす
fn trimBlanks(s: []const u8) []const u8 {
    var a: usize = 0;
    var b = s.len;
    while (a < b and (s[a] == ' ' or s[a] == '\t' or s[a] == '\r')) a += 1;
    while (b > a and (s[b - 1] == ' ' or s[b - 1] == '\t' or s[b - 1] == '\r')) b -= 1;
    return s[a..b];
}

/// [path]（絶対パス）を引数 [argv] で動かし、終わるまで待つ。WASM でないファイル（`NOEXEC`）は [interpreterFor] のプログラムに渡す。
/// 子は自分と同じプロセスグループに入るので、Ctrl+C・Ctrl+\ は自分にも子にも届く（`seq 3 | xargs sleep 9` も。#482・#1277）。
/// 子が終わったら（正常・異常・殺された）、起こす前の端末のモードに戻す（[saveTtyMode]。#1184）
pub fn run(path: []const u8, argv: []const []const u8, options: process.SpawnOptions) Error!process.ExitStatus {
    const saved = saveTtyMode();
    defer restoreTtyMode(saved);
    const child = process.spawn(path, argv, options) catch |e| blk: {
        if (e != error.NOEXEC) return e;
        var head: [SCRIPT_HEAD]u8 = undefined;
        const interp = interpreterFor(path, readHead(path, &head), "/bin/sh");
        if (interp.followed) return e;
        const rest = argv[@min(1, argv.len)..];
        // インタプリタ・（シバンの引数）・パスの後ろに、残りの引数を並べる
        const lead: usize = if (interp.arg == null) 2 else 3;
        if (lead + rest.len > process.MAX_SPAWN_ARGS) return error.TOOBIG;
        const list = &run_list;
        list[0] = basename(interp.path);
        if (interp.arg) |a| list[1] = a;
        list[lead - 1] = path;
        for (rest, 0..) |a, i| list[lead + i] = a;
        break :blk try process.spawn(interp.path, list[0 .. lead + rest.len], options);
    };
    defer child.release();
    return child.wait();
}

/// 標準入力・標準エラー・標準出力のうち、最初に TTY だったもの（なければ null）
fn ttyFd() ?io.Fd {
    for ([_]io.Fd{ io.STDIN, io.STDERR, io.STDOUT }) |fd| {
        if (tty.isTty(fd)) return fd;
    }
    return null;
}

/// 前面の子を起こす前の端末のモード（[saveTtyMode] で取り、子が終わったら [restoreTtyMode] で戻す。#1184、ADR 0798）
pub const SavedTty = struct { fd: io.Fd, mode: tty.Mode };

/// 子を起こす前に、端末のモードを覚える（標準入力・標準エラー・標準出力のどれも TTY でなければ null）。
/// 起こしてから覚えると、子がもう変えた後のモードを覚えかねないので、起こす前に呼ぶ
pub fn saveTtyMode() ?SavedTty {
    const fd = ttyFd() orelse return null;
    const mode = tty.getMode(fd) catch return null;
    return .{ .fd = fd, .mode = mode };
}

/// [saved] のモードに戻す（今のモードがもう同じなら何もしない。null なら何もしない）。
/// 子が raw にしたまま終わった・殺された・落ちたときの後始末。
/// カーネルは戻さない（ADR 0798。`set-mode` の意味を変えないため）ので、子を起こした側が戻す。
/// 戻してよいかは、ここでは調べない。端末を変えられるのは前景グループだけなので、後ろのジョブ（`&`）の中の sh・`cli.run` が
/// 戻そうとしても、カーネルが断る（#1277・#1278）
pub fn restoreTtyMode(saved: ?SavedTty) void {
    const s = saved orelse return;
    const now = tty.getMode(s.fd) catch return;
    if (@as(u8, @bitCast(now)) == @as(u8, @bitCast(s.mode))) return;
    tty.setMode(s.fd, s.mode) catch {};
}
