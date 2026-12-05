//! nano と vi が共有する、入力の待ち方（#1194。ADR 0087・0105「待ち方」・0104）。
//!
//! 待っている間は、標準入力の読み込みか、標準入力と「保存から戻った」のキューの `poll_oneoff`（時計なし）で止まるだけ。
//! 戻ったら、エディタが渡した [Redraw] で端末の設定（代替画面・折り返しなし）から出し直して全体を描き直す。
//! このキューを使うので、プログラムは `cabi_realloc` を export する（`core/build.gradle.kts` の `osReallocPrograms`）。
const events = @import("events.zig");
const io = @import("io.zig");
const keys = @import("keys.zig");

/// 「保存から戻った」を受け取るキュー（#87。起動中ずっと開く。開けなければ null で、入力だけを待つ）
var restored: ?events.Queue = null;

/// キューを開く（[close] で閉じる）
pub fn open() void {
    restored = events.openRestored();
}

pub fn close() void {
    if (restored) |q| q.close();
    restored = null;
}

/// 待ち・取り出しに失敗したキューを、閉じずに手放す（#87、ADR 0087）。失敗するのはハンドルが不正なとき（取り出しの BADF・
/// poll のキュー側のエラー）だけで、不正なハンドルを drop するとトラップするので閉じない
fn abandon() void {
    restored = null;
}

/// 戻ったときに全体を描き直す関数（`enter` で代替画面に入り直し、`render` で描く）
pub const Redraw = *const fn () void;

/// [reader] に読んだバイトが残っていなければ、入力か「保存から戻った」を待つ。戻ったら [redraw] してまた待つ
pub fn waitInput(reader: *const keys.Reader, redraw: Redraw) void {
    while (restored) |q| {
        if (!reader.idle()) return;
        const ready = events.waitInputOrQueue(io.STDIN, q) catch {
            abandon();
            return;
        };
        if (ready.queue) {
            const need = q.drainRestored() catch {
                abandon();
                return;
            };
            if (need) redraw();
        }
        if (ready.input) return;
    }
}
