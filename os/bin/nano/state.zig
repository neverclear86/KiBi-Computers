//! nano だけの状態（画面の使い方・入力欄・案内）。カーソル・名前・知らせなどの共通の状態は `kibi.edstate`（#1194）。
const kibi = @import("kibi");

// ---- 画面の使い方 ----

pub const Mode = enum { edit, prompt, help };
pub var mode: Mode = .edit;

/// 入力欄（mode == .prompt）
pub var prompt_label: []const u8 = "";
pub var prompt_buf: [kibi.fs.MAX_PATH]u8 = undefined;
pub var prompt_len: usize = 0;

pub fn promptText() []const u8 {
    return prompt_buf[0..prompt_len];
}

/// 下に出すキーの案内
pub const Shortcut = struct { key: []const u8, label: []const u8 };
pub var shortcuts: []const Shortcut = &.{};

/// ヘルプの画面で、いちばん上に出す行
pub var help_top: usize = 0;
