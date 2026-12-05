//! nano の画面の割り付けと、行・タイトル・状態の行・案内を作る部分（docs/adr/0105-nano.md の「表示」）。
//!
//! 画面は、1 行目がタイトル、その下が本文、状態の行、いちばん下の 2 行がキーの案内。
//! 描く部品（行ごとのハッシュ・スクロール・グリフ・横に送る・端末の出入り）は、vi と共有する `kibi.edscreen`（#1194）。
const kibi = @import("kibi");
const buffer = kibi.edbuf;
const ed = kibi.edstate;
const scr = kibi.edscreen;
const st = @import("state.zig");

pub const enter = scr.enter;
pub const leave = scr.leave;
pub const glyph = scr.glyph;
pub const columnOf = scr.columnOf;
pub const positionAt = scr.positionAt;
pub const prevGlyph = scr.prevGlyph;

const put = scr.put;
const putByte = scr.putByte;
const spaces = scr.spaces;
const putSafe = scr.putSafe;
const safeWidth = scr.safeWidth;
const commitRow = scr.commitRow;
const moveTo = scr.moveTo;
const out = scr.out;
const flush = scr.flush;

/// 入力欄の入力の後ろの桁（[drawStatus] が行を埋める前に控える）
var prompt_end: usize = 0;
// ---- 画面の割り付け ----

fn helpRows() usize {
    return if (scr.rows >= 8) 2 else 0;
}

/// タイトルの行の数（3 行より低い画面では出さず、本文に回す。#623）
fn titleRows() usize {
    return if (scr.rows >= 3) 1 else 0;
}

/// 本文の最初の行
fn textTop() usize {
    return titleRows();
}

/// 状態の行（1 行の画面では本文と同じ 0 行目）
fn statusRow() usize {
    return scr.rows - 1 - helpRows();
}

/// 本文の行の数（1 行の画面では、状態の行と分け合う 1 行）
pub fn textRows() usize {
    const reserved = titleRows() + 1 + helpRows();
    return if (scr.rows > reserved) scr.rows - reserved else 1;
}

/// 状態の行に出すもの（入力欄か知らせ）がある
fn statusVisible() bool {
    return st.mode == .prompt or ed.msg().len > 0;
}

/// 本文の行を状態の行が覆う（1 行の画面で、入力欄か知らせがある）
fn textCovered() bool {
    return scr.rows == 1 and statusVisible();
}

fn drawTitle() void {
    put("\x1b[7m");
    const left = " nano ";
    const right: []const u8 = if (ed.modified) "Modified " else "";
    const nm: []const u8 = if (ed.name_len > 0) ed.name() else "New Buffer";
    const lw: usize = if (scr.cols >= left.len + right.len + 8) left.len else 0;
    if (lw > 0) {
        put(left);
        scr.used += lw;
    }
    const room = scr.cols -| (lw + right.len);
    const nw = @min(safeWidth(nm), room);
    const at = @max(lw, (scr.cols -| nw) / 2);
    spaces(at -| scr.used);
    _ = putSafe(nm, room -| (scr.used - lw));
    if (right.len > 0 and scr.used + right.len <= scr.cols) {
        spaces(scr.cols - right.len - scr.used);
        put(right);
        scr.used += right.len;
    }
    spaces(scr.cols -| scr.used);
    put("\x1b[0m");
}

fn drawStatus() void {
    switch (st.mode) {
        .prompt => {
            put("\x1b[7m");
            const lw = putSafe(st.prompt_label, scr.cols -| 1);
            // 入力が入りきらなければ、後ろの方を見せる
            const room = scr.cols -| (lw + 1);
            _ = putSafe(scr.tailThatFits(st.promptText(), room), room);
            prompt_end = scr.used;
            spaces(scr.cols -| scr.used);
            put("\x1b[0m");
        },
        else => {
            const m = ed.msg();
            if (m.len == 0) return;
            const w = @min(safeWidth(m) + 4, scr.cols);
            spaces((scr.cols - w) / 2);
            put("\x1b[7m[ ");
            scr.used += 2;
            _ = putSafe(m, w -| 4);
            put(" ]\x1b[0m");
            scr.used += 2;
        },
    }
}

/// 案内の項目 [s] を切らずに書くのに要る幅（後ろの空白 1 つを含む）
fn shortcutWidth(s: st.Shortcut) usize {
    return s.key.len + 1 + s.label.len + 1;
}

/// 並べる組の数（どの項目も切らずに入る、いちばん多い数。1 組も入らなければ 1）
fn shortcutColumns() usize {
    const list = st.shortcuts;
    const pairs = (list.len + 1) / 2;
    var per = pairs;
    while (per > 1) : (per -= 1) {
        var need: usize = 0;
        for (list[0..@min(list.len, per * 2)]) |s| need = @max(need, shortcutWidth(s));
        if (scr.cols / per >= need) break;
    }
    return per;
}

/// キーの案内の [line]（0 か 1）行目。案内は縦に 2 つずつ組にして、前から幅に入るだけの組を並べる
fn drawShortcuts(line: usize) void {
    const list = st.shortcuts;
    if (list.len == 0) return;
    const per = shortcutColumns();
    const width = scr.cols / per;
    var i: usize = 0;
    while (i < per) : (i += 1) {
        const idx = i * 2 + line;
        const start = scr.used;
        if (idx < list.len) {
            const s = list[idx];
            put("\x1b[7m");
            _ = putSafe(s.key, width);
            put("\x1b[0m");
            if (scr.used - start + 1 < width) {
                spaces(1);
                _ = putSafe(s.label, width -| (scr.used - start + 1));
            }
        }
        if (i + 1 < per) spaces(width -| (scr.used - start));
    }
}

// ---- ヘルプ ----

pub const help_lines = [_][]const u8{
    "KiBi nano help",
    "",
    "Type to insert text. ^ means Ctrl and M- means Alt",
    "(hold Alt; Esc then a key does not work).",
    "^V does not reach the editor, so use PgDn for",
    "the next page.",
    "",
    "^G  F1       Show this help (^X to leave it)",
    "^X           Exit (asks to save changes)",
    "^O           Write out under a file name",
    "^S           Save to the current file",
    "^W           Search forward (empty: the last one)",
    "M-W          Repeat the last search",
    "^K           Cut the current line",
    "^U           Paste the cut lines",
    "^_  M-G      Go to line [,column]",
    "^C           Show the cursor position",
    "^A  Home     Start of the line",
    "^E  End      End of the line",
    "^Y  PgUp     Previous page",
    "PgDn         Next page",
    "M-\\ ^Home    First line",
    "M-/ ^End     Last line",
    "^D  Del      Delete the character at the cursor",
    "^H  Bksp     Delete the character before it",
    "^F ^B ^P ^N  Right, left, up, down",
    "",
    "Tabs are shown 8 columns wide. Control characters",
    "in the file are shown as ^X, and invalid UTF-8 as",
    "\xef\xbf\xbd. Bytes you do not edit are saved as they are.",
};

// ---- 描く ----

/// 画面を今の状態にする
pub fn render() void {
    scr.begin();
    const tr = textRows();
    var cx: usize = 0;
    var cy: usize = 0;
    if (st.mode == .help) {
        scr.shown_top = null;
        if (titleRows() > 0) {
            drawTitle();
            commitRow(0);
        }
        const max_top = help_lines.len -| tr;
        if (st.help_top > max_top) st.help_top = max_top;
        // 状態の行が覆うときは、作ってから捨てないよう、作りもしない
        var y: usize = 0;
        while (y < tr and !textCovered()) : (y += 1) {
            const i = st.help_top + y;
            if (i < help_lines.len) _ = putSafe(help_lines[i], scr.cols);
            commitRow(textTop() + y);
        }
    } else {
        scr.adjustTop(tr);
        scr.syncScroll(textTop(), tr);
        if (titleRows() > 0) {
            drawTitle();
            commitRow(0);
        }
        const cs = buffer.lineStart(ed.cur);
        const cc = columnOf(cs, ed.cur);
        if (ed.want_dirty) {
            ed.want = cc;
            ed.want_dirty = false;
        }
        const h = scr.hscrollFor(cc, scr.cols);
        var s: ?usize = ed.top;
        // 状態の行が覆うときは、作ってから捨てないよう、作りもしない
        var y: usize = 0;
        while (y < tr and !textCovered()) : (y += 1) {
            if (s) |start| {
                scr.drawLine(start, if (start == cs) h else 0, scr.cols);
                s = buffer.nextLineOrEnd(start);
            }
            commitRow(textTop() + y);
        }
        cy = textTop() + ed.cur_line - ed.top_line;
        cx = cc - h;
    }
    // 1 行の画面では、出すものがないときに状態の行を確定しない（本文を空の行で消さない）。
    // どの行も 1 回の描画で高々 1 回だけ確定する
    if (scr.rows > 1 or statusVisible()) {
        drawStatus();
        commitRow(statusRow());
    }
    if (st.mode == .prompt) {
        cy = statusRow();
        cx = @min(prompt_end, scr.cols -| 1);
    }
    if (helpRows() > 0) {
        drawShortcuts(0);
        commitRow(scr.rows - 2);
        drawShortcuts(1);
        commitRow(scr.rows - 1);
    }
    // 1 行の画面で知らせが本文を覆っている間は、本文の行を描いていないので、
    // カーソルを置く場所がない（知らせの文字の上に重ねない）。ヘルプと同じく隠す
    if (st.mode == .help or (textCovered() and st.mode != .prompt)) {
        out("\x1b[?25l");
    } else {
        moveTo(@min(cy, scr.rows - 1), @min(cx, scr.cols - 1));
        out("\x1b[?25h");
    }
    flush();
}
