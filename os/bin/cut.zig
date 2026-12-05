//! `cut -c 範囲 | -f 範囲 [-d 区切り] [-s] [ファイル...]`: 行から、文字の位置か欄の番号で指した部分を書く（#1192）。
//!
//! - `-c 範囲`: 行の文字（UTF-8。不正なバイトは 1 バイトを 1 文字として数える）の位置で選ぶ
//! - `-f 範囲`: 区切りで分けた欄の番号で選ぶ。区切りのない行は、そのまま書く（`-s` なら書かない）
//! - `-d 区切り`: `-f` の区切り（1 文字。UTF-8 でもよい。既定は TAB）
//! - `-s`: `-f` で区切りのない行を書かない
//! - 範囲は `N`・`N-M`・`N-`・`-M` を `,` でつないだもの（1 から数える）。書く順は入力の順で、重なっても 1 回だけ書く。
//!   `-c`・`-f` は合わせて 1 回だけ（2 回目は誤り）
//! - ファイルの `-` は標準入力で、なければ標準入力を読む。1 行は [LINE_MAX] バイトまで（長い行は切って別の行として扱う）
const kibi = @import("kibi");
const cli = kibi.cli;
const io = kibi.io;
const text = kibi.text;

const SYNOPSIS = "cut -c list | -f list [-d delim] [-s] [file...]";

const LINE_MAX = 64 * 1024;
/// 範囲の数の上限
const MAX_RANGES = 32;
/// 範囲の終わりの「どこまでも」
const OPEN: usize = ~@as(usize, 0);

const Range = struct { lo: usize, hi: usize };

var read_buf: [LINE_MAX]u8 = undefined;
var out_buf: [4096]u8 = undefined;
var ranges: [MAX_RANGES]Range = undefined;
var range_count: usize = 0;
var delim_buf: [4]u8 = .{ '\t', 0, 0, 0 };
var delim: []const u8 = delim_buf[0..1];

const Mode = enum { none, chars, fields };

pub fn main() u8 {
    const argv = kibi.process.args() catch |e| {
        cli.warnErr(null, e);
        return 1;
    };
    var mode: Mode = .none;
    var have_delim = false;
    var only_delimited = false;
    var opts = cli.Args.init(argv);
    while (opts.next()) |c| switch (c) {
        'c', 'f' => {
            const want: Mode = if (c == 'c') .chars else .fields;
            if (mode != .none and mode != want) return cli.usage("only one type of list may be specified", SYNOPSIS);
            // 同じ種類でも 2 回は誤り（黙って最後の 1 つだけが効くのを避ける。`-f 1,3` のように 1 つにまとめる）
            if (mode != .none) return cli.usage("only one list may be specified", SYNOPSIS);
            mode = want;
            var msg = "option requires an argument -- ?".*;
            msg[msg.len - 1] = c;
            const v = opts.value() orelse return cli.usage(&msg, SYNOPSIS);
            if (parseList(v)) |m| return cli.usage(m, SYNOPSIS);
        },
        'd' => {
            const v = opts.value() orelse return cli.usage("option requires an argument -- d", SYNOPSIS);
            // 1 文字（`decode` は先頭の 1 文字を読むので、長さも合わせて確かめる）
            if (v.len == 0 or v.len != text.sequenceLength(v[0]) or text.decode(v) == null) {
                return cli.usage("the delimiter must be a single character", SYNOPSIS);
            }
            @memcpy(delim_buf[0..v.len], v);
            delim = delim_buf[0..v.len];
            have_delim = true;
        },
        's' => only_delimited = true,
        else => return cli.badOption(c, SYNOPSIS),
    };
    if (mode == .none) return cli.usage("you must specify a list of characters or fields", SYNOPSIS);
    if (mode == .chars and (have_delim or only_delimited)) {
        return cli.usage("an input delimiter may be specified only when operating on fields", SYNOPSIS);
    }
    const files = opts.rest();
    const names: []const []const u8 = if (files.len == 0) &.{"-"} else files;
    var status: u8 = 0;
    for (names) |f| {
        const fd = cli.openInput(f) catch |e| {
            cli.warnErr(f, e);
            status = 1;
            continue;
        };
        defer cli.closeInput(fd);
        if (!cutFile(fd, f, mode, only_delimited)) status = 1;
        if (cli.stdout.failed) break;
    }
    cli.stdout.flush();
    return if (cli.stdout.failed) 1 else status;
}

/// 範囲の並び（`1,3-5,7-`）を読んで [ranges] に入れる。誤りなら知らせの文
fn parseList(v: []const u8) ?[]const u8 {
    range_count = 0;
    var rest = v;
    while (true) {
        var end: usize = 0;
        while (end < rest.len and rest[end] != ',') end += 1;
        if (parseRange(rest[0..end])) |m| return m;
        if (end == rest.len) return null;
        rest = rest[end + 1 ..];
    }
}

fn parseRange(s: []const u8) ?[]const u8 {
    if (s.len == 0) return "invalid list: empty range";
    var dash: ?usize = null;
    for (s, 0..) |c, i| {
        if (c == '-') {
            dash = i;
            break;
        }
    }
    var lo: usize = 1;
    var hi: usize = OPEN;
    if (dash) |d| {
        if (d > 0) lo = number(s[0..d]) orelse return "invalid list";
        if (d + 1 < s.len) hi = number(s[d + 1 ..]) orelse return "invalid list";
        if (d == 0 and d + 1 == s.len) return "invalid list";
    } else {
        lo = number(s) orelse return "invalid list";
        hi = lo;
    }
    if (lo == 0 or hi == 0) return "fields and positions are numbered from 1";
    if (lo > hi) return "invalid decreasing range";
    if (range_count == MAX_RANGES) return "too many ranges";
    ranges[range_count] = .{ .lo = lo, .hi = hi };
    range_count += 1;
    return null;
}

fn number(s: []const u8) ?usize {
    const n = io.parseUnsigned(s) orelse return null;
    if (n >= OPEN / 2) return null;
    return @intCast(n);
}

/// 1 から数えた [pos] が、どれかの範囲に入っているか
fn selected(pos: usize) bool {
    for (ranges[0..range_count]) |r| {
        if (pos >= r.lo and pos <= r.hi) return true;
    }
    return false;
}

fn cutFile(fd: io.Fd, name: []const u8, mode: Mode, only_delimited: bool) bool {
    var reader = cli.LineReader.init(fd, &read_buf);
    while (true) {
        const line = reader.next() catch |e| {
            cli.warnErr(name, e);
            return false;
        } orelse return true;
        switch (mode) {
            .chars => cutChars(line.text),
            .fields => if (!cutFields(line.text, only_delimited)) continue,
            .none => unreachable,
        }
        cli.stdout.byte('\n');
        if (cli.stdout.failed) return true;
    }
}

fn cutChars(line: []const u8) void {
    var i: usize = 0;
    var pos: usize = 1;
    while (i < line.len) : (pos += 1) {
        var n: usize = text.sequenceLength(line[i]);
        if (n == 0 or i + n > line.len or text.decode(line[i .. i + n]) == null) n = 1;
        if (selected(pos)) cli.stdout.write(line[i .. i + n]);
        i += n;
    }
}

/// 欄を選んで書く。書かないとき（`-s` で区切りがない行）は false
fn cutFields(line: []const u8, only_delimited: bool) bool {
    if (find(line, 0) == line.len) {
        if (only_delimited) return false;
        cli.stdout.write(line);
        return true;
    }
    var start: usize = 0;
    var field: usize = 1;
    var first = true;
    while (true) : (field += 1) {
        const end = find(line, start);
        if (selected(field)) {
            if (!first) cli.stdout.write(delim);
            cli.stdout.write(line[start..end]);
            first = false;
        }
        if (end == line.len) return true;
        start = end + delim.len;
    }
}

/// [from] 以降で最初の区切りの位置（なければ行の長さ）
fn find(line: []const u8, from: usize) usize {
    var i = from;
    while (i + delim.len <= line.len) : (i += 1) {
        if (cli.startsWith(line[i..], delim)) return i;
    }
    return line.len;
}
