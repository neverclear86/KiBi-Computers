//! `find [パス...] [-name パターン] [-type f|d|l|c] [-maxdepth N] [-print|-print0]`: パスの木をたどって、条件に合うものを書く（#1191）。
//!
//! 条件は `find` だけの書き方（`-` 1 つに長い名前。ADR 0103 の「短いオプションだけ」の例外で、POSIX の `find` と同じ）。
//! 最初の `-` で始まる引数から後ろが条件で、前はパス（なければ `.`）。条件は全部が合ったものだけを書く。
//!
//! - `-name パターン`: 名前（パスの最後の部分）が glob（`*`・`?`・`[...]`。[kibi.glob]）に合う。複数書けば全部に合うもの
//! - `-type 種類`: `f` ファイル・`d` ディレクトリ・`l` シンボリックリンク・`c` デバイス（2 回は書けない）
//! - `-maxdepth N`: 指したパスを 0 として、N 段より下は見ない（2 回は書けない）
//! - `-print`: 1 行に 1 つ書く（既定）。`-print0`: NUL で区切って書く（`xargs -0` に渡す）
//!
//! 書く順は、親が先で、中身はディレクトリが返した順。中のシンボリックリンクはたどらない（指したパスも）。
//! 深さは [kibi.tree.MAX_DEPTH] まで（超えたら `LOOP`）。書き先が閉じたパイプなら、知らせずにやめる（`find / | head`）。
//! 終了コード: 全部たどれたら 0、たどれなかったものがあれば 1、条件の誤りは 2
const kibi = @import("kibi");
const cli = kibi.cli;
const fs = kibi.fs;
const io = kibi.io;
const glob = kibi.glob;

const SYNOPSIS = "find [path...] [-name pat] [-type f|d|l|c] [-maxdepth n] [-print|-print0]";

const MAX_DEPTH = kibi.tree.MAX_DEPTH;
const MAX_NAMES = 16;

var dir_bufs: [MAX_DEPTH][1024]u8 = undefined;
var path: cli.PathBuf = .{};
var patterns: [MAX_NAMES][]const u8 = undefined;
var patterns_len: usize = 0;
var want_kind: ?fs.Kind = null;
var max_depth: u64 = ~@as(u64, 0);
var terminator: u8 = '\n';
var ok = true;

pub fn main() u8 {
    const argv = kibi.process.args() catch |e| {
        cli.warnErr(null, e);
        return 1;
    };
    var first_expr: usize = @min(1, argv.len);
    while (first_expr < argv.len and !(argv[first_expr].len > 0 and argv[first_expr][0] == '-')) first_expr += 1;
    if (parse(argv[first_expr..])) |code| return code;

    const paths: []const []const u8 = if (first_expr <= 1) &.{"."} else argv[1..first_expr];
    for (paths) |p| {
        path.set(p) catch |e| {
            cli.warnErr(p, e);
            ok = false;
            continue;
        };
        const st = fs.lstat(p) catch |e| {
            cli.warnErr(p, e);
            ok = false;
            continue;
        };
        walk(st.kind, 0);
        if (cli.stdout.failed) break;
    }
    cli.stdout.flush();
    return @intFromBool(!ok or cli.stdout.failed);
}

/// 条件を読む。誤りなら知らせて終了コードを返す
fn parse(expr: []const []const u8) ?u8 {
    var type_given = false;
    var depth_given = false;
    var i: usize = 0;
    while (i < expr.len) : (i += 1) {
        const a = expr[i];
        if (cli.eql(a, "-print")) {
            terminator = '\n';
        } else if (cli.eql(a, "-print0")) {
            terminator = 0;
        } else if (cli.eql(a, "-name") or cli.eql(a, "-type") or cli.eql(a, "-maxdepth")) {
            i += 1;
            if (i >= expr.len) return cli.usage("missing argument to a primary", SYNOPSIS);
            const v = expr[i];
            if (cli.eql(a, "-name")) {
                if (patterns_len == MAX_NAMES) return cli.usage("too many -name", SYNOPSIS);
                patterns[patterns_len] = v;
                patterns_len += 1;
            } else if (cli.eql(a, "-type")) {
                if (type_given) return cli.usage("-type given twice", SYNOPSIS);
                type_given = true;
                want_kind = if (cli.eql(v, "f")) .file else if (cli.eql(v, "d")) .directory else if (cli.eql(v, "l")) .symlink else if (cli.eql(v, "c")) .device else return cli.usage("unknown type (use f, d, l or c)", SYNOPSIS);
            } else {
                if (depth_given) return cli.usage("-maxdepth given twice", SYNOPSIS);
                depth_given = true;
                max_depth = io.parseUnsigned(v) orelse return cli.usage("invalid -maxdepth", SYNOPSIS);
            }
        } else {
            return cli.usage("unknown primary", SYNOPSIS);
        }
    }
    return null;
}

/// [path]（種類は [kind]）が条件に合えば書き、ディレクトリなら中をたどる。[depth] は指したパスからの段
fn walk(kind: fs.Kind, depth: usize) void {
    if (matches(kind)) {
        cli.stdout.write(path.slice());
        cli.stdout.byte(terminator);
        if (cli.stdout.failed) return;
    }
    if (kind != .directory or depth >= max_depth) return;
    if (depth >= MAX_DEPTH) {
        cli.warnErr(path.slice(), error.LOOP);
        ok = false;
        return;
    }
    const fd = fs.open(path.slice(), .{ .directory = true }) catch |e| {
        cli.warnErr(path.slice(), e);
        ok = false;
        return;
    };
    defer io.close(fd) catch {};
    var dir = fs.Dir.init(fd, &dir_bufs[depth]);
    while (true) {
        const entry = (dir.next() catch |e| {
            cli.warnErr(path.slice(), e);
            ok = false;
            return;
        }) orelse return;
        const old = path.push(entry.name) catch |e| {
            cli.warnErr(path.slice(), e);
            ok = false;
            continue;
        };
        defer path.truncate(old);
        walk(entry.kind, depth + 1);
        if (cli.stdout.failed) return;
    }
}

fn matches(kind: fs.Kind) bool {
    if (want_kind) |k| if (k != kind) return false;
    if (patterns_len == 0) return true;
    const name = cli.basename(path.slice());
    for (patterns[0..patterns_len]) |p| if (!glob.match(p, name)) return false;
    return true;
}
