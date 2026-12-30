//! `tail [-f] [-n [+]行数 | -行数] [ファイル...]`: 最後の行（既定 10 行）を書く。`+N` なら N 行目から最後まで。
//!
//! 普通のファイルは後ろから読む。パイプなど位置を動かせない入力は、最後の [KEEP] バイトだけを覚えて読み通す
//! （それより長い最後の行々は、覚えた分だけを書く）。
//!
//! `-f`（#1193）: 最後の行を書いたあと、普通のファイルに書き足されるのを待って、足された分を書き続ける（Ctrl+C か、書き先が閉じるまで）。
//! ファイルの変更を知らせる口はないので、[FOLLOW_NS] ごとに時計で起きて、読み足す（待つ間は `poll_oneoff` の時計の待ち。
//! 燃料も tick も使わない。原則 G1）。書き足されていなければ、起きて 1 回読むだけ。ファイルが短くなったら（切り詰め）、先頭から読み直す。
//! 続けるのは普通のファイル（標準入力に付け替えたものを含む）だけで、パイプ・TTY は終わりまで読んで終わる。
//! 続けるファイルは [MAX_FOLLOW] 個まで。2 つ以上なら、出す先が変わるときに `==> 名前 <==` を書く
const kibi = @import("kibi");
const cli = kibi.cli;
const io = kibi.io;
const fs = kibi.fs;

const SYNOPSIS = "tail [-f] [-n [+]lines] [file...]";

/// `-f` が待つ間隔（ナノ秒）。書き足しを知らせる口がないので、時計で起きて読み足す
const FOLLOW_NS: u64 = 1_000_000_000;
/// `-f` で続けるファイルの数の上限
const MAX_FOLLOW = 16;

/// 位置を動かせない入力で覚えるバイト数
const KEEP = 64 * 1024;

var buf: [8192]u8 = undefined;
var keep: [KEEP]u8 = undefined;

const Mode = union(enum) {
    /// 最後の n 行
    last: u64,
    /// n 行目から
    from: u64,
};

pub fn main() u8 {
    const argv = kibi.process.args() catch |e| {
        cli.warnErr(null, e);
        return 1;
    };
    var mode: Mode = .{ .last = 10 };
    var follow = false;
    var opts = cli.Args.init(argv);
    if (argv.len > 1 and argv[1].len > 1 and argv[1][0] == '-') {
        if (io.parseUnsigned(argv[1][1..])) |n| {
            mode = .{ .last = n };
            opts.i = 2;
        }
    }
    while (opts.next()) |c| switch (c) {
        'f' => follow = true,
        'n' => {
            const v = opts.value() orelse return cli.usage("option requires an argument -- n", SYNOPSIS);
            mode = parseCount(v) orelse return cli.usage("invalid number of lines", SYNOPSIS);
        },
        else => return cli.badOption(c, SYNOPSIS),
    };
    const files = opts.rest();
    const names: []const []const u8 = if (files.len == 0) &.{"-"} else files;
    if (follow and names.len > MAX_FOLLOW) return cli.usage("too many files to follow", SYNOPSIS);
    var status: u8 = 0;
    var shown: usize = 0;
    var nfollow: usize = 0;
    var last_shown: usize = 0;
    for (names, 0..) |f, idx| {
        // 開いてから見出しを書く（開けなければ見出しなしでエラーだけ）
        const fd = cli.openInput(f) catch |e| {
            cli.warnErr(f, e);
            status = 1;
            continue;
        };
        if (names.len > 1) header(f, shown > 0);
        shown += 1;
        last_shown = idx;
        tail(fd, mode) catch |e| {
            cli.warnErr(f, e);
            status = 1;
            cli.closeInput(fd);
            continue;
        };
        // 続けるのは、書き足せる普通のファイルだけ（fd は続ける間、開けたままにする）
        if (follow and isRegular(fd)) {
            followed[nfollow] = .{ .fd = fd, .name = f, .index = idx };
            nfollow += 1;
        } else {
            cli.closeInput(fd);
        }
    }
    if (nfollow > 0) return followLoop(followed[0..nfollow], names.len > 1, last_shown, status);
    return status;
}

/// `==> 名前 <==`（[blank_before] なら前に空行）
fn header(name: []const u8, blank_before: bool) void {
    if (blank_before) _ = cli.put("\n");
    _ = cli.put("==> ");
    _ = cli.put(if (cli.eql(name, "-")) "standard input" else name);
    _ = cli.put(" <==\n");
}

fn isRegular(fd: io.Fd) bool {
    const st = fs.fstat(fd) catch return false;
    return st.kind == .file;
}

/// `-f` で続けているファイル
const Followed = struct {
    fd: io.Fd,
    name: []const u8,
    /// 引数の中の位置（見出しを書く先が変わったかを見る）
    index: usize,
    /// 読めなくなったら false（続けない）
    active: bool = true,
};

var followed: [MAX_FOLLOW]Followed = undefined;

/// 続けているファイルを読み足して書き続ける。時計で待つのは、どのファイルにも書き足しがなかった回だけ。
/// 続けるファイルがなくなる（読めなくなる）と、その時点の終了コードで戻る。書き先が閉じたら [write] が 1 で終わる
fn followLoop(list: []Followed, multi: bool, first_last: usize, initial_status: u8) u8 {
    var status = initial_status;
    var last_shown = first_last;
    while (true) {
        var any = false;
        var live: usize = 0;
        for (list) |*f| {
            if (!f.active) continue;
            live += 1;
            // 短くなっていたら（切り詰め）、先頭から読み直す
            if (fs.fstat(f.fd)) |st| {
                const pos = io.seek(f.fd, 0, .cur) catch st.size;
                if (st.size < pos) {
                    _ = io.seek(f.fd, 0, .set) catch {};
                    cli.warn(f.name, "file truncated");
                }
            } else |_| {}
            while (true) {
                const got = io.read(f.fd, &buf) catch |e| {
                    cli.warnErr(f.name, e);
                    status = 1;
                    f.active = false;
                    break;
                };
                if (got == 0) break;
                if (multi and last_shown != f.index) {
                    header(f.name, true);
                    last_shown = f.index;
                }
                write(buf[0..got]);
                any = true;
            }
        }
        if (live == 0) return status;
        if (!any) kibi.time.sleep(FOLLOW_NS) catch {};
    }
}

fn parseCount(v: []const u8) ?Mode {
    if (v.len > 0 and v[0] == '+') return .{ .from = io.parseUnsigned(v[1..]) orelse return null };
    if (v.len > 0 and v[0] == '-') return .{ .last = io.parseUnsigned(v[1..]) orelse return null };
    return .{ .last = io.parseUnsigned(v) orelse return null };
}

fn tail(fd: io.Fd, mode: Mode) kibi.Error!void {
    switch (mode) {
        .from => |n| try fromLine(fd, n),
        .last => |n| {
            const st = fs.fstat(fd) catch null;
            if (st != null and st.?.kind == .file) {
                seekable(fd, st.?.size, n) catch |e| {
                    if (e != error.SPIPE) return e;
                    try lastLinesStream(fd, n);
                };
                return;
            }
            try lastLinesStream(fd, n);
        },
    }
}

/// [n] 行目（1 から）から最後まで写す
fn fromLine(fd: io.Fd, n: u64) kibi.Error!void {
    var skip = if (n > 0) n - 1 else 0;
    while (true) {
        const got = try io.read(fd, &buf);
        if (got == 0) return;
        var start: usize = 0;
        while (skip > 0 and start < got) : (start += 1) {
            if (buf[start] == '\n') skip -= 1;
        }
        write(buf[start..got]);
    }
}

/// 普通のファイル（大きさ [size]）の最後の [n] 行を、後ろから読んで書く
fn seekable(fd: io.Fd, size: u64, n: u64) kibi.Error!void {
    var start: u64 = 0;
    if (n == 0) start = size else if (size > 1) {
        // 最後のバイトを除いた中の改行を、後ろから n 個数える
        var pos: u64 = size - 1;
        var found: u64 = 0;
        scan: while (pos > 0) {
            const chunk: usize = @intCast(@min(pos, buf.len));
            pos -= chunk;
            _ = try io.seek(fd, @intCast(pos), .set);
            const got = try io.readAll(fd, buf[0..chunk]);
            var k = got;
            while (k > 0) {
                k -= 1;
                if (buf[k] == '\n') {
                    found += 1;
                    if (found == n) {
                        start = pos + k + 1;
                        break :scan;
                    }
                }
            }
        }
    }
    _ = try io.seek(fd, @intCast(start), .set);
    while (true) {
        const got = try io.read(fd, &buf);
        if (got == 0) return;
        write(buf[0..got]);
    }
}

/// 位置を動かせない入力の最後の [n] 行（最後の [KEEP] バイトの中から）
fn lastLinesStream(fd: io.Fd, n: u64) kibi.Error!void {
    var len: usize = 0;
    while (true) {
        if (len == keep.len) {
            // 前半を捨てる
            const half = keep.len / 2;
            var i: usize = 0;
            while (i < keep.len - half) : (i += 1) keep[i] = keep[half + i];
            len = keep.len - half;
        }
        const got = try io.read(fd, keep[len..]);
        if (got == 0) break;
        len += got;
    }
    var start: usize = if (n == 0) len else 0;
    if (n > 0 and len > 1) {
        var found: u64 = 0;
        var k = len - 1;
        while (k > 0) {
            k -= 1;
            if (keep[k] == '\n') {
                found += 1;
                if (found == n) {
                    start = k + 1;
                    break;
                }
            }
        }
    }
    write(keep[start..len]);
}

/// 標準出力に書く。書き先が閉じていたら、知らせずに 1 で終わる
fn write(bytes: []const u8) void {
    if (!cli.put(bytes)) kibi.process.exit(1);
}
