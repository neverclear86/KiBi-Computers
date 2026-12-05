//! 名前のパターン（glob）の照合（`find -name`・シェルのパス名の展開・`case`。#1191）。
//!
//! 使えるのは `*`（0 文字以上）・`?`（1 文字）・`[...]`（`[!...]`・`[^...]` は否定、`a-z` は範囲、先頭の `]` は文字）・
//! `\` で次の 1 文字をそのままの文字にすること（[matchEscaped] は `\` の代わりに別のバイトを使う。シェルが引用符のついた文字に付ける印）。バイト単位で見る（`?` や範囲は UTF-8 の 1 バイトに合う）。
//! `.` で始まる名前も `*` に合う（パス名の展開と違い、名前の照合だけを行う）。閉じていない `[` はそのままの文字。
//! 戻って試すのは最後の `*` だけなので、手間は `パターンの長さ × 名前の長さ` までに収まる

/// [pat] が [name] 全体に合うか
pub fn match(pat: []const u8, name: []const u8) bool {
    return matchEscaped(pat, name, '\\');
}

/// [match] の、次の 1 文字をそのままの文字にする印が [esc] のもの（シェルのパス名の展開・`case`・`${x#pat}` が使う）
pub fn matchEscaped(pat: []const u8, name: []const u8, esc: u8) bool {
    var p: usize = 0;
    var i: usize = 0;
    // 最後の `*` の次の位置と、そのとき合わせた名前の位置（合わなければ名前を 1 文字進めて試し直す）
    var star_p: ?usize = null;
    var star_i: usize = 0;
    while (true) {
        if (p < pat.len) {
            const c = pat[p];
            if (c == '*') {
                star_p = p + 1;
                star_i = i;
                p += 1;
                continue;
            }
            if (i < name.len) {
                if (c == '?') {
                    p += 1;
                    i += 1;
                    continue;
                }
                if (c == '[') {
                    if (bracket(pat, p, name[i], esc)) |r| {
                        if (r.ok) {
                            p = r.next;
                            i += 1;
                            continue;
                        }
                    } else if (name[i] == '[') {
                        p += 1;
                        i += 1;
                        continue;
                    }
                } else {
                    var lit = c;
                    var adv: usize = 1;
                    if (c == esc and p + 1 < pat.len) {
                        lit = pat[p + 1];
                        adv = 2;
                    }
                    if (lit == name[i]) {
                        p += adv;
                        i += 1;
                        continue;
                    }
                }
            }
        } else if (i == name.len) return true;
        // 合わなかった。最後の `*` を 1 文字伸ばす
        if (star_p) |sp| {
            if (star_i < name.len) {
                star_i += 1;
                p = sp;
                i = star_i;
                continue;
            }
        }
        return false;
    }
}

const Bracket = struct { ok: bool, next: usize };

/// `[` の位置 [at] の文字の集まりに [c] が入るか。閉じていなければ null（`[` をそのままの文字にする）
fn bracket(pat: []const u8, at: usize, c: u8, esc: u8) ?Bracket {
    var p = at + 1;
    var negate = false;
    if (p < pat.len and (pat[p] == '!' or pat[p] == '^')) {
        negate = true;
        p += 1;
    }
    var ok = false;
    var first = true;
    while (p < pat.len) {
        var lo = pat[p];
        if (lo == ']' and !first) return .{ .ok = ok != negate, .next = p + 1 };
        first = false;
        if (lo == esc and p + 1 < pat.len) {
            p += 1;
            lo = pat[p];
        }
        p += 1;
        var hi = lo;
        if (p + 1 < pat.len and pat[p] == '-' and pat[p + 1] != ']') {
            p += 1;
            hi = pat[p];
            if (hi == esc and p + 1 < pat.len) {
                p += 1;
                hi = pat[p];
            }
            p += 1;
        }
        if (c >= lo and c <= hi) ok = true;
    }
    return null;
}
