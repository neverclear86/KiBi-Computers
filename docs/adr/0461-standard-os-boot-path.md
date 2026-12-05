# 0461: ゲームの中で標準 OS を起動する経路（既定の形）と、HDD の /home

- 状態: 採用（#1186 で、「仮の経路」から「既定の形」に書き換えた。末尾の追記）
- Issue: #461（task）、#1186（追記）。前提: ADR 0049（起動の流れ）、0053（/tmp）、0098（OS のビルド）、0100（/sbin/init）、0124（HDD）
- 後続: #107・#145（OS 入りのフロッピーから HDD へのインストール。ステージ 2 で、この形の上に重ねるか決める）、#99（起動部品の設定。ADR 0099: 起動部品の「優先する起動ディスク」が `bootDisks` にあれば先に試す。`homeDisk` と `fallbackBootDisk` は変えない）、#56（起動ディスク以外のマウント。ADR 0056 で決めた。`/home` のディスクを抜いたときは、`/` と同じく止める（`MISSING_PARTS`）。それ以外のディスクは抜いても止めない）

## 決めたこと（要約）

- ケースの起動ディスクの候補は「ディスクのスロットの順のディスク → `image:os`」（ADR 0124 の `image:testboot` を置き換える）。
  `testboot`（Lua の REPL）は GameTest と負荷試験のために残し、ケースの `fallbackBootDisk`（internal。保存しない）で差し替えて使う
- 根が読み取り専用（同梱イメージ）で起動したときは、`BootConfig.homeDisk` のディスクを書き込める形で `/home` にマウントする。
  ケースは、ディスクのスロットの順で最初のディスク（識別子のあるもの）を `homeDisk` にする。ディスクがなければマウントしない
- **HDD をつなぐ場所は `/home`。** `HOME` を `/home` にする（`os/etc/inittab`）ので、`~` とシェルの履歴（`~/.sh_history`）が HDD に残る。
  `/` 全体を HDD に重ねる形（overlay）は作りが大きく、正式なインストール（#107）で HDD が根になるので採らない
- **HDD に `/sbin/init` があるときは、今のとおり HDD から起動する**（根が書き込めるので `/home` はマウントしない）
- `/tmp` は今のとおり RAM のファイルシステム（ADR 0053）
- イメージ `os` には、空の `/home`・`/tmp` を入れる（ビルドで作る。Git は空のディレクトリを持てないため）
- イメージ `os` に `/bin/lua` を入れた（#603。ADR 0098）。`lua foo.lua` と `#!/bin/lua` のスクリプトが標準 OS で動く。`testboot` は今のまま

## カーネル（core）

- `BootConfig.homeDisk`（`Builder.homeDisk(String?)`。既定 `null`）を足した。`BootConfig` は `@ApiStatus.Internal` で、`pro.ikili.kibicomputers.api` は変えない
- `BootSequence` は、根と `/tmp` をマウントした後、根が読み取り専用なら `homeDisk` を開き、`Machine.mountHome` で `/home` にマウントする
  （`source` は `disk:<識別子>`）。マウントは起動のたびに作り直し、止めたらほかのマウントと一緒に外す
- マウントしないとき（起動は続ける。コンソールに1行書く）:

| 場面 | メッセージ |
| --- | --- |
| 開けない（知らない識別子・例外） | `kibi: /home not mounted (cannot open)` |
| 読み取り専用でしか開けない（同梱イメージ） | `kibi: /home not mounted (read-only)` |
| 根の `/home` がディレクトリ以外 | `kibi: /home not mounted (<errno の名前>)` |

- `homeDisk` が根にしたディスクと同じなら、何もしない（書かない）

## 変えないもの

システムコール、セーブデータの形式（ケースは部品だけを書く。`fallbackBootDisk` は保存しない）、公開 API。

## 追記（#1186）: 「仮の経路」を「既定の形」にする。利用者の設定は `/home` に置く

設計書（`docs/design/stage1-basic-os.md`）の決定 8（2026-12-05 にオーナーが案 A「薄い形」を承認）による。
OS の本体は、いつも同梱イメージのまま（読み取り専用・全マシン共有。MOD を更新すれば新しくなる）。利用者の設定だけを HDD の `/home` に置く。
HDD に OS を全部写すインストール（#107・#145）はステージ 1 の外で、ステージ 2 でこの形の上に重ねるか決める。
**上の「仮の」の語は、この追記の時点で「既定の」に読み替える。** 起動の順（ADR 0049・0099・本 ADR）、ABI、保存形式、公開 API は変えない（userland の `os/` だけの変更）。

- **init は `/home/etc/inittab` を先に読む**（ADR 0100）。なければ（`/home` が付いていない、ファイルがない）`/etc/inittab`。
  利用者の設定が使えないとき（読めない・8 KiB 超・書式の誤りが 1 つでもある・`shell` も `respawn` もない・起こした `shell`・`respawn` が 1 つも動かない・全部が 10 秒未満で終わる）は、
  警告を 1 行書いて `/etc/inittab` で起こし直す（救出。`env` も利用者のものは捨てる）。壊した設定で台が起動しなくならない。直すには、`/etc/inittab` で起きたシェルで `/home/etc/inittab` を直すか消す。
  - 起こした `shell`・`respawn` が 1 つも動かない、は「プログラムがない・起こせない」のこと。起こせたあとに終わった `shell` は、これまでどおり起こし直す（1 秒未満で終わるなら 1 秒おく）。
  - 「すぐ全部終わる」（Issue #1186 の救出の条件）は、`shell`・`respawn` が全部、直前に 10 秒未満（子の読み込みの後から数える）で終わって動いているものがない、のこと（`everything exited at once`）。10 秒以上動いたものが 1 つでもあれば救出しない（利用者が `exit` した普通の終わりと区別するため）。
  - 起動時の `run` と `daemon` は、動かせるか分かる前には動かさない（書式・`shell`／`respawn` の有無は先に確かめる）。起こせないと分かって救出したときは、起こしていた子を止める。
- **sh は、対話型で起動したとき `$HOME/.profile`（`HOME` は `/etc/inittab` の `env HOME=/home`）があれば、`.` と同じに読んで動かす。** `export LANG=...`・`export HISTFILE=...`・`PATH` の変更などが効く。
  履歴のファイルを読む前に動かす。誤り・`$?` は起動後に持ち越さない（`$?` は 0）。`-c`・スクリプト・標準入力が TTY でない sh は読まない。
- **既定の `PATH` を `/bin:/sbin:/home/bin` にする**（`/home/bin` は利用者のコマンドの置き場）。init の子の既定、`os/etc/inittab` の `env PATH=`、
  sh・`env`・`which`・`xargs` の「`PATH` がないとき」の既定（`kibi.cli.DEFAULT_PATH`）が同じ。後ろにするので、利用者のコマンドが標準のコマンドを隠さない。
- 利用者の `/home/etc/inittab` の `HOME` は、書かなければ `/`（init の既定）。`/etc/inittab` の写しから始めるのが安全（`man inittab`）。
