//! `kill` の中身（`/bin/kill` と、シェルの組み込みの `kill` が使う。#103・#1278）。
//!
//! `kill [-s シグナル | -シグナル] [--] 対象...`・`kill -l`。対象は pid か、`-番号`（プロセスグループの全員。`kill-group`）。
//! シェルの組み込みは、`%番号`（後ろのジョブのグループ）も受ける。
//! シグナルはカーネルが持つ 4 つ（`INT`・`QUIT`・`KILL`・`TERM`）。名前（`SIG` は付けても付けなくてもよい。大小は問わない）か番号（2・3・9・15）で書く
const io = @import("io.zig");
const errno = @import("errno.zig");
const process = @import("process.zig");
const cli = @import("cli.zig");

const NAME = "kill";

/// ジョブの番号から、そのジョブのプロセスグループの番号を引く（そのジョブがなければ null）
pub const Jobs = *const fn (number: u64) ?u32;

const Named = struct { name: []const u8, number: u8, signal: process.Signal };
const signals = [_]Named{
    .{ .name = "INT", .number = 2, .signal = .interrupt },
    .{ .name = "QUIT", .number = 3, .signal = .quit },
    .{ .name = "KILL", .number = 9, .signal = .kill },
    .{ .name = "TERM", .number = 15, .signal = .terminate },
};

/// 標準出力に書く（`/bin/kill` は `cli.put`、シェルの組み込みは組み込みの出力）。書けなければ false
pub const Print = *const fn (bytes: []const u8) bool;

/// [args]（コマンド名の後ろの引数）のとおりに動かし、終了コードを返す。[jobs] があれば `%番号` も受ける
pub fn run(args: []const []const u8, jobs: ?Jobs, print: Print) u8 {
    const synopsis = if (jobs == null) "kill [-s signal | -signal] pid|-pgid... | kill -l" else "kill [-s signal | -signal] pid|-pgid|%job... | kill -l";
    var sig: process.Signal = .terminate;
    var rest = args;
    if (rest.len > 0 and cli.eql(rest[0], "-l")) {
        for (signals) |s| {
            // 書けなければやめる。読み手が閉じた（`PIPE`）ときは 0 のまま。ほかの失敗は [Print] の側が知らせて 1 にする
            if (!print(s.name) or !print("\n")) break;
        }
        return 0;
    }
    if (rest.len > 0 and cli.eql(rest[0], "-s")) {
        if (rest.len < 2) return cli.usageAs(NAME, "option requires an argument -- s", synopsis);
        sig = parseSignal(rest[1]) orelse return badSignal(rest[1]);
        rest = rest[2..];
    } else if (rest.len > 0 and rest[0].len > 1 and rest[0][0] == '-' and !cli.eql(rest[0], "--")) {
        sig = parseSignal(rest[0][1..]) orelse return badSignal(rest[0][1..]);
        rest = rest[1..];
    }
    if (rest.len > 0 and cli.eql(rest[0], "--")) rest = rest[1..];
    if (rest.len == 0) return cli.usageAs(NAME, "missing pid", synopsis);
    var status: u8 = 0;
    for (rest) |operand| {
        if (send(operand, sig, jobs)) |message| {
            cli.warnAs(NAME, operand, message);
            status = 1;
        }
    }
    return status;
}

/// 対象 1 つにシグナルを送る。送れなければ、知らせる文を返す
fn send(operand: []const u8, sig: process.Signal, jobs: ?Jobs) ?[]const u8 {
    if (jobs) |groupOf| {
        if (operand.len > 0 and operand[0] == '%') {
            const no_job = "no such job";
            const number = io.parseUnsigned(operand[1..]) orelse return no_job;
            const group = groupOf(number) orelse return no_job;
            process.killGroup(group, sig) catch |e| return errno.describe(e);
            return null;
        }
    }
    const is_group = operand.len > 1 and operand[0] == '-';
    const number = io.parseUnsigned(if (is_group) operand[1..] else operand) orelse return "arguments must be process IDs";
    if (number > 0xffff_ffff) return errno.describe(error.SRCH);
    const id: u32 = @intCast(number);
    (if (is_group) process.killGroup(id, sig) else process.killPid(id, sig)) catch |e| return errno.describe(e);
    return null;
}

fn parseSignal(s0: []const u8) ?process.Signal {
    const s = if (s0.len > 3 and eqlUpper(s0[0..3], "SIG")) s0[3..] else s0;
    if (io.parseUnsigned(s)) |n| {
        for (signals) |x| if (x.number == n) return x.signal;
        return null;
    }
    for (signals) |x| if (eqlUpper(s, x.name)) return x.signal;
    return null;
}

fn eqlUpper(s: []const u8, upper: []const u8) bool {
    if (s.len != upper.len) return false;
    for (s, upper) |a, b| {
        const u = if (a >= 'a' and a <= 'z') a - 32 else a;
        if (u != b) return false;
    }
    return true;
}

/// 知らないシグナルは使い方の誤り（ADR 0103 の終了コード 2）
fn badSignal(s: []const u8) u8 {
    cli.warnAs(NAME, s, "invalid signal");
    return cli.USAGE;
}
