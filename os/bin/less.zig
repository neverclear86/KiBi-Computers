//! `less [ファイル...]`（`more` も同じプログラム。#1193）: 画面の高さで送りながら読む。ファイルがなければ標準入力（パイプ）を読む。
//!
//! - 標準出力が TTY でなければ、`cat` と同じに全部をそのまま書く。TTY なら、全部を読んでから画面の幅で折って見せる
//!   （入力は [MAX_DATA]、行は [MAX_ROWS] まで。超えた分は捨てて知らせる）
//! - 本文が 1 画面に収まれば、送らずに書いて終わる。送るときのキーと探し方は `kibi.pager`（`man` と同じ。`/`・`?`・`n`・`N` で探す）
//! - 標準入力が TTY でなければ（パイプで本文を受けたとき）、キーは `/dev/tty` から読む。開けなければ、送らずに書く
//! - 2 つ以上のファイルは続けて 1 つの本文にする（ファイルの切り替えはない）
//! - 画面に出すときは、タブを桁に、制御文字を `^X` に、不正な UTF-8 を U+FFFD にする（端末に ESC などをそのまま送らない）
//! - `more` の名前で動かすと、最後の行まで見せたら自分で閉じ、最後の画面を元の画面に書き残す（古典の `more`）。
//!   同梱イメージの `/bin/more` は `less` と同じファイル（`argv[0]` で振る舞いを変える）
//!
//! 終了コード: 成功 0、開けないファイルがある 1、使い方の誤り 2
const kibi = @import("kibi");
const cli = kibi.cli;
const io = kibi.io;
const fs = kibi.fs;
const tty = kibi.tty;
const text = kibi.text;

const SYNOPSIS = "less [file...]";

/// 読む本文の大きさの上限
const MAX_DATA = 512 * 1024;
/// 折った行の数の上限
const MAX_ROWS = 64 * 1024;
/// 1 行を整形して置く領域（幅は ADR 0060 の TTY の上限の範囲。足りなければそこで切る）
const ROW_BUF = 16 * 1024;
const TAB = 8;

const Row = struct { start: u32, end: u32 };

var data: [MAX_DATA]u8 = undefined;
var data_len: usize = 0;
var rows: [MAX_ROWS]Row = undefined;
var row_count: usize = 0;
var row_buf: [ROW_BUF]u8 = undefined;
var copy_buf: [8192]u8 = undefined;
var warned_rows = false;

pub fn main() u8 {
    const argv = kibi.process.args() catch |e| {
        cli.warnErr(null, e);
        return 1;
    };
    const as_more = cli.eql(cli.basename(if (argv.len > 0) argv[0] else "less"), "more");
    var opts = cli.Args.init(argv);
    if (opts.next()) |c| return cli.badOption(c, SYNOPSIS);
    const files = opts.rest();
    if (files.len == 0 and tty.isTty(io.STDIN)) return cli.usage("missing filename", SYNOPSIS);
    const names: []const []const u8 = if (files.len == 0) &.{"-"} else files;

    if (!tty.isTty(io.STDOUT)) return copyAll(names);

    var status: u8 = 0;
    for (names) |name| {
        const fd = cli.openInput(name) catch |e| {
            cli.warnErr(name, e);
            status = 1;
            continue;
        };
        defer cli.closeInput(fd);
        readInto(fd) catch |e| {
            cli.warnErr(name, e);
            status = 1;
        };
    }
    const screen = tty.getSize(io.STDOUT) catch tty.Size{ .columns = 80, .rows = 25, .generation = 0 };
    layout(screen.columns);
    if (row_count == 0) return status;

    if (row_count + 1 > screen.rows) {
        if (keyFd()) |key| {
            kibi.pager.run(layout, .{ .count = rowCount, .get = rowText }, screen, .{ .input = key, .exit_at_end = as_more });
            return status;
        }
    }
    var i: usize = 0;
    while (i < row_count) : (i += 1) {
        cli.stdout.write(rowText(i));
        cli.stdout.write("\n");
    }
    cli.stdout.flush();
    return status;
}

/// キーを読む TTY。標準入力が TTY ならそれ、本文のパイプなら `/dev/tty`。なければ null
fn keyFd() ?io.Fd {
    if (tty.isTty(io.STDIN)) return io.STDIN;
    const fd = fs.open("/dev/tty", .{ .read = true, .write = true }) catch return null;
    if (tty.isTty(fd)) return fd;
    io.close(fd) catch {};
    return null;
}

/// 標準出力が TTY でないとき: 入力をそのまま書く（書き先が閉じたら知らせずにやめる）
fn copyAll(names: []const []const u8) u8 {
    var status: u8 = 0;
    for (names) |name| {
        const fd = cli.openInput(name) catch |e| {
            cli.warnErr(name, e);
            status = 1;
            continue;
        };
        defer cli.closeInput(fd);
        while (true) {
            const got = io.read(fd, &copy_buf) catch |e| {
                cli.warnErr(name, e);
                status = 1;
                break;
            };
            if (got == 0) break;
            io.writeAll(io.STDOUT, copy_buf[0..got]) catch return status;
        }
    }
    return status;
}

/// [fd] を EOF まで [data] に足す。入らない分は捨てて、1 回だけ知らせる
fn readInto(fd: io.Fd) kibi.Error!void {
    while (true) {
        if (data_len == data.len) {
            // 読み捨てて終わりまで進む必要はない（読み手が待つ側なので、残りは読まずに閉じる）
            cli.warn(null, "input too long; the rest is not shown");
            return;
        }
        const got = try io.read(fd, data[data_len..]);
        if (got == 0) return;
        data_len += got;
    }
}

// ---- 折る・整える ----

const Cell = struct { bytes: usize, cells: usize };

/// [data] の [i]（行の終わりは [end]）から始まる 1 文字の長さ（バイト）と、列 [col] に置いたときの幅（桁）
fn charAt(i: usize, end: usize, col: usize) Cell {
    const b = data[i];
    if (b == '\t') return .{ .bytes = 1, .cells = TAB - col % TAB };
    if (b < 0x20 or b == 0x7f) return .{ .bytes = 1, .cells = 2 };
    if (b < 0x80) return .{ .bytes = 1, .cells = 1 };
    const n: usize = text.sequenceLength(b);
    if (n > 1) {
        if (text.decode(data[i..@min(end, i + n)])) |cp| return .{ .bytes = n, .cells = text.width(cp) };
    }
    return .{ .bytes = 1, .cells = 1 };
}

fn addRow(start: usize, end: usize) bool {
    if (row_count == rows.len) {
        if (!warned_rows) cli.warn(null, "too many lines; the rest is not shown");
        warned_rows = true;
        return false;
    }
    rows[row_count] = .{ .start = @intCast(start), .end = @intCast(end) };
    row_count += 1;
    return true;
}

/// [s, e) の 1 行を幅 [width] で折って表に足す。表が満杯なら false
fn wrapLine(s: usize, e: usize, width: usize) bool {
    var start = s;
    var col: usize = 0;
    var i = s;
    while (i < e) {
        const c = charAt(i, e, col);
        if (col > 0 and col + c.cells > width) {
            if (!addRow(start, i)) return false;
            start = i;
            col = 0;
            continue;
        }
        col += c.cells;
        i += c.bytes;
    }
    return addRow(start, e);
}

/// 全部の行を幅 [columns] で折る
fn layout(columns: usize) void {
    const width = @max(columns, 8);
    row_count = 0;
    var pos: usize = 0;
    while (pos < data_len) {
        var eol = pos;
        while (eol < data_len and data[eol] != '\n') eol += 1;
        var end = eol;
        if (end > pos and data[end - 1] == '\r') end -= 1;
        if (!wrapLine(pos, end, width)) return;
        pos = eol + 1;
    }
}

fn rowCount() usize {
    return row_count;
}

/// [i] 行目を、画面に出せる形（タブ・制御文字・不正な UTF-8 を直したもの）にして返す。次の呼び出しまで読める
fn rowText(i: usize) []const u8 {
    const r = rows[i];
    var n: usize = 0;
    var col: usize = 0;
    var p: usize = r.start;
    while (p < r.end) {
        const c = charAt(p, r.end, col);
        const b = data[p];
        // 最大で 1 文字 8 バイト（タブ）。入らなければここで切る
        if (n + 8 > row_buf.len) break;
        if (b == '\t') {
            var k: usize = 0;
            while (k < c.cells) : (k += 1) {
                row_buf[n] = ' ';
                n += 1;
            }
        } else if (b < 0x20 or b == 0x7f) {
            row_buf[n] = '^';
            row_buf[n + 1] = if (b == 0x7f) '?' else b + 0x40;
            n += 2;
        } else if (b >= 0x80 and c.bytes == 1) {
            @memcpy(row_buf[n..][0..text.REPLACEMENT.len], text.REPLACEMENT);
            n += text.REPLACEMENT.len;
        } else {
            @memcpy(row_buf[n..][0..c.bytes], data[p..][0..c.bytes]);
            n += c.bytes;
        }
        col += c.cells;
        p += c.bytes;
    }
    return row_buf[0..n];
}
