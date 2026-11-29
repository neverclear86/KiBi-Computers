;; GC のオブジェクトを作り続ける待機点型の p1 のコマンド（#1063。GC のオブジェクトの数え直し（#1002）の負荷試験と、その単体テスト）。
;; 負荷試験のイメージ（image:loadtest-gc）には /bin/gc として入る（接続層の zipLoadTestGcImage が WASM にする）。
;;
;; 数え直す形に収めるため（ADR 0329 の「追記（#891）」、ADR 0048 の「制約」）:
;; - GC のオブジェクトを作る命令は、止まらない葉の関数（$junk・$grow）にだけ置く
;; - 参照は可変のグローバル（structref）とテーブル（anyref）にだけ持ち、待ち点をまたいでローカルに持たない。型付きの参照のグローバル・引数は使わない
;;
;; 使い方（10 進の引数。画面の幅 50 桁に収まる長さ）:
;;   gc c <要素> <ms>         捨てる i8 の配列（<要素> 個。RAM には 64 + 16 × 要素 バイトで数える）を作っては <ms> ミリ秒待つ（入出力の待ちの道）。
;;                            <要素> が 0 なら作らずに待つだけ（対照）
;;   gc f <要素>              待たずに作り続ける（燃料切れの巻き戻しの道）
;;   gc l <要素> <ms>         鎖（1 節 80 バイト）を RAM の残りが捨てる配列 2 個分になるまで伸ばし、`r` を出してから c と同じことをする
;;                            （RAM の残りが少ないときのきっかけで、待ちのたびにほぼ鎖の全部を辿る。最悪の手間）
;;   gc t <要素> <要素2> <ms>  anyref のテーブル 16 本をそれぞれ <要素> 個（null）に伸ばし、`r` を出してから <要素2> 個の配列で c と同じことをする
;;                            （ほぼ空の大きなテーブル。根の走査の手間）
;; 引数の誤りは終了コード 2、テーブルを伸ばせなければ 3。止めるには Ctrl+C（ほかの道では終わらない）
(module
  (type $b (array (mut i8)))
  (type $n (struct (field structref)))
  (import "wasi_snapshot_preview1" "args_sizes_get" (func $args_sizes_get (param i32 i32) (result i32)))
  (import "wasi_snapshot_preview1" "args_get" (func $args_get (param i32 i32) (result i32)))
  (import "wasi_snapshot_preview1" "fd_write" (func $fd_write (param i32 i32 i32 i32) (result i32)))
  (import "wasi_snapshot_preview1" "poll_oneoff" (func $poll_oneoff (param i32 i32 i32 i32) (result i32)))
  (import "wasi_snapshot_preview1" "proc_exit" (func $exit (param i32)))
  (import "kibi:computer/memory@0.1.0" "remaining" (func $remaining (result i64)))
  ;; 0: argc、4: 引数の文字の大きさ、16: `r\n` の iovec、32: `r\n`、40: 書いたバイト数、
  ;; 48: 時計の購読（48 バイト。型 0 = 時計、id は 64、時間は 72）、256: 出来事、512: 出来事の数、1024: argv の表、2048〜: 引数の文字
  (memory (export "memory") 1)
  (global $chain (mut structref) (ref.null struct))
  (table $t0 0 100000 anyref)
  (table $t1 0 100000 anyref)
  (table $t2 0 100000 anyref)
  (table $t3 0 100000 anyref)
  (table $t4 0 100000 anyref)
  (table $t5 0 100000 anyref)
  (table $t6 0 100000 anyref)
  (table $t7 0 100000 anyref)
  (table $t8 0 100000 anyref)
  (table $t9 0 100000 anyref)
  (table $t10 0 100000 anyref)
  (table $t11 0 100000 anyref)
  (table $t12 0 100000 anyref)
  (table $t13 0 100000 anyref)
  (table $t14 0 100000 anyref)
  (table $t15 0 100000 anyref)

  ;; 捨てる配列を作る（止まらない葉の関数）。0 なら作らない
  (func $junk (param $len i32) (result i32)
    (local $a (ref null $b))
    (if (i32.eqz (local.get $len)) (then (return (i32.const 0))))
    (local.set $a (array.new_default $b (local.get $len)))
    (array.len (local.get $a)))

  ;; 鎖に $k 節を足す（止まらない葉の関数）
  (func $grow (param $k i32)
    (local $i i32)
    (loop $l
      (global.set $chain (struct.new $n (global.get $chain)))
      (local.set $i (i32.add (local.get $i) (i32.const 1)))
      (br_if $l (i32.lt_u (local.get $i) (local.get $k)))))

  ;; 16 本のテーブルを $len 個ずつ伸ばす（止まらない葉の関数）。伸ばせなければ 1
  (func $tables (param $len i32) (result i32)
    (local $bad i32)
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t0 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t1 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t2 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t3 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t4 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t5 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t6 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t7 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t8 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t9 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t10 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t11 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t12 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t13 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t14 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.set $bad (i32.or (local.get $bad) (i32.lt_s (table.grow $t15 (ref.null any) (local.get $len)) (i32.const 0))))
    (local.get $bad))

  ;; $i 番目の引数を 10 進で読む（なければ 0。数字でない文字で終わる）
  (func $arg (param $i i32) (result i32)
    (local $p i32)
    (local $c i32)
    (local $v i32)
    (if (i32.ge_u (local.get $i) (i32.load (i32.const 0))) (then (return (i32.const 0))))
    (local.set $p (i32.load (i32.add (i32.const 1024) (i32.shl (local.get $i) (i32.const 2)))))
    (block $done
      (loop $l
        (local.set $c (i32.sub (i32.load8_u (local.get $p)) (i32.const 48)))
        (br_if $done (i32.gt_u (local.get $c) (i32.const 9)))
        (local.set $v (i32.add (i32.mul (local.get $v) (i32.const 10)) (local.get $c)))
        (local.set $p (i32.add (local.get $p) (i32.const 1)))
        (br $l)))
    (local.get $v))

  ;; $ms ミリ秒待つ（相対の単調時計）。0 なら待たない
  (func $sleep (param $ms i32)
    (if (i32.eqz (local.get $ms)) (then (return)))
    (i64.store (i32.const 72) (i64.mul (i64.extend_i32_u (local.get $ms)) (i64.const 1000000)))
    (drop (call $poll_oneoff (i32.const 48) (i32.const 256) (i32.const 1) (i32.const 512))))

  ;; 準備ができたことを画面に出す（`r` の 1 行）
  (func $ready
    (i32.store (i32.const 16) (i32.const 32))
    (i32.store (i32.const 20) (i32.const 2))
    (i32.store16 (i32.const 32) (i32.const 2674)) ;; "r\n"
    (drop (call $fd_write (i32.const 1) (i32.const 16) (i32.const 1) (i32.const 40))))

  ;; 捨てる配列を作っては待つ（終わらない）
  (func $churn (param $len i32) (param $ms i32)
    (loop $l
      (drop (call $junk (local.get $len)))
      (call $sleep (local.get $ms))
      (br $l)))

  (func (export "_start")
    (local $mode i32)
    (local $a i32)
    (local $b i32)
    (local $c i32)
    (local $margin i64)
    (drop (call $args_sizes_get (i32.const 0) (i32.const 4)))
    (if (i32.gt_u (i32.load (i32.const 0)) (i32.const 64)) (then (call $exit (i32.const 2))))
    (if (i32.gt_u (i32.load (i32.const 4)) (i32.const 60000)) (then (call $exit (i32.const 2))))
    (drop (call $args_get (i32.const 1024) (i32.const 2048)))
    (if (i32.lt_u (i32.load (i32.const 0)) (i32.const 2)) (then (call $exit (i32.const 2))))
    (local.set $mode (i32.load8_u (i32.load (i32.const 1028))))
    (local.set $a (call $arg (i32.const 2)))
    (local.set $b (call $arg (i32.const 3)))
    (local.set $c (call $arg (i32.const 4)))
    ;; 時計の購読: 単調時計（id 1）
    (i32.store (i32.const 64) (i32.const 1))
    ;; c: 作っては待つ
    (if (i32.eq (local.get $mode) (i32.const 99)) (then (call $churn (local.get $a) (local.get $b))))
    ;; f: 待たずに作り続ける
    (if (i32.eq (local.get $mode) (i32.const 102))
      (then (loop $l (drop (call $junk (local.get $a))) (br $l))))
    ;; l: 鎖を RAM の残りが捨てる配列 2 個分（と 1 回に足す分）になるまで伸ばしてから、作っては待つ。
    ;; 残りの RAM は前借りの単位（64 KiB）ずつ減るので、止めたときの残りは「2 個分 − 64 KiB」以上（1 個分より多い）
    (if (i32.eq (local.get $mode) (i32.const 108))
      (then
        (local.set $margin (i64.mul (i64.const 2) (i64.add (i64.const 64) (i64.mul (i64.const 16) (i64.extend_i32_u (local.get $a))))))
        (block $built
          (loop $g
            (br_if $built (i64.lt_u (call $remaining) (i64.add (local.get $margin) (i64.const 8192))))
            (call $grow (i32.const 64))
            (br $g)))
        (call $ready)
        (call $churn (local.get $a) (local.get $b))))
    ;; t: テーブルを伸ばしてから、作っては待つ
    (if (i32.eq (local.get $mode) (i32.const 116))
      (then
        (if (call $tables (local.get $a)) (then (call $exit (i32.const 3))))
        (call $ready)
        (call $churn (local.get $b) (local.get $c))))
    (call $exit (i32.const 2))))
