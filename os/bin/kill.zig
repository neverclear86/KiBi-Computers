//! `kill [-s シグナル | -シグナル] [--] pid|-グループ...`・`kill -l`: プロセス（`-番号` はプロセスグループの全員）にシグナルを送る
//! （既定は TERM）。中身は `kibi.killcmd`（シェルの組み込みの `kill` と共通。`%番号` はシェルの組み込みだけが受ける）
const kibi = @import("kibi");

pub fn main() u8 {
    const argv = kibi.process.args() catch |e| {
        kibi.cli.warnErr(null, e);
        return 1;
    };
    return kibi.killcmd.run(if (argv.len > 0) argv[1..] else argv, null, kibi.cli.put);
}
