package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** 自動保存を回して書く列（`AutosaveRotation`）のテスト（#81、ADR 0081）。予算 16、`autosaveQuiesceTicks` 4 */
class AutosaveRotationTest {
    private val config = MachineSaveConfig(autosaveWritesPerTick = 16, autosaveQuiesceTicks = 4)

    /** 偽の台: 止めてから [readyAfter] tick 経つと [settled]（READY か UNSAVEABLE）になり、書くと [writes] 回を返す */
    private class FakeMachine(
        val name: Int,
        val writes: Int = 1,
        val readyAfter: Int = 0,
        val failing: Boolean = false,
        val settled: SaveReadiness = SaveReadiness.READY,
    ) {
        var quiescedAt = -1
        var writtenAt = -1
        var writeCalls = 0
        var closedAt = -1
        override fun toString() = "M$name"
    }

    private class Target : AutosaveTarget<FakeMachine> {
        var now = 0
        val writesPerTick = ArrayList<Int>()
        val open = HashSet<FakeMachine>()

        override fun quiesce(machine: FakeMachine): QuiesceHandle {
            machine.quiescedAt = now
            open += machine
            return object : QuiesceHandle {
                override val readiness: SaveReadiness
                    get() = if (now - machine.quiescedAt >= machine.readyAfter) machine.settled else SaveReadiness.TRANSIENT

                override fun close() {
                    if (open.remove(machine)) machine.closedAt = now
                }
            }
        }

        override fun plannedWrites(machine: FakeMachine): Int = machine.writes

        override fun writeIfReady(machine: FakeMachine, handle: QuiesceHandle): Int {
            if (!handle.readiness.isCapturable) return AutosaveTarget.NOT_READY
            machine.writeCalls++
            machine.writtenAt = now
            return machine.writes
        }
    }

    /** 周期を一巡するまで回し、かかった tick 数を返す。毎 tick、止めている台の回数の合計が上限以下かも確かめる */
    private fun runCycle(
        rotation: AutosaveRotation<FakeMachine>,
        target: Target,
        machines: List<FakeMachine>,
        maxTicks: Int = 10_000,
        via: AutosaveTarget<FakeMachine> = target,
    ): Int {
        rotation.startCycle(machines)
        var ticks = 0
        while (!rotation.isCycleDone) {
            target.now++
            ticks++
            rotation.tick(via)
            target.writesPerTick += rotation.lastTickWrites
            assertTrue(rotation.quiescedWrites <= 64, "止めている台の回数の合計 ${rotation.quiescedWrites}")
            assertTrue(ticks < maxTicks, "一巡しない")
        }
        return ticks
    }

    @Test
    fun `2回目から相当 - 1000台・回数1は64 tickで一巡し、飛ばす台はない`() {
        val rotation = AutosaveRotation<FakeMachine>(config)
        val target = Target()
        val machines = List(1000) { FakeMachine(it) }
        val ticks = runCycle(rotation, target, machines)
        assertEquals((1000 + 15) / 16 + 1, ticks)
        assertEquals(0, rotation.skippedInCycle)
        assertEquals(1000, rotation.writtenInCycle)
        assertTrue(machines.all { it.writeCalls == 1 })
        assertTrue(machines.all { it.closedAt - it.quiescedAt <= 4 }, "止めてすぐ READY の台は 4 tick 以内に書く")
        assertTrue(target.writesPerTick.all { it <= 16 })
    }

    @Test
    fun `IDを振る初回相当 - 1000台・回数2は126 tickで一巡し、予算待ちのREADYの台を飛ばさない`() {
        val rotation = AutosaveRotation<FakeMachine>(config)
        val target = Target()
        val machines = List(1000) { FakeMachine(it, writes = 2) }
        val ticks = runCycle(rotation, target, machines)
        assertEquals((2000 + 15) / 16 + 1, ticks)
        assertEquals(0, rotation.skippedInCycle)
        assertTrue(machines.all { it.writeCalls == 1 })
        assertTrue(machines.all { it.closedAt - it.quiescedAt <= 4 })
    }

    @Test
    fun `回数1と2が混ざっても、1 tickの書き込みは予算+1以下、続くk tickの合計は16k+1以下`() {
        val rotation = AutosaveRotation<FakeMachine>(config)
        val target = Target()
        val machines = List(500) { FakeMachine(it, writes = if (it % 3 == 0) 2 else 1) }
        runCycle(rotation, target, machines)
        val w = target.writesPerTick
        assertTrue(w.all { it <= 17 }, "$w")
        for (start in w.indices) {
            var sum = 0
            for (k in 1..(w.size - start)) {
                sum += w[start + k - 1]
                assertTrue(sum <= 16 * k + 1, "tick $start から $k tick の合計 $sum")
            }
        }
        assertEquals(machines.sumOf { it.writes }, w.sum())
    }

    @Test
    fun `4 tick経ってもREADYにならない台は飛ばされ、次の周期の先頭に来る。3 tick目にREADYになった台は書かれる`() {
        val rotation = AutosaveRotation<FakeMachine>(config)
        val target = Target()
        val slow = FakeMachine(0, readyAfter = 3)
        val stuck = FakeMachine(1, readyAfter = 100)
        val others = List(5) { FakeMachine(it + 2) }
        runCycle(rotation, target, listOf(slow, stuck) + others)
        assertEquals(1, slow.writeCalls, "3 tick 目に READY になった台は書く")
        assertEquals(0, stuck.writeCalls)
        assertEquals(4, stuck.closedAt - stuck.quiescedAt, "4 tick 経って飛ばす")
        assertEquals(1, rotation.skippedInCycle)
        assertTrue(others.all { it.writeCalls == 1 }, "前の台が READY でなければ追い越す")

        // 次の周期の先頭に来る
        val order = ArrayList<FakeMachine>()
        val recording = object : AutosaveTarget<FakeMachine> by target {
            override fun quiesce(machine: FakeMachine): QuiesceHandle {
                order += machine
                return target.quiesce(machine)
            }
        }
        rotation.startCycle(listOf(slow) + others + listOf(stuck))
        target.now++
        rotation.tick(recording)
        assertEquals(stuck, order.first())
    }

    @Test
    fun `途中でremoveした台は書かず、止めていればハンドルを返す。失敗した台は書き直さない`() {
        val rotation = AutosaveRotation<FakeMachine>(config)
        val target = Target()
        val removedEarly = FakeMachine(0, readyAfter = 2)
        val removedPending = FakeMachine(1)
        val failing = FakeMachine(2)
        val failTarget = object : AutosaveTarget<FakeMachine> by target {
            override fun writeIfReady(machine: FakeMachine, handle: QuiesceHandle): Int {
                if (machine === failing) {
                    machine.writeCalls++
                    return 1
                }
                return target.writeIfReady(machine, handle)
            }
        }
        val pendingTail = List(100) { FakeMachine(it + 3) }
        rotation.startCycle(listOf(removedEarly, failing) + pendingTail + listOf(removedPending))
        target.now++
        rotation.tick(failTarget)
        val handle = rotation.remove(removedEarly)
        assertNotNull(handle, "止めていた台のハンドルを返す")
        assertTrue(removedEarly in target.open, "返したハンドルはまだ閉じない")
        handle!!.close()
        assertEquals(null, rotation.remove(removedPending), "止めていない台は null")
        while (!rotation.isCycleDone) {
            target.now++
            rotation.tick(failTarget)
        }
        assertEquals(0, removedEarly.writeCalls)
        assertEquals(0, removedPending.writeCalls)
        assertEquals(1, failing.writeCalls, "失敗の回数を返した台は、その周期では書き直さない")
        assertFalse(rotation.quiescedCount > 0)
    }

    @Test
    fun `書き込み待ちの上限（NO_CAPACITY）の台で抜け、その台と後ろは止めたまま次のtickに書く`() {
        val rotation = AutosaveRotation<FakeMachine>(MachineSaveConfig(autosaveWritesPerTick = 4, autosaveQuiesceTicks = 4))
        val target = Target()
        val machines = List(3) { FakeMachine(it) }
        var capacity = 1
        val calls = ArrayList<FakeMachine>()
        val limited = object : AutosaveTarget<FakeMachine> by target {
            override fun writeIfReady(machine: FakeMachine, handle: QuiesceHandle): Int {
                calls += machine
                if (!handle.readiness.isCapturable) return AutosaveTarget.NOT_READY
                if (capacity <= 0) return AutosaveTarget.NO_CAPACITY
                capacity--
                return target.writeIfReady(machine, handle)
            }
        }
        rotation.startCycle(machines)
        target.now++
        rotation.tick(limited) // 止めるだけ
        assertEquals(3, rotation.quiescedCount)
        target.now++
        rotation.tick(limited)
        assertEquals(listOf(machines[0], machines[1]), calls, "2 台目で抜け、3 台目は呼ばない")
        assertEquals(1, rotation.lastTickWrites, "予算は 1 台目の分だけ使う")
        assertEquals(1, rotation.writtenInCycle)
        assertEquals(2, rotation.quiescedCount, "2 台目・3 台目は止めたまま")
        assertTrue(machines[1] in target.open && machines[2] in target.open, "close しない")
        // 上限で待っている READY の台は、autosaveQuiesceTicks を過ぎても飛ばさない
        repeat(6) {
            target.now++
            rotation.tick(limited)
        }
        assertEquals(0, rotation.skippedInCycle)
        assertEquals(2, rotation.quiescedCount, "待っている間に止める台は増えない")
        // 余地ができたら 2 台目から書く
        calls.clear()
        capacity = 10
        target.now++
        rotation.tick(limited)
        assertEquals(listOf(machines[1], machines[2]), calls)
        assertTrue(rotation.isCycleDone)
        assertEquals(3, rotation.writtenInCycle)
    }

    @Test
    fun `周期の途中で設定を替えても、まだ書いていない台と次の周期に回す台を捨てない`() {
        val rotation = AutosaveRotation<FakeMachine>(MachineSaveConfig(autosaveWritesPerTick = 2, autosaveQuiesceTicks = 2))
        val target = Target()
        // M0 は READY にならず飛ばされて、次の周期の先頭に回る
        val stuck = FakeMachine(0, readyAfter = 1_000)
        val machines = listOf(stuck) + List(9) { FakeMachine(it + 1) }
        rotation.startCycle(machines)
        repeat(3) {
            target.now++
            rotation.tick(target)
        }
        assertEquals(1, rotation.skippedInCycle)
        val writtenBefore = rotation.writtenInCycle
        assertTrue(writtenBefore in 1 until 9, "周期の途中: $writtenBefore")
        assertFalse(rotation.isCycleDone)

        // 自動保存の列が使わない値だけ・使う値の両方を替える
        val next = MachineSaveConfig(autosaveWritesPerTick = 4, autosaveQuiesceTicks = 2, restoresPerTick = 3)
        rotation.reconfigure(next)
        assertEquals(next, rotation.config)
        assertEquals(writtenBefore, rotation.writtenInCycle, "数え口は残る")

        var ticks = 0
        while (!rotation.isCycleDone) {
            target.now++
            rotation.tick(target)
            assertTrue(rotation.lastTickWrites <= 4 + 1)
            assertTrue(++ticks < 100, "一巡しない")
        }
        assertTrue(machines.drop(1).all { it.writeCalls == 1 }, "まだ書いていなかった台も、この周期で書く")
        assertEquals(9, rotation.writtenInCycle)
        assertEquals(1, rotation.skippedInCycle)

        // 飛ばした台は次の周期の先頭に回る
        val order = ArrayList<FakeMachine>()
        val recording = object : AutosaveTarget<FakeMachine> by target {
            override fun quiesce(machine: FakeMachine): QuiesceHandle {
                order += machine
                return target.quiesce(machine)
            }
        }
        rotation.startCycle(machines.drop(1) + stuck)
        target.now++
        rotation.tick(recording)
        assertEquals(stuck, order.first())
    }

    /**
     * [target] を包み、取り出しを [AutosaveCapture] に通す相手（#1035・#1098。接続層の `writeIfReady` と同じ形）。
     * handle は包まない（[capture] が [CaptureAttempt.Transient] を返しても、handle は本物の判定のまま。窓は読み直しまでに閉じる）
     */
    private class CaptureTarget(val target: Target, val capture: (FakeMachine) -> CaptureAttempt<Int>) : AutosaveTarget<FakeMachine> by target {
        val transientAt = HashMap<FakeMachine, Int>()

        override fun writeIfReady(machine: FakeMachine, handle: QuiesceHandle): Int {
            if (!handle.readiness.isCapturable) return AutosaveTarget.NOT_READY
            return AutosaveCapture.writeOrNotReady { capture(machine) }
        }
    }

    /** [machine] を書いたことにして、その回数を返す */
    private fun Target.written(machine: FakeMachine): CaptureAttempt<Int> {
        machine.writeCalls++
        machine.writtenAt = now
        return CaptureAttempt.Captured(machine.writes)
    }

    @Test
    fun `READYを見た後の取り出しの時に一瞬TRANSIENTだった台は、同じ周期の次のtickに書かれる`() {
        val rotation = AutosaveRotation<FakeMachine>(config)
        val target = Target()
        val flaky = FakeMachine(0)
        val others = List(5) { FakeMachine(it + 1) }
        var windows = 0
        lateinit var wrapped: CaptureTarget
        wrapped = CaptureTarget(target) { machine ->
            if (machine === flaky && windows == 0) {
                // 取り出しの時に TRANSIENT（止めた後に起こされた待機点型の一瞬。#1020）: 写さない
                windows++
                wrapped.transientAt[machine] = target.now
                CaptureAttempt.Transient
            } else {
                target.written(machine)
            }
        }
        runCycle(rotation, target, listOf(flaky) + others, via = wrapped)
        assertEquals(1, windows)
        assertEquals(1, flaky.writeCalls, "窓に当たった台も同じ周期で書く")
        assertEquals(wrapped.transientAt.getValue(flaky) + 1, flaky.writtenAt, "次の tick に取り直す")
        assertEquals(6, rotation.writtenInCycle)
        assertEquals(0, rotation.skippedInCycle)
        assertTrue(others.all { it.writeCalls == 1 })
    }

    /**
     * #1098: 2回の取り出しがどちらも別々の一瞬の TRANSIENT で断られ、どちらの後も handle が READY に戻っている順序。
     * 前は2回目の後の読み直しが READY なので「書いた（0 回）」と数え、写しがないのに列から外していた
     */
    @Test
    fun `別々の窓に2回続けて当たりhandleがREADYのままでも、実際に書くまでwrittenInCycleは増えない`() {
        val rotation = AutosaveRotation<FakeMachine>(config)
        val target = Target()
        val flaky = FakeMachine(0)
        val results = ArrayList<CaptureAttempt<Int>>()
        val wrapped = CaptureTarget(target) { machine ->
            val attempt = if (results.size < 2) CaptureAttempt.Transient else target.written(machine)
            results += attempt
            attempt
        }
        rotation.startCycle(listOf(flaky))
        val writtenPerTick = ArrayList<Int>()
        while (!rotation.isCycleDone) {
            target.now++
            rotation.tick(wrapped)
            writtenPerTick += rotation.writtenInCycle
            assertTrue(target.now < 100, "一巡しない")
        }
        assertEquals(listOf(CaptureAttempt.Transient, CaptureAttempt.Transient), results.take(2))
        assertEquals(3, results.size, "取り出しは tick ごとに1回（その場で取り直さない）")
        assertEquals(1, flaky.writeCalls)
        // tick 1 で止め、tick 2・3 で窓に当たり、tick 4 で書く
        assertEquals(listOf(0, 0, 0, 1), writtenPerTick, "書いた tick まで writtenInCycle は 0 のまま")
        assertEquals(1, rotation.writtenInCycle)
        assertEquals(0, rotation.skippedInCycle)
    }

    @Test
    fun `予算待ちでageが上限に達した台が窓に当たっても、飛ばさずに次のtickに取り直して書く`() {
        val rotation = AutosaveRotation<FakeMachine>(config)
        val target = Target()
        // 予算 16・待つ 4 tick で 100 台なら、列の 48 番目以降は、書く番が来た時点で止めてから 4 tick 経っている（定常状態）
        val machines = List(100) { FakeMachine(it) }
        val hit = ArrayList<FakeMachine>()
        var hitAt = -1
        val wrapped = CaptureTarget(target) { machine ->
            val age = target.now - machine.quiescedAt
            if (hit.isEmpty() && age >= config.autosaveQuiesceTicks) {
                // 上限に達した台の最初の取り出しが窓に当たる: 写さない
                hit += machine
                hitAt = target.now
                CaptureAttempt.Transient
            } else {
                target.written(machine)
            }
        }
        runCycle(rotation, target, machines, via = wrapped)
        assertEquals(1, hit.size, "上限に達した台が書く番に来る")
        val flaky = hit.single()
        assertEquals(config.autosaveQuiesceTicks, hitAt - flaky.quiescedAt, "窓に当たったのは age が上限の台")
        assertEquals(1, flaky.writeCalls, "窓に当たった台も同じ周期で書く")
        assertEquals(hitAt + 1, flaky.writtenAt, "次の tick に取り直す")
        assertEquals(100, rotation.writtenInCycle)
        assertEquals(0, rotation.skippedInCycle, "飛ばさない")
        assertTrue(machines.all { it.writeCalls == 1 })
    }

    /**
     * 取り出しが TRANSIENT を返し続け、handle は READY のままの台（#1098。電源を入れ直した直後で、handle が止めたときの台、
     * 取り出しが起動中の今の台を見ている場合など）。延ばすのは上限までで飛ばし、書いたものには数えず、周期は終わる
     */
    @Test
    fun `handleがREADYのまま窓に当たり続ける台は、2倍のautosaveQuiesceTicksまでに飛ばされ、周期は終わる`() {
        val rotation = AutosaveRotation<FakeMachine>(config)
        val target = Target()
        val flaky = FakeMachine(0)
        val others = List(5) { FakeMachine(it + 1) }
        var calls = 0
        val wrapped = CaptureTarget(target) { machine ->
            if (machine === flaky) {
                calls++
                CaptureAttempt.Transient
            } else {
                target.written(machine)
            }
        }
        runCycle(rotation, target, listOf(flaky) + others, via = wrapped, maxTicks = 100)
        assertEquals(0, flaky.writeCalls)
        assertEquals(1, rotation.skippedInCycle, "延ばしても書けない台は飛ばし、次の周期の先頭に回す")
        assertEquals(5, rotation.writtenInCycle, "飛ばした台は書いたものに数えない")
        assertEquals(2 * config.autosaveQuiesceTicks, flaky.closedAt - flaky.quiescedAt, "止めておくのは最長で 2 × autosaveQuiesceTicks")
        assertEquals(2 * config.autosaveQuiesceTicks, calls, "取り出しは tick ごとに1回")
        // 次の周期の先頭に回る
        val order = ArrayList<FakeMachine>()
        val recording = object : AutosaveTarget<FakeMachine> by target {
            override fun quiesce(machine: FakeMachine): QuiesceHandle {
                order += machine
                return target.quiesce(machine)
            }
        }
        rotation.startCycle(others + flaky)
        target.now++
        rotation.tick(recording)
        assertEquals(flaky, order.first())
    }

    @Test
    fun `READYのまま待っても写せない台（取り出しがDeclined）は書いたものとして数え、周期が終わる`() {
        val rotation = AutosaveRotation<FakeMachine>(config)
        val target = Target()
        val unsaveable = FakeMachine(0)
        val others = List(5) { FakeMachine(it + 1) }
        var unsaveableCalls = 0
        val wrapped = CaptureTarget(target) { machine ->
            if (machine === unsaveable) {
                unsaveableCalls++
                CaptureAttempt.Declined
            } else {
                target.written(machine)
            }
        }
        val ticks = runCycle(rotation, target, listOf(unsaveable) + others, via = wrapped)
        assertEquals(1, unsaveableCalls, "取り直さず、次の tick に持ち越さない")
        assertEquals(1, unsaveable.closedAt - unsaveable.quiescedAt, "止めた次の tick に列から外す")
        assertEquals(6, rotation.writtenInCycle)
        assertEquals(0, rotation.skippedInCycle)
        assertTrue(ticks <= 2)
    }

    @Test
    fun `UNSAVEABLEの台は待たずに次のtickに書き、飛ばさない`() {
        val rotation = AutosaveRotation<FakeMachine>(config)
        val target = Target()
        val unsaveable = FakeMachine(0, settled = SaveReadiness.UNSAVEABLE)
        runCycle(rotation, target, listOf(unsaveable) + List(5) { FakeMachine(it + 1) })
        assertEquals(1, unsaveable.writeCalls)
        assertEquals(1, unsaveable.writtenAt - unsaveable.quiescedAt, "待っても変わらないので、止めた次の tick に書く")
        assertEquals(6, rotation.writtenInCycle)
        assertEquals(0, rotation.skippedInCycle)
    }

    @Test
    fun `予算待ちでageが上限を過ぎたUNSAVEABLEの台も飛ばさずに書く`() {
        val rotation = AutosaveRotation<FakeMachine>(MachineSaveConfig(autosaveWritesPerTick = 1, autosaveQuiesceTicks = 4))
        val target = Target()
        // 前の 2 台が予算を超える回数を書くので、3 台目は止めてから上限を過ぎるまで予算を待つ
        val heavy = FakeMachine(0, writes = 3)
        val slow = FakeMachine(1, writes = 3)
        val unsaveable = FakeMachine(2, settled = SaveReadiness.UNSAVEABLE)
        val planned = object : AutosaveTarget<FakeMachine> by target {
            // 見積もりは 1 回（3 台を同時に止める）
            override fun plannedWrites(machine: FakeMachine): Int = 1
        }
        runCycle(rotation, target, listOf(heavy, slow, unsaveable), via = planned)
        assertTrue(unsaveable.writtenAt - unsaveable.quiescedAt > 4, "上限を過ぎてから書く番が来る: ${unsaveable.writtenAt - unsaveable.quiescedAt}")
        assertEquals(1, unsaveable.writeCalls)
        assertEquals(3, rotation.writtenInCycle)
        assertEquals(0, rotation.skippedInCycle)
    }

    @Test
    fun `どの処理で投げた台も飛ばして残りを書き、次の周期の先頭に回す（#1288）`() {
        val rotation = AutosaveRotation<FakeMachine>(config)
        val target = Target()
        val machines = List(4) { FakeMachine(it) }
        val (inPlanned, inQuiesce, inWrite, healthy) = machines
        val throwing = object : AutosaveTarget<FakeMachine> by target {
            override fun plannedWrites(machine: FakeMachine): Int {
                check(machine !== inPlanned) { "見積もり" }
                return target.plannedWrites(machine)
            }

            override fun quiesce(machine: FakeMachine): QuiesceHandle {
                check(machine !== inQuiesce) { "止める" }
                return target.quiesce(machine)
            }

            override fun writeIfReady(machine: FakeMachine, handle: QuiesceHandle): Int {
                check(machine !== inWrite) { "取り出し" }
                return target.writeIfReady(machine, handle)
            }
        }
        runCycle(rotation, target, machines, via = throwing)
        assertEquals(1 to 3, rotation.writtenInCycle to rotation.skippedInCycle)
        assertEquals(1, healthy.writeCalls)
        assertTrue(target.open.isEmpty(), "止めた台は閉じる")

        rotation.startCycle(listOf(healthy, inWrite, inQuiesce, inPlanned))
        val order = ArrayList<FakeMachine>()
        val recording = object : AutosaveTarget<FakeMachine> by target {
            override fun quiesce(machine: FakeMachine): QuiesceHandle {
                order += machine
                return target.quiesce(machine)
            }
        }
        rotation.tick(recording)
        assertEquals(healthy, order.last(), "投げた台が先: $order")
    }

    @Test
    fun `UNSAVEABLEのまま窓に当たり続ける台も、2倍のautosaveQuiesceTicksまでに飛ばされ、周期は終わる`() {
        val rotation = AutosaveRotation<FakeMachine>(config)
        val target = Target()
        val unsaveable = FakeMachine(0, settled = SaveReadiness.UNSAVEABLE)
        val wrapped = CaptureTarget(target) { CaptureAttempt.Transient }
        runCycle(rotation, target, listOf(unsaveable), via = wrapped, maxTicks = 100)
        assertEquals(0, rotation.writtenInCycle)
        assertEquals(1, rotation.skippedInCycle)
        assertEquals(2 * config.autosaveQuiesceTicks, unsaveable.closedAt - unsaveable.quiescedAt)
    }
}
