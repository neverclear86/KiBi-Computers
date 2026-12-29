//! 標準 OS の共通ライブラリ `kibi`（#98）。WASI p1 と独自拡張 `kibi:*` の import を包む。
//!
//! 標準 OS のプログラム（`os/bin`・`os/sbin`）は `@import("kibi")` で使う。
//! Zig の標準ライブラリの高い層（`std.Io`・アロケーター）は版ごとに形が変わり、大きさも増えるので使わない。
//! バッファは静的に置く（.bss はゼロなので、触るまで RAM に数えない。#407）。
//!
//! 可変長の結果を返す import（`events` の `take`（`pager` も中で使う）・`process.listProcesses`・`mounts.listMounts`・`mounts.listDisks`・`access.getAccess`・`device` の包み）を使うプログラムは、
//! `cabi_realloc`（`canon`。静的な領域から切り出すだけ）も export する（`core/build.gradle.kts` の `osReallocPrograms` に足したプログラムだけに出る）。
//!
//! 出していないもの（使うプログラムができたときに足す）: `kibi:kernel/timers`・
//! `kibi:computer/clock`・`get-cwd`（cwd は `fs.cwd()` が `PWD` から持つ）。

pub const wasi = @import("wasi.zig");
pub const errno = @import("errno.zig");
pub const io = @import("io.zig");
pub const fs = @import("fs.zig");
pub const process = @import("process.zig");
pub const tty = @import("tty.zig");
pub const memory = @import("memory.zig");
pub const time = @import("time.zig");
pub const cli = @import("cli.zig");
pub const killcmd = @import("killcmd.zig");
pub const tree = @import("tree.zig");
pub const stack = @import("stack.zig");
pub const text = @import("text.zig");
pub const keys = @import("keys.zig");
pub const regex = @import("regex.zig");
pub const glob = @import("glob.zig");
pub const events = @import("events.zig");
pub const pager = @import("pager.zig");
pub const canon = @import("canon.zig");
pub const mounts = @import("mounts.zig");
pub const power = @import("power.zig");
pub const access = @import("access.zig");
pub const device = @import("device.zig");
// nano と vi の共通部品（#1194）。使うプログラムごとに静的な状態を 1 つ持つ
pub const edbuf = @import("edbuf.zig");
pub const edstate = @import("edstate.zig");
pub const edscreen = @import("edscreen.zig");
pub const edfile = @import("edfile.zig");
pub const edinput = @import("edinput.zig");

pub const Error = errno.Error;
