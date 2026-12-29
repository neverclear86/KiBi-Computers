//! シェル `/bin/sh`（#101）を確かめるための外のプログラム（core のテスト `ShellTest` が置く）。
//! 名前（argv[0] の最後の部分）で振る舞いを変える。基本コマンド（#103）がまだないので、その代わり:
//!
//! - `cat [ファイル...]`: ファイル（なければ標準入力）を標準出力に写す
//! - `args 引数...`: 引数を `<...>` で囲んで 1 行に書く
//! - `envget 名前...`: 環境変数を `名前=値`（なければ `名前 unset`）で書く
//! - `exitwith n`: 終了コード n で終わる
//! - `errout 文字列`: 標準エラー出力に書く
//! - `hang`: 標準入力を読まずに、止められるまで待つ
//! - `nap`: 標準入力を読まずに少し待ち、`napped` と書いて終わる（前景の子が自分で終わるのを確かめる）
//! - `rawdie`: 端末を raw（改行を CR LF にしないモード）にして、自分に KILL を送って終わる（#1196）
//! - `rawexit`: 端末を raw にして、普通（0）に終わる（#1184）
//! - `noecho`: 端末のエコーだけを切って（ほかは cooked）、普通（0）に終わる（#1278）
//! - `noechodie`: `noecho` の後、自分に KILL を送って終わる（#1278）
//! - `ttymode`: 端末のモードを `mode=1f` の形で書く（#1184）
//! - `fgraw`: 自分のグループを作って端末の前景にし、raw にして、止められるまで待つ。前景がほかのグループにいるときの試し（#1184・#1277）
const kibi = @import("kibi");
const io = kibi.io;
const process = kibi.process;

pub fn main() u8 {
    const argv = process.args() catch return 100;
    if (argv.len == 0) return 101;
    const name = basename(argv[0]);
    const rest = argv[1..];
    if (eql(name, "cat")) return cat(rest);
    if (eql(name, "args")) {
        for (rest, 0..) |a, i| {
            if (i > 0) io.out(" ");
            io.out("<");
            io.out(a);
            io.out(">");
        }
        io.out("\n");
        return 0;
    }
    if (eql(name, "envget")) {
        for (rest) |n| {
            io.out(n);
            if (process.getenv(n)) |v| {
                io.out("=");
                io.out(v);
            } else io.out(" unset");
            io.out("\n");
        }
        return 0;
    }
    if (eql(name, "exitwith")) {
        if (rest.len == 0) return 0;
        return @intCast((io.parseUnsigned(rest[0]) orelse 0) & 0xff);
    }
    if (eql(name, "errout")) {
        for (rest, 0..) |a, i| {
            if (i > 0) io.err(" ");
            io.err(a);
        }
        io.err("\n");
        return 0;
    }
    if (eql(name, "hang")) {
        while (true) kibi.time.sleep(60 * 1_000_000_000) catch return 103;
    }
    if (eql(name, "nap")) {
        kibi.time.sleep(100 * 1_000_000) catch return 103;
        io.out("napped\n");
        return 0;
    }
    if (eql(name, "ttymode")) {
        // 端末のモードを 16 進で書く（cooked は 1f、raw は 00。#1184）
        const m = kibi.tty.getMode(term()) catch return 107;
        const b: u8 = @bitCast(m);
        const hex = "0123456789abcdef";
        io.out("mode=");
        io.out(&[_]u8{ hex[b >> 4], hex[b & 15] });
        io.out("\n");
        return 0;
    }
    if (eql(name, "rawexit")) {
        kibi.tty.setMode(term(), kibi.tty.Mode.raw) catch return 104;
        return 0;
    }
    if (eql(name, "noecho") or eql(name, "noechodie")) {
        var mode = kibi.tty.Mode.cooked;
        mode.echo = false;
        kibi.tty.setMode(term(), mode) catch return 104;
        if (eql(name, "noecho")) return 0;
        process.killPid(process.selfPid(), .kill) catch return 105;
        return 106;
    }
    if (eql(name, "fgraw")) {
        // 前景のプログラム（nano）が設定したモードの代わり
        kibi.tty.setForeground(term(), process.newGroup()) catch return 108;
        kibi.tty.setMode(term(), kibi.tty.Mode.raw) catch return 104;
        while (true) kibi.time.sleep(60 * 1_000_000_000) catch return 103;
    }
    if (eql(name, "rawdie")) {
        kibi.tty.setMode(term(), kibi.tty.Mode.raw) catch return 104;
        process.killPid(process.selfPid(), .kill) catch return 105;
        kibi.time.sleep(60 * 1_000_000_000) catch return 103;
        return 106;
    }
    return 102;
}

/// 端末の fd（標準入力・標準エラー・標準出力のうち最初に TTY のもの。xargs の子は標準入力が閉じている）
fn term() io.Fd {
    for ([_]io.Fd{ io.STDIN, io.STDERR, io.STDOUT }) |fd| {
        if (kibi.tty.isTty(fd)) return fd;
    }
    return io.STDIN;
}

var buf: [4096]u8 = undefined;

fn cat(files: []const []const u8) u8 {
    if (files.len == 0) return copy(io.STDIN);
    var status: u8 = 0;
    for (files) |f| {
        const fd = kibi.fs.open(f, .{}) catch {
            io.err("cat: ");
            io.err(f);
            io.err(": cannot open\n");
            status = 1;
            continue;
        };
        status |= copy(fd);
        io.close(fd) catch {};
    }
    return status;
}

fn copy(fd: io.Fd) u8 {
    while (true) {
        const n = io.read(fd, &buf) catch return 1;
        if (n == 0) return 0;
        io.writeAll(io.STDOUT, buf[0..n]) catch return 1;
    }
}

fn eql(a: []const u8, b: []const u8) bool {
    if (a.len != b.len) return false;
    for (a, b) |x, y| if (x != y) return false;
    return true;
}

fn basename(path: []const u8) []const u8 {
    var i = path.len;
    while (i > 0 and path[i - 1] != '/') i -= 1;
    return path[i..];
}
