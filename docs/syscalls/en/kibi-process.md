---
title: kibi:process
description: Spawning, waiting for, and signalling processes; process groups; the kernel working directory; the process list.
---

The `process` interface of `kibi:process@0.1.0` creates, waits for, and stops child processes, and handles the kernel working directory (cwd) and the list of the machine's processes. There is no fork. A child is created from an executable in the VFS, and its arguments, environment, cwd, and fds are decided once, at creation.

```wit
// kibi-process/process.wit
package kibi:process@0.1.0;
interface process {
    use kibi:kernel/types@0.1.0.{error-code};
    enum signal {
        interrupt,
        quit,
        terminate,
        kill,
        hangup,
        stop,
        continue,
        user1,
        user2,
    }
    variant exit-status {
        exited(u32),
        killed(option<signal>),
        crashed,
    }
    variant process-state {
        starting,
        running,
        waiting,
        finished(exit-status),
        stopped,
    }
    record process-info {
        pid: u32,
        parent-pid: u32,
        state: process-state,
        args: list<string>,
        group: u32,
    }
    variant fd-source {
        parent(u32),
        closed,
    }
    record fd-assign {
        fd: u32,
        source: fd-source,
    }
    variant spawn-group {
        inherit,
        new-group,
        new-foreground(u32),
        join(u32),
    }
    record spawn-options {
        args: list<string>,
        env: option<list<tuple<string, string>>>,
        cwd: option<string>,
        fds: list<fd-assign>,
        group: spawn-group,
    }
    resource process {
        spawn: static func(path: string, options: spawn-options) -> result<process, error-code>;
        pid: func() -> u32;
        status: func() -> result<option<exit-status>, error-code>;
        kill: func(sig: signal) -> result<_, error-code>;
    }
    kill-pid: func(pid: u32, sig: signal) -> result<_, error-code>;
    kill-group: func(group: u32, sig: signal) -> result<_, error-code>;
    new-group: func() -> u32;
    list-processes: func() -> list<process-info>;
    self-pid: func() -> u32;
    parent-pid: func() -> u32;
    set-signal-ignored: func(sig: signal, ignored: bool) -> result<_, error-code>;
    get-cwd: func() -> string;
    set-cwd: func(path: string) -> result<_, error-code>;
}
```

## Behavior

### spawn

- `path` is an executable in the VFS. A relative path starts from the calling process's kernel cwd. `PATH` is not searched (that is the shell's job)
- This **import may block**: it waits until the executable is loaded (compiled). The loaded result of the same program is shared across the server, so later spawns may finish at once
- The child's ABI is decided by the executable's form, not by the parent. The load-time rejections are the same as in [WASI p1](./wasi-p1.md#what-is-rejected-at-load-time), and errors such as `no-exec` are returned as is
- The child's handle is put into the caller's fd table with the read right. If the table is full, the child is not created and `mfile` is returned; if the machine's number of processes is at its limit, `nfile`
- If `args` is empty, argv is the single string `path`
- If `env` is `none`, the parent's environment is used; if `some`, exactly that list is used, in order
- If `cwd` is `none`, the parent's kernel cwd is used (not the value after libc's `chdir`)
- `fds`: fds 0, 1, and 2 are inherited from the parent's same fds unless listed. Fds 3 and up are passed only if listed. Preopen directories must be listed explicitly too (the child's preopens should be contiguous from fd 3). `closed` leaves the fd unassigned
- `group`: the [process group](#process-groups) the child is put in. Normally pass `inherit` (the same as the parent)

### status and waiting

- `status` returns how the child ended without waiting (`none` if it has not ended). When the parent receives `some`, the child is reaped. After reaping, the same handle keeps returning the same value
- To wait for a child to end, wait on its handle with `FD_READ` in `poll_oneoff`. `FD_WRITE` returns `bad-descriptor`, and `fd_read` returns `invalid`
- Only the parent reaps. Other processes that were given the fd do not
- When the parent closes its last handle to a child, the child loses its parent (if it has already ended, it is reaped at once)

### Exit codes

When an `exit-status` is turned into a single integer from 0 to 255 (the shell's `$?`), the standard OS (`kibi.cli.exitCode`) maps it as follows (#1196, addendum to ADR 0046). Signals are 128 + number (the "number" in the table is the POSIX signal number, not the discriminant of the `signal` type described under "Signals" below, where `interrupt` = 0 and so on).

| How it ended | `exit-status` | Exit code | Line from the standard OS's interactive `sh` |
| --- | --- | --- | --- |
| Ended normally (`proc_exit`, returning from `main`) | `exited(n)` | Low 8 bits of `n` (`exit(256)` is 0) | None |
| `memory.grow` was refused and it exited with a nonzero code itself | `exited(n)` | Same as above | None (the kernel prints a line with the reason) |
| Trap (`unreachable`, out-of-bounds access, and so on) | `crashed` | 139 | `sh: crashed (exit 139)` |
| Out of memory (a write over the RAM limit, the instance cannot be created) | `crashed` | 139 | `sh: crashed (exit 139)` |
| `interrupt` (Ctrl+C, number 2) | `killed(some(interrupt))` | 130 | None |
| `quit` (Ctrl+\, number 3) | `killed(some(quit))` | 131 | `sh: quit by SIGQUIT (exit 131)` |
| `kill` (number 9) | `killed(some(kill))` | 137 | `sh: killed by SIGKILL (exit 137)` |
| `terminate` (number 15) | `killed(some(terminate))` | 143 | `sh: terminated by SIGTERM (exit 143)` |
| The machine was stopped or restarted | `killed(none)` | 137 | `sh: killed (exit 137)` |

- Fuel does not end a process. A process that has run out of fuel waits for the next refill and continues. Stop a computation that does not end with a signal (`kill`, `terminate`)
- `crashed` carries no reason (a trap and running out of memory cannot be told apart). The reason is given by the line the kernel writes to the console, `kibi: <name> (pid <n>) crashed: <reason>`
- The interactive `sh` prints the line only for foreground commands (simple commands, pipelines). `( one-external-program )` is started directly with the parentheses removed, so a line is printed for that program. Inside a subshell that runs in a child `sh`, such as `( a; b )`, nothing is printed because the inner `sh` is not interactive, and the outer `sh` sees `exited(n)` with the inner exit code. For a pipeline it prints one line only: for the last stage if it ended abnormally, otherwise for the first stage that did. It prints nothing for background jobs (they get the `[n] Exit 143  cmd` notice), command substitutions, or a non-interactive `sh` (`sh -c`, scripts)

### Signals

- Signals have no handlers; the only effects are "ignored" or "stop". `kill` cannot be ignored
- `kill` and `kill-pid` do not wait. Learn that the process stopped from `status` or `poll_oneoff`. Sending a signal to yourself that stops you stops you right away
- When `kill` or `kill-pid` stops its target, it costs fuel for the target's children (provisional) on top of the base fuel
- Delivered, ignored, and already ended all count as success. A missing target returns `no-such-process`; init returns `not-permitted`
- `kill` on a handle succeeds without sending anything if the handle's child is gone (its pid was reused by another process)
- `set-signal-ignored` is not inherited by children
- `hangup`, `stop`, `continue`, `user1`, and `user2` are reserved numbers only. Sending them (to any target) or passing them to `set-signal-ignored` returns `not-supported`

### Process groups

A process group is a set of programs started together. Every process is in exactly one group. The terminal (`tty` in [kibi:io](./kibi-io.md)) belongs to the foreground group, and Ctrl+C and Ctrl+\ reach everyone in it. There are no sessions.

- A group's number is the pid of its leader. It does not change when the leader ends first or when a member loses its parent. While at least one unreaped process (including zombies) is in the group, its number is not used for a new pid
- `spawn-options.group` decides which group the child is put in
  - `inherit`: the parent's group
  - `new-group`: a new group led by the child. The foreground does not change
  - `new-foreground(fd)`: a new group led by the child, which becomes the foreground of the terminal at the parent's fd. The foreground moves before the child starts running, so the child's first `set-mode` is not refused
  - `join(group)`: the group with that number
- `new-group` moves the caller to a new group that it leads and returns the number (its own pid). If it already leads a group, nothing changes. The foreground does not change
- `kill-group` sends a signal to everyone in the group at once. It succeeds even if everyone ignores the signal or only zombies are left. 0, 2^31 or more, and a number nobody is in return `no-such-process`. init is skipped; if only init is in the group, `not-permitted`
- `kill-group` costs fuel for the processes on the machine and for the children of the processes it stops (provisional) on top of the base fuel

### Working directory

- `get-cwd` and `set-cwd` read and change the kernel cwd. It is the default `cwd` for children and the base of relative paths
- p1's `PWD` ([WASI p1](./wasi-p1.md#working-directory)) and p2's `PWD` in `get-environment` and `initial-cwd` ([WASI p2 and p3](./p2-p3.md)) keep their first values. libc's `chdir` and `set-cwd` are separate, so call both to keep them in step

### list-processes

- Returns every process on the machine (yourself, ended processes not yet reaped, orphaned zombies) in ascending pid order. It does not wait and can be called inside `cabi_realloc`. The result is a snapshot at the time of the call
- `process-state`: `starting` while loading, `running` when runnable or running (including waiting for fuel), `waiting` when waiting for events and so on, `finished` when ended and not yet reaped. `stopped` is a reserved number and is not returned yet
- `group` is the process group number
- `args` holds argv from the start, up to 16 entries and 255 bytes of UTF-8 in total (provisional). An entry that does not fit is cut at a UTF-8 character boundary, put in, and the list stops there. An entry that would become empty is not put in. There is no mark that something was cut

## p1 imports

Module: `kibi:process/process@0.1.0`

<!-- check:imports kibi:process/process@0.1.0 -->
| Function | Core type | cabi_realloc | Blocks |
| --- | --- | --- | --- |
| `[static]process.spawn` | `(path_ptr: i32, path_len: i32, args_ptr: i32, args_len: i32, env_is_some: i32, env_ptr: i32, env_len: i32, cwd_is_some: i32, cwd_ptr: i32, cwd_len: i32, fds_ptr: i32, fds_len: i32, group_disc: i32, group_val: i32, ret_ptr: i32) -> ()` | — | may block |
| `[method]process.pid` | `(self: i32) -> i32` | — | — |
| `[method]process.status` | `(self: i32, ret_ptr: i32) -> ()` | — | — |
| `[method]process.kill` | `(self: i32, sig: i32, ret_ptr: i32) -> ()` | — | — |
| `[resource-drop]process` | `(self: i32) -> ()` | — | — |
| `kill-pid` | `(pid: i32, sig: i32, ret_ptr: i32) -> ()` | — | — |
| `kill-group` | `(group: i32, sig: i32, ret_ptr: i32) -> ()` | — | — |
| `new-group` | `() -> i32` | — | — |
| `list-processes` | `(ret_ptr: i32) -> ()` | required | — |
| `self-pid` | `() -> i32` | — | — |
| `parent-pid` | `() -> i32` | — | — |
| `set-signal-ignored` | `(sig: i32, ignored: i32, ret_ptr: i32) -> ()` | — | — |
| `get-cwd` | `(ret_ptr: i32) -> ()` | required | — |
| `set-cwd` | `(path_ptr: i32, path_len: i32, ret_ptr: i32) -> ()` | — | — |
<!-- /check -->

Passing an invalid handle to `[method]process.pid` or `[resource-drop]process` traps. `status` and `kill` return `bad-descriptor`. `kill` checks `sig` first, so if both the `sig` discriminant and the handle are invalid, it returns `invalid`. `kill-pid` and `kill-group` also check `sig` first.

## Memory layout

| Type | Layout | Size / align |
| --- | --- | --- |
| `string`, `list<T>` | `ptr @0`, `len @4` | 8 / 4 |
| `tuple<string, string>` (an `env` element) | Name `ptr @0`, `len @4`; value `ptr @8`, `len @12` | 16 / 4 |
| `fd-assign` | `fd: u32 @0`, the `source` discriminant `u8 @4` (`parent` = 0, `closed` = 1), the `parent` fd `u32 @8` | 12 / 4 |
| `result<process, error-code>` | Discriminant `u8 @0`; if ok, the handle `u32 @4`; if err, `u8 @4` | 8 / 4 |
| `result<_, error-code>` | Discriminant `u8 @0`; if err, `u8 @1` | 2 / 1 |
| `exit-status` | Discriminant `u8 @0` (`exited` = 0, `killed` = 1, `crashed` = 2); for `exited`, `u32 @4`; for `killed`, the `option` discriminant `u8 @4` and the `signal` `u8 @5` | 8 / 4 |
| `result<option<exit-status>, error-code>` | Discriminant `u8 @0`. If ok, the `option` discriminant `u8 @4` and `exit-status @8`; if err, `u8 @4` | 16 / 4 |
| `process-state` | Discriminant `u8 @0` (`starting` = 0, `running` = 1, `waiting` = 2, `finished` = 3, `stopped` = 4); for `finished`, `exit-status @4` | 12 / 4 |
| `process-info` | `pid @0`, `parent-pid @4`, `state @8`, `args @20`, `group @28` | 32 / 4 |

The `signal` discriminants are `interrupt` = 0, `quit` = 1, `terminate` = 2, `kill` = 3, `hangup` = 4, `stop` = 5, `continue` = 6, `user1` = 7, `user2` = 8. The `spawn-group` discriminants are `inherit` = 0, `new-group` = 1, `new-foreground` = 2, `join` = 3, passed in `group_disc` of `spawn`. `group_val` is the fd of `new-foreground` or the number of `join` (not read otherwise).

## spawn argument checks

Checked in parameter order (`path` → `args` → `env` → `cwd` → `fds` → `group`); the first match is returned.

| Condition | Result |
| --- | --- |
| `path` or `cwd` over 4096 bytes | `name-too-long` |
| The array ptr of `args`, `env`, or `fds` not aligned to 4 (even with length 0; `env` is not checked when `none`) | Trap |
| Over 4096 `args` or 4096 `env` pairs (provisional; before reading the elements) | `too-big` |
| The strings' total over the limit (provisional; before reading the contents) | `too-big` |
| Over 256 `fds` (provisional) | `invalid` |
| A string that is not UTF-8, an invalid `option` or `fd-source` discriminant, a duplicate fd in `fds` | `invalid` |
| An argument location outside the linear memory | `fault` |
| An invalid `group` discriminant | `invalid` |
| The fd of `new-foreground` is 2^31 or more | `bad-descriptor` |
| The number of `join` is 0 or 2^31 or more | `no-such-process` |
| A NUL in an `args` or `env` string, or an `env` name that is empty or contains `=` | `invalid` |
| An `fd` or a `parent` fd in `fds` of 2^31 or more | `bad-descriptor` |
| The executable is missing, not a regular file, or not in a runnable form, or a shebang was followed more than 4 times | `no-entry`, `access`, `no-exec`, `loop`, and so on |
| The number of loads in progress and waiting is at the limit for this machine or for the same owner (provisional) | `again` |
| The total size of the executables being loaded or waiting to load would go over the limit for this machine, for the same owner, or for the whole server (provisional) | `again` |
| The total size of the files of the programs running on this machine would go over the limit (32 MiB; provisional). The same content counts once, and the programs of the standard OS do not count | `again` |
| `cwd` missing or not a directory | `no-entry`, `not-directory` |
| `path` or `cwd` more than 128 levels deep inside a disk (also for `set-cwd`) | `name-too-long` |
| The parent's working directory changed while the executable was loading (when `cwd` or a preopen in `fds` is given) | `again` |
| An `fd` in `fds` of 256 or more (only 0 to 2 and 3 to 255 can be given), or a `parent` fd that is not open | `bad-descriptor` |
| The fd of `new-foreground` is not open or not a TTY (checked after loading) | `bad-descriptor`, `no-tty` |
| Nobody is in the group of `join` (checked after loading) | `no-such-process` |

`again` is a temporary failure. Wait a little and retry the same `spawn`.

A `signal` discriminant from 4 to 8 returns `not-supported`, one outside 0 to 8 returns `invalid`, and passing `kill` to `set-signal-ignored` returns `invalid`. `set-cwd` returns `no-entry` for a missing path and `not-directory` for something that is not a directory.

This order may differ in the Component Model layer ([Common rules](./kibi-abi.md#errors)).
