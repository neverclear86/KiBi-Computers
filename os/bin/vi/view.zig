//! vi の画面の割り付けと、行・いちばん下の行を作る部分（docs/adr/0104-vi.md の「表示」）。
//!
//! 画面は、上から本文、いちばん下の 1 行（モードの表示・知らせ・`:` の入力）。テキストの終わりより後ろの行は `~`。
//! 描く部品（行ごとのハッシュ・スクロール・グリフ・横に送る・端末の出入り）は、nano と共有する `kibi.edscreen`（#1194）。
const kibi = @import("kibi");
const buffer = kibi.edbuf;
const ed = kibi.edstate;
const scr = kibi.edscreen;
const st = @import("state.zig");

const io = kibi.io;

pub const enter = scr.enter;
pub const leave = scr.leave;
pub const invalidate = scr.invalidate;
pub const columnOf = scr.columnOf;
pub const positionAt = scr.positionAt;
pub const prevGlyph = scr.prevGlyph;
pub const nextGlyph = scr.nextGlyph;

const put = scr.put;
const putByte = scr.putByte;
const spaces = scr.spaces;
const putSafe = scr.putSafe;
const commitRow = scr.commitRow;
const moveTo = scr.moveTo;
const out = scr.out;
const flush = scr.flush;

/// 入力の後ろの桁（[drawStatus] が行を埋める前に控える）
var cmd_end: usize = 0;

/// カーソルが本文の中に見えるよう、いちばん上の行を決める
pub fn adjustTop() void {
    scr.adjustTop(textRows());
}
// ---- 割り付け ----

/// 本文の行の数（1 行の画面では、いちばん下の行と分け合う 1 行）
pub fn textRows() usize {
    return if (scr.rows >= 2) scr.rows - 1 else 1;
}

fn statusRow() usize {
    return scr.rows - 1;
}

/// 行の番号の欄の幅（番号の後ろの空白を含む。出さなければ 0）
fn gutter() usize {
    if (!st.number) return 0;
    var d: usize = 1;
    var v = buffer.lineCount();
    while (v >= 10) : (v /= 10) d += 1;
    const w = @max(d, 3) + 1;
    return if (w + 8 <= scr.cols) w else 0;
}

/// いちばん下の行に出すもの（入力・知らせ）がある（挿入の表示は、1 行の画面では本文を覆わない）
fn statusVisible() bool {
    return st.mode == .command or ed.msg().len > 0;
}

fn textCovered() bool {
    return scr.rows == 1 and statusVisible();
}

/// 本文の行のつなぎ方。挿入でテキストの終わりの改行の後ろに居るときだけ、その空の行も描く
fn nextShown(start: usize) ?usize {
    if (st.mode == .insert and ed.cur == buffer.len) return buffer.nextLineOrEnd(start);
    return buffer.nextLine(start);
}

fn drawStatus() void {
    switch (st.mode) {
        .command => {
            putByte(st.cmd_prefix);
            scr.used += 1;
            // 入力が入りきらなければ、後ろの方を見せる
            const room = scr.cols -| 2;
            _ = putSafe(scr.tailThatFits(st.cmdText(), room), room);
            cmd_end = scr.used;
        },
        else => {
            const m = ed.msg();
            if (m.len > 0) {
                if (ed.msg_error) put("\x1b[7m");
                _ = putSafe(m, scr.cols);
                if (ed.msg_error) put("\x1b[0m");
            } else if (st.mode == .insert) {
                const s = "-- INSERT --";
                _ = putSafe(s, scr.cols);
            }
        },
    }
}

/// 画面を今の状態にする
pub fn render() void {
    scr.begin();
    const tr = textRows();
    scr.adjustTop(tr);
    scr.syncScroll(0, tr);
    const gw = gutter();
    const tw = scr.cols - gw;
    const cs = buffer.lineStart(ed.cur);
    const cc = columnOf(cs, ed.cur);
    if (ed.want_dirty) {
        ed.want = cc;
        ed.want_dirty = false;
    }
    const h = scr.hscrollFor(cc, tw);
    var s: ?usize = ed.top;
    var y: usize = 0;
    // いちばん下の行が覆うときは、作ってから捨てないよう、作りもしない
    while (y < tr and !textCovered()) : (y += 1) {
        if (s) |start| {
            if (gw > 0) {
                var b: [20]u8 = undefined;
                const num = io.formatUnsigned(&b, ed.top_line + y + 1);
                spaces(gw - 1 -| num.len);
                put(num);
                scr.used += num.len;
                spaces(1);
            }
            scr.drawLine(start, if (start == cs) h else 0, tw);
            s = nextShown(start);
        } else {
            putByte('~');
            scr.used += 1;
        }
        commitRow(y);
    }
    // 1 行の画面では、出すものがないときにいちばん下の行を確定しない（本文を空の行で消さない）
    if (scr.rows > 1 or statusVisible()) {
        drawStatus();
        commitRow(statusRow());
    }
    if (st.mode == .command) {
        moveTo(statusRow(), @min(cmd_end, scr.cols -| 1));
        out("\x1b[?25h");
    } else if (textCovered()) {
        // 知らせが本文を覆っている間は、カーソルを置く場所がない
        out("\x1b[?25l");
    } else {
        const cy = ed.cur_line - ed.top_line;
        moveTo(@min(cy, scr.rows - 1), @min(gw + cc - h, scr.cols - 1));
        out("\x1b[?25h");
    }
    flush();
}
