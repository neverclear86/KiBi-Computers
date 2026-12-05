//! `tr [-s] 集合1 集合2` / `tr -d [-s] 集合1 [集合2]` / `tr -s 集合1`: 標準入力の文字を置き換える・消す・まとめる（#1192）。
//!
//! 文字は UTF-8。不正なバイト（0x80 以上）は、1 バイトで 1 つの文字として扱う（符号位置とは別物で、`\200`〜`\377` と書いた
//! 集合にだけ入る。集合に入らなければ、そのまま通す）。`\303\277` は、`ÿ`（U+00FF）ではなく 2 つのバイトになる。
//!
//! - 置き換え: 集合1 の `n` 番目の文字を、集合2 の `n` 番目にする（集合2 が短ければ、最後の文字で埋める）。同じ文字が集合1 に
//!   2 回あれば、先のものが勝つ
//! - `-d`: 集合1 の文字を消す
//! - `-s`: 続けて同じ文字が来たら 1 つにまとめる。まとめる文字は、置き換えるなら集合2、なければ集合1
//!   （`-d` と一緒に使うときは、消したあとの集合2）
//!
//! 集合の書き方: 文字そのもの、`a-z`（範囲）、`[:lower:]`・`[:upper:]`・`[:alpha:]`・`[:digit:]`・`[:alnum:]`・`[:xdigit:]`・
//! `[:space:]`・`[:blank:]`・`[:punct:]`（ASCII だけ）、`\n \t \r \a \b \f \v \\`、`\` に続く 8 進数（1〜3 桁。バイトの値で、
//! `\200` 以上は生のバイト）。`-` は、先頭・末尾なら文字そのもの。範囲の終わりが生のバイトなら、始まりは ASCII か生のバイト
//! （`\000-\377`）。集合は範囲 [MAX_RANGES] 個まで。
const kibi = @import("kibi");
const cli = kibi.cli;
const io = kibi.io;
const text = kibi.text;

const SYNOPSIS = "tr [-ds] set1 [set2]";

const MAX_RANGES = 64;

const Range = struct { lo: u21, hi: u21 };

/// 生のバイト（UTF-8 として読めない 0x80 以上のバイト、または `\200`〜`\377`）を表す「文字」は、`RAW_BASE + バイト`
/// （符号位置の上限 U+10FFFF より上なので、本物の文字とは重ならない）
const RAW_BASE: u21 = 0x110000;

/// 範囲の並びで表した文字の集合（並びの番号は、範囲を前から順に数える）
const Set = struct {
    ranges: [MAX_RANGES]Range = undefined,
    count: usize = 0,
    /// 文字の総数（番号の上限 + 1）
    total: u32 = 0,

    fn add(self: *Set, lo: u21, hi: u21) bool {
        if (self.count == MAX_RANGES) return false;
        self.ranges[self.count] = .{ .lo = lo, .hi = hi };
        self.count += 1;
        self.total += @as(u32, hi) - lo + 1;
        return true;
    }

    fn contains(self: *const Set, cp: u21) bool {
        return self.indexOf(cp) != null;
    }

    /// [cp] の最初の番号
    fn indexOf(self: *const Set, cp: u21) ?u32 {
        var base: u32 = 0;
        for (self.ranges[0..self.count]) |r| {
            if (cp >= r.lo and cp <= r.hi) return base + (cp - r.lo);
            base += @as(u32, r.hi) - r.lo + 1;
        }
        return null;
    }

    /// 番号 [index] の文字。多すぎれば最後の文字
    fn at(self: *const Set, index: u32) u21 {
        var left = index;
        for (self.ranges[0..self.count]) |r| {
            const len = @as(u32, r.hi) - r.lo + 1;
            if (left < len) return r.lo + @as(u21, @intCast(left));
            left -= len;
        }
        return self.ranges[self.count - 1].hi;
    }
};

var set1: Set = .{};
var set2: Set = .{};
var read_buf: [8192]u8 = undefined;
var out_buf: [4096]u8 = undefined;

var delete = false;
var squeeze = false;
var translate = false;
/// まとめる文字の集合（`set1` か `set2`）
var squeeze_set: *const Set = &set1;

pub fn main() u8 {
    const argv = kibi.process.args() catch |e| {
        cli.warnErr(null, e);
        return 1;
    };
    var opts = cli.Args.init(argv);
    while (opts.next()) |c| switch (c) {
        'd' => delete = true,
        's' => squeeze = true,
        else => return cli.badOption(c, SYNOPSIS),
    };
    const args = opts.rest();
    if (args.len == 0) return cli.usage("missing operand", SYNOPSIS);
    // 集合が 1 つで足りるのは、`-d` だけか `-s` だけのとき
    const want: usize = if (delete != squeeze) 1 else 2;
    if (args.len > 2) return cli.usage("extra operand", SYNOPSIS);
    if (args.len < want) return cli.usage("missing operand after the first set", SYNOPSIS);
    if (delete and !squeeze and args.len == 2) return cli.usage("extra operand (only one set is used with -d)", SYNOPSIS);
    if (!parseSet(args[0], &set1)) return 2;
    if (args.len == 2) {
        if (!parseSet(args[1], &set2)) return 2;
        if (set2.count == 0 and !delete) {
            cli.warn(null, "when not deleting, set2 must not be empty");
            return 2;
        }
        translate = !delete;
        squeeze_set = &set2;
    }
    if (set2.count == 0) squeeze_set = &set1;

    var w = cli.Writer{ .fd = io.STDOUT, .buf = &out_buf };
    const ok = run(&w);
    w.flush();
    return if (ok and !w.failed) 0 else 1;
}

/// 標準入力を読んで書く
fn run(w: *cli.Writer) bool {
    var have: usize = 0;
    var last: ?u21 = null;
    while (true) {
        const n = io.read(io.STDIN, read_buf[have..]) catch |e| {
            cli.warnErr(null, e);
            return false;
        };
        const eof = n == 0;
        const total = have + n;
        var i: usize = 0;
        while (i < total) {
            const len = text.sequenceLength(read_buf[i]);
            if (len > 1 and i + len > total and !eof) break; // 文字の途中で切れた。続きを読んでから
            const cp: ?u21 = if (len > 0 and i + len <= total) text.decode(read_buf[i .. i + len]) else null;
            if (cp) |c| {
                emit(w, c, read_buf[i .. i + len], &last);
                i += len;
            } else {
                // 不正なバイトは、生のバイトという 1 文字
                emit(w, RAW_BASE + read_buf[i], read_buf[i .. i + 1], &last);
                i += 1;
            }
            if (w.failed) return true;
        }
        have = total - i;
        for (0..have) |k| read_buf[k] = read_buf[i + k];
        if (eof) return true;
    }
}

fn emit(w: *cli.Writer, cp: u21, original: []const u8, last: *?u21) void {
    if (delete and set1.contains(cp)) return;
    var out = cp;
    if (translate) {
        if (set1.indexOf(cp)) |idx| out = set2.at(idx);
    }
    if (squeeze and squeeze_set.contains(out)) {
        if (last.* == out) return;
        last.* = out;
    } else {
        last.* = null;
    }
    if (out == cp) {
        w.write(original);
    } else if (out >= RAW_BASE) {
        w.byte(@intCast(out - RAW_BASE));
    } else {
        var buf: [4]u8 = undefined;
        w.write(buf[0..encode(&buf, out)]);
    }
}

/// [cp] を UTF-8 にして [buf] に書く。バイト数
fn encode(buf: *[4]u8, cp: u21) usize {
    if (cp < 0x80) {
        buf[0] = @intCast(cp);
        return 1;
    }
    if (cp < 0x800) {
        buf[0] = @intCast(0xc0 | (cp >> 6));
        buf[1] = @intCast(0x80 | (cp & 0x3f));
        return 2;
    }
    if (cp < 0x10000) {
        buf[0] = @intCast(0xe0 | (cp >> 12));
        buf[1] = @intCast(0x80 | ((cp >> 6) & 0x3f));
        buf[2] = @intCast(0x80 | (cp & 0x3f));
        return 3;
    }
    buf[0] = @intCast(0xf0 | (cp >> 18));
    buf[1] = @intCast(0x80 | ((cp >> 12) & 0x3f));
    buf[2] = @intCast(0x80 | ((cp >> 6) & 0x3f));
    buf[3] = @intCast(0x80 | (cp & 0x3f));
    return 4;
}

// ---- 集合の書き方 ----

const Class = struct { name: []const u8, ranges: []const Range };

const classes = [_]Class{
    .{ .name = "lower", .ranges = &.{.{ .lo = 'a', .hi = 'z' }} },
    .{ .name = "upper", .ranges = &.{.{ .lo = 'A', .hi = 'Z' }} },
    .{ .name = "alpha", .ranges = &.{ .{ .lo = 'A', .hi = 'Z' }, .{ .lo = 'a', .hi = 'z' } } },
    .{ .name = "digit", .ranges = &.{.{ .lo = '0', .hi = '9' }} },
    .{ .name = "alnum", .ranges = &.{ .{ .lo = '0', .hi = '9' }, .{ .lo = 'A', .hi = 'Z' }, .{ .lo = 'a', .hi = 'z' } } },
    .{ .name = "xdigit", .ranges = &.{ .{ .lo = '0', .hi = '9' }, .{ .lo = 'A', .hi = 'F' }, .{ .lo = 'a', .hi = 'f' } } },
    .{ .name = "space", .ranges = &.{ .{ .lo = 9, .hi = 13 }, .{ .lo = ' ', .hi = ' ' } } },
    .{ .name = "blank", .ranges = &.{ .{ .lo = 9, .hi = 9 }, .{ .lo = ' ', .hi = ' ' } } },
    .{ .name = "punct", .ranges = &.{ .{ .lo = '!', .hi = '/' }, .{ .lo = ':', .hi = '@' }, .{ .lo = '[', .hi = '`' }, .{ .lo = '{', .hi = '~' } } },
};

/// 集合の書き方を読んで [set] に入れる。誤りは知らせて false
fn parseSet(s: []const u8, set: *Set) bool {
    var i: usize = 0;
    while (i < s.len) {
        if (cli.startsWith(s[i..], "[:")) {
            var j = i + 2;
            while (j + 1 < s.len and !(s[j] == ':' and s[j + 1] == ']')) j += 1;
            if (j + 1 < s.len) {
                const name = s[i + 2 .. j];
                const cls = for (classes) |c| {
                    if (cli.eql(c.name, name)) break c;
                } else return fail("invalid character class", s);
                for (cls.ranges) |r| if (!set.add(r.lo, r.hi)) return fail("set is too long", s);
                i = j + 2;
                continue;
            }
        }
        const lo = readChar(s, &i) orelse return fail("invalid character", s);
        if (i + 1 < s.len and s[i] == '-') {
            i += 1;
            const hi = readChar(s, &i) orelse return fail("invalid character", s);
            if (lo > hi) return fail("range-endpoints are in reverse order", s);
            if (hi >= RAW_BASE and lo < RAW_BASE) {
                // `\000-\377` のように、ASCII から生のバイトまで。バイトの値の範囲として読む
                if (lo >= 0x80) return fail("range-endpoints are of different kinds", s);
                if (!set.add(lo, 0x7f) or !set.add(RAW_BASE + 0x80, hi)) return fail("set is too long", s);
            } else if (!set.add(lo, hi)) {
                return fail("set is too long", s);
            }
        } else if (!set.add(lo, lo)) {
            return fail("set is too long", s);
        }
    }
    return true;
}

fn fail(message: []const u8, subject: []const u8) bool {
    cli.warn(subject, message);
    return false;
}

/// [s] の [i] から 1 文字（`\` の書き方を含む）を読み、[i] を進める。読めなければ null
fn readChar(s: []const u8, i: *usize) ?u21 {
    const c = s[i.*];
    if (c == '\\' and i.* + 1 < s.len) {
        const e = s[i.* + 1];
        if (e >= '0' and e <= '7') {
            var v: u21 = 0;
            var k = i.* + 1;
            while (k < s.len and k < i.* + 4 and s[k] >= '0' and s[k] <= '7') : (k += 1) v = v * 8 + (s[k] - '0');
            if (v > 0xff) return null;
            i.* = k;
            return if (v >= 0x80) RAW_BASE + v else v; // 0x80 以上は、符号位置ではなく生のバイト
        }
        if (e < 0x80) {
            i.* += 2;
            return switch (e) {
                'a' => 7,
                'b' => 8,
                'f' => 12,
                'n' => 10,
                'r' => 13,
                't' => 9,
                'v' => 11,
                else => e, // `\\`・`\-` など。`\` の次の ASCII をそのまま
            };
        }
        i.* += 1; // `\` の次が UTF-8 の文字なら、その文字をそのまま
    }
    const n = text.sequenceLength(s[i.*]);
    if (n == 0 or i.* + n > s.len) return null;
    const cp = text.decode(s[i.* .. i.* + n]) orelse return null;
    i.* += n;
    return cp;
}
