//! vi だけの状態（モード・コマンド行・設定）。カーソル・名前・知らせなどの共通の状態は `kibi.edstate`（#1194）。
const kibi = @import("kibi");

/// 上下に動くときに目指す桁が行の終わり（`$` の後）か（桁そのものは `edstate.want`）
pub var want_end: bool = false;

// ---- モード ----

pub const Mode = enum { normal, insert, command };
pub var mode: Mode = .normal;

/// いちばん下の行の入力（mode == .command）。[cmd_prefix] は `:`・`/`・`?`
pub var cmd_prefix: u8 = ':';
pub var cmd_buf: [kibi.fs.MAX_PATH]u8 = undefined;
pub var cmd_len: usize = 0;

pub fn cmdText() []const u8 {
    return cmd_buf[0..cmd_len];
}

// ---- 設定（`:set`） ----

/// 行の番号を出す（`number`）
pub var number: bool = false;
/// 探すときに ASCII の大文字・小文字を区別しない（`ignorecase`）
pub var ignorecase: bool = false;
