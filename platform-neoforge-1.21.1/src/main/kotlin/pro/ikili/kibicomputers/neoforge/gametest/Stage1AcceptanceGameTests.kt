package pro.ikili.kibicomputers.neoforge.gametest

import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.Blocks
import net.neoforged.neoforge.gametest.GameTestHolder
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate
import pro.ikili.kibicomputers.core.KiBiComputers
import pro.ikili.kibicomputers.core.computer.CaseTier
import pro.ikili.kibicomputers.core.computer.ComputerError
import pro.ikili.kibicomputers.core.computer.ComputerStatus
import pro.ikili.kibicomputers.core.computer.PartKind
import pro.ikili.kibicomputers.core.computer.PartTier
import pro.ikili.kibicomputers.core.display.ScreenTier
import pro.ikili.kibicomputers.core.input.Key
import pro.ikili.kibicomputers.core.input.KeyModifiers
import pro.ikili.kibicomputers.core.input.KeyboardEvent
import pro.ikili.kibicomputers.core.input.KeyboardEventCodec
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.neoforge.computer.CaseBlockEntity
import pro.ikili.kibicomputers.neoforge.computer.DiskItem
import pro.ikili.kibicomputers.neoforge.computer.WorldDisks
import pro.ikili.kibicomputers.neoforge.input.KeyboardInputPayload
import pro.ikili.kibicomputers.neoforge.input.KeyboardSessions
import pro.ikili.kibicomputers.neoforge.registry.KiBiBlocks
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * ステージ1の受け入れのシナリオ（設計書 `docs/design/stage1-basic-os.md` の 7 節の S1〜S16）の GameTest（#1205）。
 *
 * ここのテストと、下の表で対応付けたテストは、クリエイティブでない最小の構成で動かす: BASIC のケース（S7 だけは、ディスクを
 * 2 枚挿すので ADVANCED）、ティア 1 の HDD、ティア 1 の画面（単色の 50x16）、キーボード。CPU・RAM にはまだ正式なティアの
 * アイテムがない（#122・#123）ので、鉄インゴットで代える。燃料と RAM はコンフィグの部品なしの値になり、その既定はティア 1 と同じ。
 * 起動部品は挿さっているとみなす（#125）。例外は S10 と、S1 の部品が足りないときの分で、HDD のスロットにも鉄インゴットを入れる
 * （画面は単色）。
 *
 * 対応表（このファイルにないものは、そのシナリオに足りる既存のテスト）:
 *
 * | # | シナリオ | テスト |
 * | --- | --- | --- |
 * | S1 | 電源を入れるとプロンプトが出る。部品が足りなければ理由を出す | [StandardOsGameTests.shellWritesHomeOnDiskAndKeepsItAcrossPowerCycles]、[TestComputerGameTests.missingPartsAreShownOnScreenAndInGui] |
 * | S2 | `/home/etc/inittab` と `~/.profile` が次の起動で効く | [StandardOsGameTests.userSettingsOnHomeTakeEffectAndBrokenInittabFallsBack] |
 * | S3 | 壊した inittab から救出する | #1334 で行う（`shell` の行がないときに `/etc/inittab` で起こすことは、S2 のテストが確かめる） |
 * | S4 | nano・vi で保存し、`cp`・`mv`・`rm -r`・`find` を使う | [s4EditorsAndFileCommands] |
 * | S5 | ディスクがいっぱいでも、保存と `cp` が元を壊さない | [s5FullDiskKeepsOriginals] |
 * | S6 | パイプ・リダイレクト・ヒアドキュメント・`#!` | [s6PipesRedirectsHeredocsAndScripts] |
 * | S7 | ディスクを挿して `/mnt` に写し、抜く。`/home` の元を抜くと止まる | [s7InsertedDiskIsMountedCopiedToAndRemoved] |
 * | S8 | Lua でキーとタイマーのイベントを待つ | [s8LuaWaitsForTimerAndKeyEvents] |
 * | S9 | nano の編集中・Lua の待ち中に保存して入り直す | [s9NanoContinuesAfterRestore]、[MachineRestoreGameTests.restoresALuaProgramWaitingInParallel] |
 * | S10 | 異常終了の後に開き直す | `CrashRestartGameTests`（`runCrashRestartTestServer`。#1264） |
 * | S11 | raw にしたプログラムを殺しても、次のコマンドが cooked で行を読む | [s11ScriptReadsCookedAfterRawChildIsKilled]（Lua から起こした子の分は #1252） |
 * | S12 | SIGINT を無視する後ろの計算を `kill -9` で止める。メモリ不足で落ちる | [s12IgnoringLoopIsKilledAndOutOfMemoryIsReported] |
 * | S13 | `man intro`・`man ls`（日英） | [s13ManualFollowsThePlayersLanguage] |
 * | S14 | `reboot`・`shutdown`・`lsdev`・`devcall` | [StandardOsGameTests.guestShutdownTurnsCaseOffButRebootKeepsRunning]、[StandardOsGameTests.shellListsAndCallsAdjacentDevices]、[s14DevcallBeepsTheInternalSpeaker] |
 * | S15 | 2 人が同じ画面を見て、入力は 1 人だけ | [s15TwoPlayersSeeOneScreenAndOnlyOneTypes] |
 * | S16 | MOD の版を変えて開く | 互換の番号の話なので #1320 で行う |
 *
 * 1.20.1 にはまだコンピューターのブロックがないので、今ある範囲は `forge.gametest` のランタイムの確かめ（`lua.wasm` の読み込みと
 * コンパイルなど）まで。シナリオは移植（#224）で足す。
 */
@GameTestHolder(KiBiComputers.MOD_ID)
@PrefixGameTestTemplate(false)
object Stage1AcceptanceGameTests {
    /** コマンドを何回も打ち、エディタなどのモジュールを初めて読み込むので、長くとる */
    private const val TIMEOUT_TICKS = 24_000

    private val ENTER = KeyboardEvent.KeyDown(Key.ENTER, 0, false)

    private fun ctrl(key: Key) = KeyboardEvent.KeyDown(key, KeyModifiers.CONTROL, false)

    /** 画面の下の、空のプロンプトで待っている */
    private fun atPrompt(text: List<String>): Boolean = text.lastOrNull { it.isNotEmpty() } == "$"

    /** キーボードで打って画面を待つ段を、シーケンスに順に足す */
    private class Steps(private val helper: GameTestHelper, val rig: StandardOsGameTests.Rig) {
        /** 画面を見る台。復元で置き直したら差し替える */
        var case: CaseBlockEntity = rig.case
        val sequence = helper.startSequence()
        private var commands = 0

        /** 今の [case] の HDD（`/home`）の、ワールドの中のディレクトリ。置き直した元のケースには、もうディスクがない */
        val home: Path get() = StandardOsGameTests.homeDirectory(helper, case)

        fun screen(): List<String> {
            val screen = case.wiring.connectedScreen
            helper.assertTrue(screen != null, "the screen should be connected: ${case.computer}")
            return StandardOsGameTests.lines(screen!!.text)
        }

        fun then(action: () -> Unit): Steps {
            sequence.thenExecute(Runnable { action() })
            return this
        }

        fun await(what: String, condition: (List<String>) -> Boolean): Steps {
            sequence.thenWaitUntil(
                Runnable {
                    val text = screen()
                    helper.assertTrue(case.wiring.bootFailure == null, "boot should not fail but was ${case.wiring.bootFailure}: $text")
                    helper.assertTrue(condition(text), "$what: $text")
                },
            )
            return this
        }

        fun prompt(): Steps = await("the shell prompt should be shown", ::atPrompt)

        fun shows(line: String): Steps = await("the screen should show the line '$line'") { line in it }

        fun contains(part: String): Steps = await("the screen should contain '$part'") { text -> text.any { part in it } }

        fun key(event: KeyboardEvent): Steps = then {
            for (packet in KeyboardEventCodec.encode(listOf(event))) {
                helper.assertTrue(rig.keyboard.receive(UUID(0, 1), packet) == 1, "keyboard should accept $event")
            }
        }

        /** vi の挿入モードを Esc で抜ける */
        fun leaveInsertMode(): Steps = key(KeyboardEvent.KeyDown(Key.ESCAPE, 0, false))
            .await("vi should leave the insert mode") { text -> text.none { "-- INSERT --" in it } }

        /** 1 行打つ（Enter まで） */
        fun type(line: String): Steps = then { StandardOsGameTests.typeLine(helper, rig.keyboard, line) }

        /** 画面を消してから [line] を実行させる。終わりは待たない */
        fun run(line: String): Steps = type("clear; $line")

        /** [line] を実行し、終わって次のプロンプトが出るまで待つ。画面には [expected] の行がそろう */
        fun command(line: String, vararg expected: String): Steps = command({ line }, { expected.toList() })

        /** [command] の、打つときに値が決まる形 */
        fun command(line: () -> String, expected: () -> List<String>): Steps {
            val marker = "end${++commands}"
            then { StandardOsGameTests.typeLine(helper, rig.keyboard, "clear; ${line()}; echo $marker") }
            return await("the command should finish with its output") { text ->
                atPrompt(text) && marker in text && expected().all { it in text }
            }
        }

        fun finish() {
            then {
                case.pressPowerButton()
                helper.setBlock(StandardOsGameTests.CASE, Blocks.AIR)
            }
            sequence.thenSucceed()
        }
    }

    /** 最小の構成の台を置いて電源を入れ、プロンプトを待つところから始める */
    private fun boot(helper: GameTestHelper, caseTier: CaseTier = CaseTier.BASIC, player: ServerPlayer? = null): Steps =
        Steps(helper, StandardOsGameTests.placeComputer(helper, caseTier, ScreenTier.MONOCHROME, player)).prompt()

    /** S4: nano と vi でファイルを作って保存し、`cp`・`mv`・`rm -r`・`find` の結果が HDD に残る */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = TIMEOUT_TICKS)
    fun s4EditorsAndFileCommands(helper: GameTestHelper) {
        val steps = boot(helper)
        steps.command("mkdir /home/d; cd /home/d")
            .run("nano a").contains("[ New File ]")
            .key(KeyboardEvent.Text("hello nano")).shows("hello nano")
            .key(ctrl(Key.O)).contains("File Name to Write: a")
            .key(ENTER).contains("Wrote 1 line")
            .key(ctrl(Key.X)).prompt()
            .run("vi b").contains("\"b\" [New]")
            .key(KeyboardEvent.Text("i")).contains("-- INSERT --")
            .key(KeyboardEvent.Text("hello vi")).shows("hello vi")
            .leaveInsertMode()
            .type(":wq").prompt()
            .command(
                "cp a c; mv b e; mkdir -p s/t; echo x > s/t/f; rm -r s; find /home/d",
                "/home/d",
                "/home/d/a",
                "/home/d/c",
                "/home/d/e",
            )
            .then {
                val dir = steps.home.resolve("d")
                val names = Files.list(dir).use { entries -> entries.map { it.fileName.toString() }.toList().sorted() }
                helper.assertTrue(names == listOf("a", "c", "e"), "the directory should hold a, c, e but had $names")
                for ((name, text) in listOf("a" to "hello nano", "c" to "hello nano", "e" to "hello vi")) {
                    val actual = Files.readString(dir.resolve(name))
                    helper.assertTrue(actual.trimEnd('\n') == text, "$name should hold '$text' but held '$actual'")
                }
            }
            .finish()
    }

    /** S5: ディスクがいっぱいのときの nano・vi の保存と `cp` は、エラーを出し、元のファイルを変えない */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = TIMEOUT_TICKS)
    fun s5FullDiskKeepsOriginals(helper: GameTestHelper) {
        val steps = boot(helper)
        fun assertOriginal() {
            val actual = Files.readString(steps.home.resolve("o"))
            helper.assertTrue(actual == "original\n", "the original should be kept but was '$actual'")
        }
        steps.command("cd /home; echo original > o; yes > fill")
            .run("nano o").contains("[ Read 1 line ]")
            .key(KeyboardEvent.Text("more ")).shows("more original")
            .key(ctrl(Key.O)).contains("File Name to Write: o")
            .key(ENTER).contains("Error writing o: No space left on device")
            .then(::assertOriginal)
            .key(ctrl(Key.X)).contains("Save modified buffer?")
            .key(KeyboardEvent.Text("n")).prompt()
            .run("vi o").contains("\"o\" 1L, 9B")
            .key(KeyboardEvent.Text("imore ")).shows("more original")
            .leaveInsertMode()
            .type(":wq").contains("Error writing o: No space left on device")
            .then(::assertOriginal)
            .type(":q!").prompt()
            .command("cp o p; echo rc=\$?; cat o", "cp: /home/p: No space left on device", "rc=1", "original")
            .then {
                assertOriginal()
                helper.assertTrue(!Files.exists(steps.home.resolve("p")), "the copy should not be created")
            }
            .finish()
    }

    /** S6: パイプ・リダイレクト・ヒアドキュメント・`#!` のスクリプトの、出力と終了コード */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = TIMEOUT_TICKS)
    fun s6PipesRedirectsHeredocsAndScripts(helper: GameTestHelper) {
        val steps = boot(helper)
        steps.command("cd /home; printf 'b\\na\\nc\\n' > f; sort f | head -n 2 >> g; cat < g; echo st=\$?", "a", "b", "st=0")
            .command(
                "false | true; echo p=\$?; true | false; echo q=\$?; cat nope 2> err; echo e=\$?; cat err",
                "p=0",
                "q=1",
                "e=1",
                "cat: nope: No such file or directory",
            )
            .then {
                Files.writeString(steps.home.resolve("s.sh"), "#!/bin/sh\ncat <<EOF | tr a-z A-Z\narg=\$1 sum=\$((2+3))\nEOF\nexit 7\n")
            }
            .command("./s.sh hi; echo rc=\$?", "ARG=HI SUM=5", "rc=7")
            .finish()
    }

    /**
     * S7: 動いている台にディスクを挿すと `disk-inserted` が届き、`/mnt` に写せる。抜くと `disk-removed` が届いて読めなくなる。
     * `/home` の元のディスクを抜くと、ほかのディスクが残っていても止まる
     */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = TIMEOUT_TICKS)
    fun s7InsertedDiskIsMountedCopiedToAndRemoved(helper: GameTestHelper) {
        val steps = boot(helper, CaseTier.ADVANCED)
        val case = steps.case
        val (firstSlot, secondSlot) = (0 until case.tier.slotCount).filter { case.tier.kindOf(it) == PartKind.STORAGE }
        val disk = ItemStack(KiBiBlocks.part(PartTier.TIER_1, PartKind.STORAGE))
        var id = ""
        var point = ""
        fun waitFor(event: String, mark: String) =
            "lua -e \"os.queueEvent('r') os.pullEvent('r') print('rd'..'y') local _, id, p = os.pullEvent('$event') print('$mark,'..p)\""
        steps.command("echo data > /home/a")
            .run(waitFor("disk-inserted", "in")).shows("rdy")
            .then {
                case.parts.setStackInSlot(secondSlot, disk)
                id = DiskItem.diskIdOf(case.parts.getStackInSlot(secondSlot))!!
            }
            .await("the inserted disk should be announced with its mount point") { text ->
                point = case.computer.machine!!.mountPointOfDisk(id).orEmpty()
                point.startsWith("/mnt/") && "in,$point" in text && atPrompt(text)
            }
            .command({ "cp /home/a $point/; cat $point/a; echo rc=\$?" }, { listOf("data", "rc=0") })
            .run(waitFor("disk-removed", "out")).shows("rdy")
            .then { case.parts.setStackInSlot(secondSlot, ItemStack.EMPTY) }
            .await("the removal should be announced") { text -> "out,$point" in text && atPrompt(text) }
            .command({ "cat $point/a; echo rc=\$?" }, { listOf("cat: $point/a: No such file or directory", "rc=1") })
            .then {
                val copied = WorldDisks.current!!.directoryOf(id)!!.resolve("a")
                helper.assertTrue(Files.readString(copied) == "data\n", "the copy should be on the removed disk")
                // 2 枚目を挿し直してから、/home の元の 1 枚目を抜く
                case.parts.setStackInSlot(secondSlot, disk)
                case.parts.setStackInSlot(firstSlot, ItemStack.EMPTY)
                helper.assertTrue(case.computer.status == ComputerStatus.ERROR, "pulling the home disk should stop the case: ${case.computer}")
                helper.assertTrue(case.computer.error == ComputerError.MISSING_PARTS, "the error should be missing parts: ${case.computer}")
                helper.assertTrue(case.computer.missingParts == listOf(PartKind.STORAGE), "missing: ${case.computer.missingParts}")
                helper.assertTrue(case.computer.machine == null, "the machine should be released")
                helper.setBlock(StandardOsGameTests.CASE, Blocks.AIR)
            }
        steps.sequence.thenSucceed()
    }

    /** S8: CC 互換の書き方の Lua で、タイマーとキーのイベントを待てる */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = TIMEOUT_TICKS)
    fun s8LuaWaitsForTimerAndKeyEvents(helper: GameTestHelper) {
        val script = "local t = os.startTimer(0.1) while true do local e, a = os.pullEvent() " +
            "if e == 'timer' and a == t then print('tm'..'r') " +
            "elseif e == 'key' and a == keys.q then print('ke'..'y') break end end"
        boot(helper)
            .run("lua -e \"$script\"").shows("tmr")
            .key(KeyboardEvent.KeyDown(Key.Q, 0, false))
            .await("lua should receive the key and end") { text -> "key" in text && atPrompt(text) }
            .finish()
    }

    /** S9: nano の編集中に保存して読み直すと、画面が描き直され、編集を続けて保存できる */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = TIMEOUT_TICKS)
    fun s9NanoContinuesAfterRestore(helper: GameTestHelper) {
        val steps = boot(helper)
        val save = ReadySave()
        steps.run("nano /home/n").contains("[ New File ]")
            .key(KeyboardEvent.Text("before")).shows("before")
        steps.sequence.thenWaitUntil(Runnable { saveWhenReady(helper, steps.rig.case, save) })
        steps.then {
            val tag: CompoundTag = save.take(helper)
            // 画面を置き直して、表示が空から始まるようにする（ワールドを読み込み直したときと同じ）
            val screen = helper.getBlockState(StandardOsGameTests.SCREEN)
            helper.setBlock(StandardOsGameTests.SCREEN, Blocks.AIR)
            helper.setBlock(StandardOsGameTests.SCREEN, screen)
            steps.case = MachineRestoreGameTests.reload(helper, tag)
        }
            .await("the restored nano should redraw without a key") { text ->
                steps.case.lastRestoreOutcome == RestoreOutcome.RESTORED && "before" in text && text.any { "nano" in it }
            }
            .key(KeyboardEvent.Text(" after")).shows("before after")
            .key(ctrl(Key.O)).contains("File Name to Write: /home/n")
            .key(ENTER).contains("Wrote 1 line")
            .key(ctrl(Key.X)).prompt()
            .then {
                val actual = Files.readString(steps.home.resolve("n"))
                helper.assertTrue(actual.trimEnd('\n') == "before after", "the edit should continue but saved '$actual'")
            }
            .finish()
    }

    /**
     * S11: スクリプトの中の nano（端末を raw にする）を殺しても、次の `read` は cooked で行を読む（Backspace が効き、打った字が見える）。
     * nano が画面を描いてから HDD に目印を作り、後ろのジョブがそれを見て殺す
     */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = TIMEOUT_TICKS)
    fun s11ScriptReadsCookedAfterRawChildIsKilled(helper: GameTestHelper) {
        val steps = boot(helper)
        steps.then {
            Files.writeString(
                steps.home.resolve("k.sh"),
                "(while [ ! -f /home/go ]; do sleep 0.1; done\n" +
                    "set -- \$(ps | grep 'nano /home/x' | grep -v grep)\n" +
                    "kill -9 \$1) &\n" +
                    "nano /home/x\ns=\$?\nclear\necho rc=\$s\nread line\necho \"got=\$line\"\n",
            )
        }
            .run("sh /home/k.sh").contains("[ New File ]")
            .then { Files.writeString(steps.home.resolve("go"), "") }
            .shows("rc=137")
            .key(KeyboardEvent.Text("abX"))
            .key(KeyboardEvent.KeyDown(Key.BACKSPACE, 0, false))
            .type("c")
            .await("read should get the edited line") { text -> "abc" in text && "got=abc" in text && atPrompt(text) }
            .finish()
    }

    /**
     * S12: SIGINT を無視して後ろで回り続ける計算は、Ctrl+C でも `kill -INT` でも止まらず、`kill -9` で止まって終了コードが出る。
     * 前景の子のシグナルと、メモリ不足で落ちるプログラムは、理由と終了コードが出る。
     *
     * 無視する計算は、入力をファイルから読む `sh -i`（会話的なシェルは SIGINT を無視する）の空のループ。ループの前に作る目印を
     * 待ってから、シグナルを送る。`kill -INT` で止まっていれば、後の `wait` の終了コードは 137 でなく 130 になる
     */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = TIMEOUT_TICKS)
    fun s12IgnoringLoopIsKilledAndOutOfMemoryIsReported(helper: GameTestHelper) {
        val steps = boot(helper)
        steps.then { Files.writeString(steps.home.resolve("loop.sh"), "echo up > /home/up\nwhile :; do :; done\n") }
            .run("sh -i < /home/loop.sh 2> /home/err &")
            .await("the job should start looping") { text ->
                atPrompt(text) && text.any { it.startsWith("[1] ") } && Files.exists(steps.home.resolve("up"))
            }
            .key(ctrl(Key.C)).await("Ctrl+C should give a new prompt") { text -> "$ ^C" in text && atPrompt(text) }
            .command("kill -INT %1; echo rc=\$?", "rc=0")
            .command("ps")
            .await("the job should survive SIGINT") { text -> text.any { it.endsWith("sh -i") } }
            .command("kill -9 %1; wait \$!; echo rc=\$?", "rc=137")
            .command("ps")
            .await("the job should be gone") { text -> text.none { it.endsWith("sh -i") } }
            .command("sh -c 'kill -9 \$\$'; echo rc=\$?", "sh: killed by SIGKILL (exit 137)", "rc=137")
            .command(
                "lua -e 'local t={} while true do t[#t+1]=string.rep(\"x\",1048576)..#t end'; echo rc=\$?",
                "lua: not enough memory",
                "rc=1",
            )
            .finish()
    }

    /** S13: 日本語のプレイヤーが電源を入れた台では `man` が日本語になり、`LANG` で英語に切り替わる。`man intro` に導線がある */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = TIMEOUT_TICKS)
    fun s13ManualFollowsThePlayersLanguage(helper: GameTestHelper) {
        boot(helper, player = BootLanguageGameTests.player(helper, "ja_jp"))
            .command("man ls | head -n 4", "名前", "    ls - ディレクトリの中身を一覧する")
            .command("LANG=C man ls | head -n 4", "NAME", "    ls - list directory contents")
            .command("man intro | head -n 4", "intro(7)", "    intro - 標準 OS の紹介")
            .command("LANG=C man intro | grep -c 'man name'", "1")
            .run("LANG=C man intro")
            .await("man should page the intro") { text -> "intro(7)" in text && text.any { it.startsWith("--More--") } }
            .key(KeyboardEvent.Text("q")).prompt()
            .finish()
    }

    /** S14 の残り: `lsdev` に内蔵スピーカーが出て、`devcall` で鳴らせる */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = TIMEOUT_TICKS)
    fun s14DevcallBeepsTheInternalSpeaker(helper: GameTestHelper) {
        boot(helper)
            .command("lsdev speaker | grep -c kibicomputers:speaker", "1")
            .command("devcall speaker beep 440 100; echo rc=\$?", "true", "rc=0")
            .finish()
    }

    /** S15: 2 人の画面は同じ中身になり、キーボードを使えるのは先に開いた 1 人だけ */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = TIMEOUT_TICKS)
    fun s15TwoPlayersSeeOneScreenAndOnlyOneTypes(helper: GameTestHelper) {
        val steps = boot(helper)
        val (first, firstView) = ScreenSyncGameTests.watcherAt(helper, ScreenTier.MONOCHROME, 2.0, screen = StandardOsGameTests.SCREEN)
        val (second, secondView) = ScreenSyncGameTests.watcherAt(helper, ScreenTier.MONOCHROME, -2.0, screen = StandardOsGameTests.SCREEN)
        ScreenSyncGameTests.whenTestEnds(helper) {
            for (player in listOf(first, second)) {
                KeyboardSessions.loggedOut(player)
                ScreenSyncGameTests.cleanUp(helper, player)
            }
        }
        steps.then {
            val keyboard = helper.absolutePos(StandardOsGameTests.KEYBOARD)
            val session = KeyboardSessions.open(first, keyboard, null)
            helper.assertTrue(session != null, "the first player should open the keyboard")
            helper.assertTrue(KeyboardSessions.open(second, keyboard, null) == null, "the second player should be refused")
            val events = listOf(KeyboardEvent.Text("echo s\$((10+5))"), ENTER)
            for (packet in KeyboardEventCodec.encode(events)) {
                val payload = KeyboardInputPayload(session!!.id, packet)
                helper.assertTrue(KeyboardSessions.receive(second, payload) == -1, "the second player's input should be rejected")
                helper.assertTrue(KeyboardSessions.receive(first, payload) == events.size, "the first player's input should be accepted")
            }
        }
            .await("the first player's command should run once") { text -> text.count { it == "s15" } == 1 && atPrompt(text) }
            .await("both players should see the same screen") { _ ->
                val screen = steps.rig.screen
                firstView.matches(screen) && secondView.matches(screen)
            }
            .finish()
    }
}
