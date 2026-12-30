//! `diff [-u | -U 行数] ファイル1 ファイル2`: 2 つのファイルの行の違いを書く（#1192）。
//!
//! - 既定は通常の形（`3c3`・`5a6,7`・`9d8` と、`< ` で消えた行・`> ` で増えた行）
//! - `-u`: 統一形（`@@ -a,b +c,d @@`。前後 3 行の文脈。`-U 行数` で行数を変える）。`---`・`+++` の行に時刻はない
//! - ファイルの `-` は標準入力（片方だけ）。ディレクトリは比べない
//! - 終了コード: 同じなら 0、違えば 1、誤りは 2
//!
//! 行を 1 つの単位にして、先頭と末尾の同じ行を除いたあとを Myers の方法（O(ND)）で比べる。違いが [MAX_EDITS] を超えるときは、
//! 間を全部消して全部足したものとして書く（正しいが、最短ではない）。ファイルは 1 つ [DATA_SIZE] バイト・[MAX_LINES] 行まで。
//! 最後の行に改行がなければ `\ No newline at end of file` を添える（改行の有無が違えば、違う行として扱う）。
const kibi = @import("kibi");
const cli = kibi.cli;
const io = kibi.io;

const SYNOPSIS = "diff [-u | -U lines] file1 file2";

const DATA_SIZE = 256 * 1024;
const MAX_LINES = 8192;
/// Myers の方法で追う違い（消した行と足した行の数）の上限
const MAX_EDITS = 512;

const Line = struct {
    start: u32,
    len: u32,
    hash: u32,
    /// 改行で終わっていた（最後の行だけ false になりうる）
    newline: bool,
};

const File = struct {
    data: [DATA_SIZE]u8,
    lines: [MAX_LINES]Line,
    count: usize,
    /// 行ごとの印（Myers の結果。a は消す行、b は足す行）
    mark: [MAX_LINES]bool,

    fn text(self: *const File, i: usize) []const u8 {
        const l = self.lines[i];
        return self.data[l.start .. l.start + l.len];
    }
};

/// 変わった所（a の [ai] から [an] 行を、b の [bj] から [bn] 行に）
const Block = struct { ai: usize, an: usize, bj: usize, bn: usize };

var fa: File = undefined;
var fb: File = undefined;
var blocks: [MAX_LINES + 1]Block = undefined;
var block_count: usize = 0;
/// Myers の `V`（対角線 k の、いちばん先まで進んだ x）。添字は k + [V_OFFSET]
const V_OFFSET = MAX_EDITS + 1;
var v: [2 * MAX_EDITS + 3]i32 = undefined;
/// 各回（d）が終わったときの `V` の写し（d 回目は [-d, d] の 2d+1 個。d 回目の始まりは d * d）
var trace: [MAX_EDITS * MAX_EDITS]i32 = undefined;
var out_buf: [4096]u8 = undefined;
var out = cli.Writer{ .fd = io.STDOUT, .buf = &out_buf };

pub fn main() u8 {
    // 終了コード 1 は「違う」なので、書けなかったときも誤りの 2
    cli.write_error_status = 2;
    const argv = kibi.process.args() catch |e| {
        cli.warnErr(null, e);
        return 2;
    };
    var unified = false;
    var context: usize = 3;
    var opts = cli.Args.init(argv);
    while (opts.next()) |c| switch (c) {
        'u' => unified = true,
        'U' => {
            const val = opts.value() orelse return cli.usage("option requires an argument -- U", SYNOPSIS);
            const n = io.parseUnsigned(val) orelse return cli.usage("invalid number of context lines", SYNOPSIS);
            context = @intCast(@min(n, MAX_LINES));
            unified = true;
        },
        else => return cli.badOption(c, SYNOPSIS),
    };
    const files = opts.rest();
    if (files.len != 2) return cli.usage(if (files.len < 2) "missing operand" else "extra operand", SYNOPSIS);
    if (cli.eql(files[0], "-") and cli.eql(files[1], "-")) return cli.usage("only one of the files can be standard input", SYNOPSIS);
    if (!load(files[0], &fa)) return 2;
    if (!load(files[1], &fb)) return 2;

    compare();
    if (block_count == 0) return 0;
    if (unified) {
        writeUnified(files[0], files[1], context);
    } else {
        writeNormal();
    }
    out.flush();
    return if (out.failed) 2 else 1;
}

/// ファイルを読んで行に分ける。誤りは知らせて false
fn load(path: []const u8, f: *File) bool {
    const fd = cli.openInput(path) catch |e| {
        cli.warnErr(path, e);
        return false;
    };
    defer cli.closeInput(fd);
    f.count = 0;
    for (&f.mark) |*m| m.* = false;
    var len: usize = 0;
    while (true) {
        if (len == f.data.len) {
            // ちょうど満杯なら、続きがあるかを確かめる
            var probe: [1]u8 = undefined;
            const n = io.read(fd, &probe) catch |e| {
                cli.warnErr(path, e);
                return false;
            };
            if (n == 0) break;
            cli.warn(path, "file too large");
            return false;
        }
        const n = io.read(fd, f.data[len..]) catch |e| {
            cli.warnErr(path, e);
            return false;
        };
        if (n == 0) break;
        len += n;
    }
    var start: usize = 0;
    while (start < len) {
        var end = start;
        var h: u32 = 2166136261;
        while (end < len and f.data[end] != '\n') : (end += 1) h = (h ^ f.data[end]) *% 16777619;
        if (f.count == MAX_LINES) {
            cli.warn(path, "too many lines");
            return false;
        }
        const nl = end < len;
        f.lines[f.count] = .{ .start = @intCast(start), .len = @intCast(end - start), .hash = h, .newline = nl };
        f.count += 1;
        start = end + 1;
    }
    return true;
}

fn same(i: usize, j: usize) bool {
    const a = fa.lines[i];
    const b = fb.lines[j];
    return a.hash == b.hash and a.len == b.len and a.newline == b.newline and cli.eql(fa.text(i), fb.text(j));
}

/// 違う所を [blocks] に集める
fn compare() void {
    var head: usize = 0;
    while (head < fa.count and head < fb.count and same(head, head)) head += 1;
    var tail: usize = 0;
    while (tail < fa.count - head and tail < fb.count - head and same(fa.count - 1 - tail, fb.count - 1 - tail)) tail += 1;
    const na = fa.count - head - tail;
    const nb = fb.count - head - tail;
    // 片方が空なら、もう片方を全部。違いが多すぎるときも、間を全部入れ替える
    if (na == 0 or nb == 0 or !myers(head, na, head, nb)) markAll(head, na, head, nb);
    // 印から、変わった所の並びにする
    var i: usize = 0;
    var j: usize = 0;
    block_count = 0;
    while (i < fa.count or j < fb.count) {
        if (i < fa.count and !fa.mark[i] and j < fb.count and !fb.mark[j]) {
            i += 1;
            j += 1;
            continue;
        }
        const ai = i;
        const bj = j;
        while (i < fa.count and fa.mark[i]) i += 1;
        while (j < fb.count and fb.mark[j]) j += 1;
        blocks[block_count] = .{ .ai = ai, .an = i - ai, .bj = bj, .bn = j - bj };
        block_count += 1;
    }
}

fn markAll(a0: usize, na: usize, b0: usize, nb: usize) void {
    for (fa.mark[a0 .. a0 + na]) |*m| m.* = true;
    for (fb.mark[b0 .. b0 + nb]) |*m| m.* = true;
}

/// a の [a0] から [na] 行と、b の [b0] から [nb] 行を比べ、違う行に印を付ける。違いが [MAX_EDITS] を超えれば false
fn myers(a0: usize, na: usize, b0: usize, nb: usize) bool {
    const n: i32 = @intCast(na);
    const m: i32 = @intCast(nb);
    v[V_OFFSET + 1] = 0;
    var d: i32 = 0;
    var found: i32 = -1;
    search: while (d < MAX_EDITS) : (d += 1) {
        var k: i32 = -d;
        while (k <= d) : (k += 2) {
            var x: i32 = if (k == -d or (k != d and vAt(k - 1) < vAt(k + 1))) vAt(k + 1) else vAt(k - 1) + 1;
            var y: i32 = x - k;
            while (x < n and y < m and same(a0 + @as(usize, @intCast(x)), b0 + @as(usize, @intCast(y)))) {
                x += 1;
                y += 1;
            }
            v[@intCast(V_OFFSET + k)] = x;
            if (x >= n and y >= m) {
                found = d;
                break :search;
            }
        }
        // d 回目の `V` を写す（d + 1 回目に戻るときに使う）
        const base: usize = @intCast(d * d);
        var kk: i32 = -d;
        while (kk <= d) : (kk += 1) trace[base + @as(usize, @intCast(kk + d))] = vAt(kk);
    }
    if (found < 0) return false;

    // 終わりから戻って、消した行・足した行に印を付ける
    var x = n;
    var y = m;
    var back = found;
    while (back > 0) : (back -= 1) {
        const k = x - y;
        const base: usize = @intCast((back - 1) * (back - 1));
        const prev_k: i32 = if (k == -back or (k != back and tr(base, back - 1, k - 1) < tr(base, back - 1, k + 1))) k + 1 else k - 1;
        const prev_x = tr(base, back - 1, prev_k);
        const prev_y = prev_x - prev_k;
        if (prev_k == k + 1) {
            fb.mark[b0 + @as(usize, @intCast(prev_y))] = true; // 下へ: b の行を足した
        } else {
            fa.mark[a0 + @as(usize, @intCast(prev_x))] = true; // 右へ: a の行を消した
        }
        x = prev_x;
        y = prev_y;
    }
    return true;
}

fn vAt(k: i32) i32 {
    return v[@intCast(V_OFFSET + k)];
}

/// [round] 回目が終わったときの対角線 [k] の x（[base] はその回の写しの始まり）
fn tr(base: usize, round: i32, k: i32) i32 {
    return trace[base + @as(usize, @intCast(k + round))];
}

// ---- 通常の形 ----

fn writeNormal() void {
    for (blocks[0..block_count]) |b| {
        if (out.failed) return;
        if (b.bn == 0) {
            range(b.ai + 1, b.an);
            out.byte('d');
            out.uint(b.bj, 0);
        } else if (b.an == 0) {
            out.uint(b.ai, 0);
            out.byte('a');
            range(b.bj + 1, b.bn);
        } else {
            range(b.ai + 1, b.an);
            out.byte('c');
            range(b.bj + 1, b.bn);
        }
        out.byte('\n');
        for (0..b.an) |k| line("< ", &fa, b.ai + k);
        if (b.an > 0 and b.bn > 0) out.write("---\n");
        for (0..b.bn) |k| line("> ", &fb, b.bj + k);
    }
}

/// `開始` か `開始,終わり`
fn range(first: usize, count: usize) void {
    out.uint(first, 0);
    if (count > 1) {
        out.byte(',');
        out.uint(first + count - 1, 0);
    }
}

fn line(prefix: []const u8, f: *const File, i: usize) void {
    out.write(prefix);
    out.write(f.text(i));
    out.byte('\n');
    if (!f.lines[i].newline) out.write("\\ No newline at end of file\n");
}

// ---- 統一形 ----

fn writeUnified(name_a: []const u8, name_b: []const u8, context: usize) void {
    out.write("--- ");
    out.printable(name_a);
    out.write("\n+++ ");
    out.printable(name_b);
    out.byte('\n');
    var s: usize = 0;
    while (s < block_count and !out.failed) {
        // 文脈が重なる（間が文脈 2 つ分以下の）所は同じ塊にする
        var e = s + 1;
        while (e < block_count and blocks[e].ai - (blocks[e - 1].ai + blocks[e - 1].an) <= 2 * context) e += 1;
        hunk(s, e, context);
        s = e;
    }
}

fn hunk(s: usize, e: usize, context: usize) void {
    const first = blocks[s];
    const last = blocks[e - 1];
    const a_start = first.ai -| context;
    const a_end = @min(fa.count, last.ai + last.an + context);
    const b_start = first.bj - (first.ai - a_start);
    const b_end = last.bj + last.bn + (a_end - (last.ai + last.an));
    out.write("@@ -");
    unifiedRange(a_start, a_end - a_start);
    out.write(" +");
    unifiedRange(b_start, b_end - b_start);
    out.write(" @@\n");
    var pos = a_start;
    for (blocks[s..e]) |b| {
        while (pos < b.ai) : (pos += 1) line(" ", &fa, pos);
        for (0..b.an) |k| line("-", &fa, b.ai + k);
        for (0..b.bn) |k| line("+", &fb, b.bj + k);
        pos = b.ai + b.an;
    }
    while (pos < a_end) : (pos += 1) line(" ", &fa, pos);
}

/// 統一形の範囲（`開始,行数`。1 行なら `開始` だけ。0 行は直前の行の番号）
fn unifiedRange(start0: usize, count: usize) void {
    if (count == 0) {
        out.uint(start0, 0);
        out.write(",0");
        return;
    }
    out.uint(start0 + 1, 0);
    if (count != 1) {
        out.byte(',');
        out.uint(count, 0);
    }
}
