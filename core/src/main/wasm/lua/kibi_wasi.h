/*
 * Lua を WASI（wasm32-wasi）向けにビルドするための設定（#91）。
 * zig cc に -include で渡し、Lua のソースは書き換えない。
 *
 * WASI にはプロセスの生成も一時ファイルの名前づけもないので、
 * それを使う関数は「使えない」と返すようにする。
 */
#ifndef KIBI_WASI_H
#define KIBI_WASI_H

/* os.execute: シェルはない。引数なしなら false、コマンドを渡すと失敗を返す */
#define l_system(cmd) ((cmd) == NULL ? 0 : -1)

/* os.tmpname: 一時ファイルの名前は作れない（"unable to generate a unique filename" になる） */
#define LUA_TMPNAMBUFSIZE 32
#define lua_tmpnam(b, e) { (void)(b); e = -1; }

/*
 * 対話型の REPL（lua.c の doREPL。#96）。
 * - 引数なしで起動したとき、標準入力が端末なら REPL、そうでなければ標準入力をスクリプトとして読む。
 *   端末かどうかは wasi-libc の isatty（fd_fdstat_get の種類が CHARACTER_DEVICE）で見る
 * - 行編集と履歴はカーネルの TTY（canonical モード）が受け持つので、lua_readline は標準の fgets で読む。
 *   読む前に、キー待ちで切った端末のモードを戻す（#798。kibi_lua_tty.c。切っていなければ何もしない）
 * - 1行の上限は TTY の1行の上限（4095 バイト＋改行）にそろえる
 */
int isatty(int fd);
#define lua_stdin_is_tty() isatty(0)
#define LUA_MAXINPUT 4097
void kibi_lua_tty_restore(void);
#define lua_initreadline(L) ((void)L)
#define lua_readline(L, b, p)     ((void)L, kibi_lua_tty_restore(), fputs(p, stdout), fflush(stdout), fgets(b, LUA_MAXINPUT, stdin) != NULL)
#define lua_saveline(L, line) { (void)L; (void)line; }
#define lua_freeline(L, b) { (void)L; (void)b; }

/*
 * io.read・io.lines・file:read はどれも liolib.c の g_read を通り、その先頭で clearerr(f) を呼ぶ。
 * そこで、標準入力なら、キー待ちで切った端末のモードを戻してから読ませる（#798。kibi_lua_tty.c）。
 * stdio.h の clearerr の宣言もこのマクロで kibi_lua_before_read の宣言になる。
 * kibi_lua_tty.c を入れないビルド（poc/wait-point-save）は KIBI_LUA_NO_KEY_TTY を定義して外す
 */
#ifndef KIBI_LUA_NO_KEY_TTY
#define clearerr(f) kibi_lua_before_read(f)
/*
 * 引数なしの dofile()・loadfile() は、lauxlib.c の luaL_loadfilex が標準入力を getc・fread で直接読み、g_read を通らない。
 * その最初の読み取りが getc（skipBOM）なので、getc も同じように包み、標準入力なら戻してから読ませる（#798）。
 * stdio.h の getc の宣言もこのマクロで kibi_lua_getc の宣言になる
 */
#define getc(f) kibi_lua_getc(f)
#endif

/*
 * io.popen は LUA_USE_POSIX を定義しないので、Lua 標準の "'popen' not supported" になる。
 * package.loadlib・C のモジュールは LUA_USE_DLOPEN を定義しないので使えない。
 * io.tmpfile は kibi_wasi.c で失敗を返す。
 */

/*
 * RAM の上限で "not enough memory" にする（#409。#370 で決定。努力目標）。
 * RAM は、プログラムの初期データと、初めて書き込んだ 4 KiB の区画の数で数え、上限を超える書き込みはトラップになる（#407・#1265）。
 * Lua の既定のアロケーター（lauxlib.c の l_alloc）が呼ぶ realloc・free を、書く前に kibi:computer/memory の commit で
 * 数えさせる包み（kibi_wasi.c）に差し替える。包みが NULL を返すと、Lua は緊急の GC をしてやり直し、
 * それでもだめなら "not enough memory" のエラーにする（pcall で受けられる）。
 */
#include <stddef.h>
void *kibi_lua_realloc(void *ptr, size_t size);
void kibi_lua_free(void *ptr);
#define realloc(p, n) kibi_lua_realloc(p, n)
#define free(p) kibi_lua_free(p)

/* 新しく数える区画があるときに、数えた後に残す分（kibi_wasi.c の kibi_lua_realloc） */
#define KIBI_LUA_KEEP (16 * 1024)
/*
 * 残りが KIBI_LUA_KEEP + KIBI_LUA_STACK_GUARD より少ないとき、kibi_lua_realloc が確保の前に先に数える C のスタックの深さ
 * （今のスタックポインターから下）。#729 の再現では、上限の近くで初めて書いたスタックが、スタックの上端から 8〜12 KiB の所だった。
 * 確保する所より深く呼ぶ道（pull → take → convert）の分を足す
 */
#define KIBI_LUA_STACK_GUARD (16 * 1024)

#endif
