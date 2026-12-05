//! `stat [-L] ファイル...`: ファイルの種類・大きさ・変更時刻を書く（#1191）。
//!
//! 1 つのファイルにつき次の 5 行（ファイルが複数なら、間に空行）:
//!
//! ```
//!   File: パス
//!   Type: file | directory | symbolic link | device | other
//!   Size: バイト数
//! Modify: YYYY-MM-DD HH:MM:SS UTC
//!  Inode: 番号
//! ```
//!
//! 既定ではシンボリックリンクそのものを調べる（`-L` でリンク先）。ファイルに持ち主・権限はない（ADR 0046）ので書かない。
//! 開けなかったものは知らせ、ほかのファイルは続けて、終了コードを 1 にする
const kibi = @import("kibi");
const cli = kibi.cli;
const fs = kibi.fs;

const SYNOPSIS = "stat [-L] file...";

pub fn main() u8 {
    const argv = kibi.process.args() catch |e| {
        cli.warnErr(null, e);
        return 1;
    };
    var follow = false;
    var opts = cli.Args.init(argv);
    while (opts.next()) |c| switch (c) {
        'L' => follow = true,
        else => return cli.badOption(c, SYNOPSIS),
    };
    const operands = opts.rest();
    if (operands.len == 0) return cli.usage("missing operand", SYNOPSIS);
    var ok = true;
    var printed = false;
    for (operands) |p| {
        const st = (if (follow) fs.stat(p) else fs.lstat(p)) catch |e| {
            cli.warnErr(p, e);
            ok = false;
            continue;
        };
        if (printed) cli.stdout.byte('\n');
        printed = true;
        print(p, st);
        if (cli.stdout.failed) break;
    }
    cli.stdout.flush();
    return @intFromBool(!ok or cli.stdout.failed);
}

fn print(path: []const u8, st: fs.Stat) void {
    cli.stdout.write("  File: ");
    cli.stdout.write(path);
    cli.stdout.write("\n  Type: ");
    cli.stdout.write(switch (st.kind) {
        .file => "file",
        .directory => "directory",
        .symlink => "symbolic link",
        .device => "device",
        .other => "other",
    });
    cli.stdout.write("\n  Size: ");
    cli.stdout.uint(st.size, 0);
    cli.stdout.write("\nModify: ");
    const t = kibi.time.civil(st.mtime / 1_000_000_000);
    cli.stdout.uintZero(t.year, 4);
    cli.stdout.byte('-');
    cli.stdout.uintZero(t.month, 2);
    cli.stdout.byte('-');
    cli.stdout.uintZero(t.day, 2);
    cli.stdout.byte(' ');
    cli.stdout.uintZero(t.hour, 2);
    cli.stdout.byte(':');
    cli.stdout.uintZero(t.minute, 2);
    cli.stdout.byte(':');
    cli.stdout.uintZero(t.second, 2);
    cli.stdout.write(" UTC\n Inode: ");
    cli.stdout.uint(st.ino, 0);
    cli.stdout.byte('\n');
}
