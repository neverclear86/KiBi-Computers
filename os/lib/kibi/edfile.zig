//! nano と vi が共有する、ファイルの読み書き（#1194。ADR 0105「保存」・ADR 0104「保存」）。バッファは [edbuf]。
//!
//! 保存の手順: `lstat` で調べ、シンボリックリンクなら先にそのまま書き、それ以外は同じディレクトリの `.<名前><接尾辞><0-9>` に
//! 排他で書いて `rename` で置き換える。一時ファイルが作れない（`NOSPC`・`DQUOT`・`NAMETOOLONG`）ときは、元より大きくならない
//! 場合に限って直接書く。知らせの文言は、呼ぶエディタが決める。
//!
//! どちらの道でも、書き終えたら閉じる前に `io.sync` を呼ぶ（#1319）。置き換えるときは rename の前なので、停電で名前だけが新しく、
//! 中身がまだないファイルにならない。sync の失敗は、書き込みの失敗と同じに扱う。
const cli = @import("cli.zig");
const errno = @import("errno.zig");
const fs = @import("fs.zig");
const io = @import("io.zig");
const buffer = @import("edbuf.zig");
const ed = @import("edstate.zig");

/// 起動のときにファイルを開いた結果
pub const Opened = enum {
    /// 読み込んだ
    loaded,
    /// その名前のファイルがない（空のバッファで始める）
    new,
    /// 開けなかった（理由は標準エラーに出してある。終了コードは 1）
    failed,
};

/// 新しい `.lua` のファイルの 1 行目（#19。`./名前.lua` でそのまま動く）
const LUA_SHEBANG = "#!/bin/lua\n";

/// [path]（ない名前）のバッファを始める。`.lua` なら 1 行目にシバンを入れて、カーソルを 2 行目に置く。
/// 「変えた」の印は付けない（何も打たずに終われば、保存を聞かずにファイルもできない）
pub fn newBuffer(path: []const u8) void {
    buffer.clear();
    if (!cli.isLuaName(path)) return;
    // 2 行目は空の行にする（vi は、最後の改行の後ろを行に数えないので、改行を 2 つ入れる）
    buffer.insert(0, LUA_SHEBANG ++ "\n") catch return;
    ed.cur = LUA_SHEBANG.len;
    ed.cur_line = 1;
    ed.want_dirty = true;
}

/// [path] をバッファに読む。ない名前は [newBuffer] で始めて [Opened.new]。ディレクトリ・読めない・大きすぎる（[buffer.MAX_LEN]）・
/// メモリ不足は、標準エラーに知らせて [Opened.failed]
pub fn open(path: []const u8) Opened {
    const s = fs.stat(path) catch |e| {
        if (e == error.NOENT) {
            newBuffer(path);
            return .new;
        }
        cli.warnErr(path, e);
        return .failed;
    };
    if (s.kind == .directory) {
        cli.warnErr(path, error.ISDIR);
        return .failed;
    }
    const fd = fs.open(path, .{}) catch |e| {
        cli.warnErr(path, e);
        return .failed;
    };
    defer io.close(fd) catch {};
    buffer.load(fd) catch |e| {
        switch (e) {
            error.TooBig => cli.warn(path, "file is too large (the limit is 4 MiB)"),
            error.OutOfMemory => cli.warn(path, "not enough memory to open the file"),
            else => |x| cli.warnErr(path, x),
        }
        return .failed;
    };
    return .loaded;
}

/// [path] を、置き換えずにそのまま書き換える（ADR 0105「保存」。追記 #837）。
/// 切り詰めずに先頭から上書きし、書き終えてから新しい長さに切る。途中で失敗しても、ファイルは空にならない。
/// [allow_grow] が false なら、開いたファイルが今のバッファより短いときは何も書かずに false を返す
/// （書いたら true。書く途中で出たエラーは、短かったときと区別できるよう、そのままエラーで返す）。
/// [allow_grow] が false のとき（一時ファイルに書けなかったときの代わり）は、ファイルがある前提なので作らない。
/// `lstat` の後に消されていたら `NOENT` で返し、元のファイルがなかった所に空のファイルを残さない
fn writeDirect(path: []const u8, allow_grow: bool) errno.Error!bool {
    const fd = try fs.open(path, .{ .read = false, .write = true, .create = allow_grow });
    const wrote = overwrite(fd, allow_grow) catch |e| {
        io.close(fd) catch {};
        return e;
    };
    try io.close(fd);
    return wrote;
}

fn overwrite(fd: io.Fd, allow_grow: bool) errno.Error!bool {
    // 大きさは lstat の値でなく、開いたもので確かめ直す（その間に縮められた・置き換えられた、リンクの先）
    const old = (try fs.fstat(fd)).size;
    const len: u64 = buffer.len;
    if (len > old) {
        if (!allow_grow) return false;
        // 先に伸ばす（容量が足りなければ、上書きする前に断られる）
        try fs.setSize(fd, len);
    }
    buffer.writeTo(fd) catch |e| {
        // 伸ばした分（0 で埋まった後ろ）は残さず、元の長さに戻す（戻せなくても、もとのエラーを知らせる）
        if (len > old) fs.setSize(fd, old) catch {};
        return e;
    };
    if (len < old) try fs.setSize(fd, len);
    // 失敗しても長さは戻さない（中身はもう新しい）
    try io.sync(fd);
    return true;
}

/// バッファを [fd] に全部書き、ホストのディスクまで書き出す
fn writeSynced(fd: io.Fd) errno.Error!void {
    try buffer.writeTo(fd);
    try io.sync(fd);
}

/// 同じディレクトリの一時ファイル `.<名前><suffix><n>` に書いてから、名前を変えて置き換える
fn writeReplace(path: []const u8, suffix: []const u8) errno.Error!void {
    var abs_buf: [fs.MAX_PATH]u8 = undefined;
    const abs = try fs.absolute(&abs_buf, path);
    var tmp_buf: [fs.MAX_PATH]u8 = undefined;
    const dir = cli.dirname(abs);
    const base = cli.basename(abs);
    var attempt: u8 = 0;
    while (true) : (attempt += 1) {
        var name_buf: [fs.MAX_PATH]u8 = undefined;
        const need = 1 + base.len + suffix.len + 1;
        if (need > name_buf.len) return error.NAMETOOLONG;
        name_buf[0] = '.';
        @memcpy(name_buf[1..][0..base.len], base);
        @memcpy(name_buf[1 + base.len ..][0..suffix.len], suffix);
        name_buf[need - 1] = '0' + attempt;
        const tmp = try cli.join(&tmp_buf, dir, name_buf[0..need]);
        const fd = fs.open(tmp, .{ .read = false, .write = true, .create = true, .exclusive = true }) catch |e| {
            if (e == error.EXIST and attempt < 9) continue;
            return e;
        };
        writeSynced(fd) catch |e| {
            io.close(fd) catch {};
            fs.unlink(tmp) catch {};
            return e;
        };
        io.close(fd) catch |e| {
            fs.unlink(tmp) catch {};
            return e;
        };
        fs.rename(tmp, abs) catch |e| {
            fs.unlink(tmp) catch {};
            return e;
        };
        return;
    }
}

/// バッファを [path] に書く。一時ファイルの名前は `.<名前><suffix><0-9>`（nano は `.nano`、vi は `.vi`）。
/// 失敗したらそのエラーを返す（バッファ・状態には触らない。知らせと「変えた」の印は呼んだ側が決める）
pub fn write(path: []const u8, suffix: []const u8) errno.Error!void {
    var link = false;
    var old_size: ?u64 = null;
    if (fs.lstat(path)) |s| {
        if (s.kind == .directory) return error.ISDIR;
        link = s.kind == .symlink;
        old_size = s.size;
    } else |e| {
        if (e != error.NOENT) return e;
    }
    if (link) {
        // シンボリックリンクは置き換えると切れるので、リンクの先にそのまま書く
        _ = try writeDirect(path, true);
    } else {
        writeReplace(path, suffix) catch |e| {
            // 一時ファイルの分の容量・名前がないとき、元より大きくならないなら上書きで書く
            const fallback = (e == error.NOSPC or e == error.DQUOT or e == error.NAMETOOLONG) and
                old_size != null and buffer.len <= old_size.?;
            if (!fallback) return e;
            // 開いたものが短くて何も書かなかったときだけ、一時ファイルで出たエラーを知らせる。
            // 書く途中で出たエラー（`NOSPC` を含む）は、ファイルが書き換わっているので、そのまま知らせる
            const wrote = try writeDirect(path, false);
            if (!wrote) return e;
        };
    }
}

/// 入力が終わったとき、保存していない編集を `<名前>.save` に残す（名前がなければ `<default_name>.save`）。
/// 同じ名前のファイルがあれば上書きせず、`<名前>.save.1`、`.save.2` … と番号を付けて避ける
pub fn emergencySave(default_name: []const u8) void {
    if (!ed.modified) return;
    var buf: [fs.MAX_PATH]u8 = undefined;
    const base: []const u8 = if (ed.name_len > 0) ed.name() else default_name;
    const suffix = ".save";
    if (base.len + suffix.len > buf.len) return;
    @memcpy(buf[0..base.len], base);
    @memcpy(buf[base.len..][0..suffix.len], suffix);
    const stem = base.len + suffix.len;
    var n: u32 = 0;
    while (n <= 999) : (n += 1) {
        var len = stem;
        if (n > 0) {
            var digits: [4]u8 = undefined;
            var d: usize = digits.len;
            var v = n;
            while (v > 0) : (v /= 10) {
                d -= 1;
                digits[d] = '0' + @as(u8, @intCast(v % 10));
            }
            const dl = digits.len - d;
            if (stem + 1 + dl > buf.len) return;
            buf[stem] = '.';
            @memcpy(buf[stem + 1 ..][0..dl], digits[d..]);
            len = stem + 1 + dl;
        }
        const fd = fs.open(buf[0..len], .{ .read = false, .write = true, .create = true, .exclusive = true }) catch |e| {
            if (e == error.EXIST) continue;
            return;
        };
        defer io.close(fd) catch {};
        buffer.writeTo(fd) catch {};
        return;
    }
}
