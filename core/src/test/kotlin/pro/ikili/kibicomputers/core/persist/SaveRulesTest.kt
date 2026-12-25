package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.io.File
import java.util.UUID

/**
 * 保存の規則の判定（[SaveRules]。#1282）を、`docs/design/persistence.md` の「保存の規則」のマス（C・V の ID）ごとに確かめる。
 * 期待値は**今のコードの動き**。表の規則と違うマスは、直す Issue をコメントに書く（その Issue が期待値を変える）
 */
class SaveRulesTest {
    private val id = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e")
    private val self = MachineOwner("minecraft:overworld", 1, 64, 0)
    private val other = MachineOwner("minecraft:overworld", 2, 64, 0)
    private val max = MachineIdentityLimits.MAX_COUNTER

    /** 比べるための、判定の中身（理由の文字列は除く） */
    private data class Outcome(val result: ClaimResult, val record: OwnerRecord?, val write: OwnerWrite?)

    private fun keeps(result: ClaimResult, epoch: Long, write: OwnerWrite) = Outcome(result, OwnerRecord(epoch, self), write)

    /** 新しい ID を振る。[remember] は覚える記録 */
    private fun reassigns(result: ClaimResult, remember: OwnerRecord? = null) = Outcome(result, remember, null)

    private fun outcome(decision: ClaimDecision): Outcome = when (decision) {
        is ClaimDecision.Accept -> Outcome(decision.result, decision.record, decision.write)
        is ClaimDecision.Reassign -> Outcome(decision.result, decision.remember, null)
    }

    private fun precheck(id: UUID? = this.id, generation: Long = 0, epoch: Long = 0, indexed: MachineOwner? = null): Outcome? =
        SaveRules.precheckClaim(id?.toString() ?: "broken", id, generation, epoch, indexed, self)?.let { outcome(it) }

    /** 記録を見ずに決まる分を通ってから、記録で決める */
    private fun decide(epoch: Long, lookup: OwnerLookup): Outcome {
        assertNull(precheck(epoch = epoch))
        return outcome(SaveRules.decideClaim(id, epoch, lookup, self))
    }

    private fun found(epoch: Long, owner: MachineOwner) = OwnerLookup.Found(OwnerRecord(epoch, owner))

    /** 復元と掃除が選ぶ世代（2 つの選び方が同じことも確かめる）。[discards] は、大きい世代を消すか */
    private fun select(generation: Long, vararg onDisk: Long, discards: Boolean = false): Long? {
        val plan = SaveRules.planRestore(onDisk.toList(), generation)
        assertEquals(onDisk.filter { it <= generation }.sortedDescending(), plan.candidates, "壊れていたら 1 つずつ前へ進む順")
        assertEquals(discards, plan.hasNewer, "大きい世代を消すか")
        return SaveRules.generationToRestore(onDisk.toList(), generation).also { assertEquals(it, plan.candidates.firstOrNull()) }
    }

    /** 表のマスの ID → 確かめること */
    private val cells: Map<String, () -> Unit> = linkedMapOf(
        "C02" to {
            val invalid = reassigns(ClaimResult.NEW_ID_INVALID)
            assertEquals(invalid, precheck(id = null))
            for (bad in listOf(-1L, max + 1, Long.MAX_VALUE)) {
                assertEquals(invalid, precheck(generation = bad), "世代 $bad")
                assertEquals(invalid, precheck(epoch = bad), "epoch $bad")
            }
            // 上から順に当てはめる: 不正な値は、重複より先
            assertEquals(invalid, precheck(epoch = -1, indexed = other))
            assertNull(precheck(generation = max, epoch = max), "上限は正しい値")
        },
        "C03" to {
            assertEquals(reassigns(ClaimResult.NEW_ID_DUPLICATE_LOADED), precheck(indexed = other))
            assertNull(precheck(indexed = self), "自分が索引にあるのは重複でない")
        },
        "C04" to {
            assertEquals(keeps(ClaimResult.KEPT, 3, OwnerWrite.BEFORE_NEXT_GENERATION), decide(3, OwnerLookup.Missing))
        },
        // 返す世代（同じサーバーの予約の世代）は #1315 で変わる
        "C06" to { assertEquals(keeps(ClaimResult.KEPT, 3, OwnerWrite.IF_PENDING), decide(3, found(3, self))) },
        "C07" to { assertEquals(keeps(ClaimResult.KEPT, 3, OwnerWrite.IF_PENDING), decide(2, found(3, self))) },
        "C08" to { assertEquals(keeps(ClaimResult.KEPT, 3, OwnerWrite.IF_PENDING), decide(4, found(3, self))) },
        // 返す世代（同じサーバーの予約の世代）は #1315 で変わる
        "C09" to {
            for (epoch in listOf(3L, 4L)) {
                assertEquals(keeps(ClaimResult.TAKEN_OVER, 4, OwnerWrite.NOW), decide(epoch, found(3, other)), "NBT の epoch $epoch")
            }
            assertEquals(keeps(ClaimResult.TAKEN_OVER, max, OwnerWrite.NOW), decide(max, found(max - 1, other)), "上限の 1 つ前までは進める")
        },
        "C10" to { assertEquals(reassigns(ClaimResult.NEW_ID_INVALID), decide(max, found(max, other))) },
        "C11" to {
            assertEquals(reassigns(ClaimResult.NEW_ID_STALE, OwnerRecord(3, other)), decide(2, found(3, other)))
            assertEquals(reassigns(ClaimResult.NEW_ID_STALE, OwnerRecord(max, other)), decide(max - 1, found(max, other)))
        },
        // 規則は「NBT の ID を保つ」。今は振り直す（#1312）
        "C12" to { assertEquals(reassigns(ClaimResult.NEW_ID_UNREADABLE), decide(0, OwnerLookup.Unreadable("owner.bin の magic が違う"))) },
        // 規則は「読み直し、だめなら NBT の ID を保つ」。今は振り直し、C12 と見分けない（#1312）
        "C13" to { assertEquals(reassigns(ClaimResult.NEW_ID_UNREADABLE), decide(0, OwnerLookup.Unreadable("I/O error"))) },
        "V03" to {
            assertEquals(5L, select(5, 5))
            assertEquals(5L, select(5, 2, 4, 5))
        },
        "V04" to { assertEquals(5L, select(5, 4, 5, 6, 8, discards = true)) },
        "V05" to { assertEquals(3L, select(5, 1, 3)) },
        "V06" to { assertEquals(3L, select(5, 1, 3, 6, 8, discards = true)) },
        "V07" to {
            assertNull(select(5, 8, discards = true))
            assertNull(select(0, 1, discards = true), "G が 0 の KEPT・TAKEN_OVER")
        },
        "V08" to {
            assertNull(select(5))
            assertNull(select(0))
        },
    )

    /** 純粋な関数の外で決まるマスと、その理由 */
    private val decidedElsewhere = mapOf(
        "C01" to "ID がなければ claim を呼ばない",
        "C05" to "読み手（OwnerRecord.read）が「ない」にするので、判定からは C04 と見分けがつかない（#1312）",
        "C14" to "列の待ち切れは MachineSaveStore.lookupOwner、待ちの上限は timedOut が決める",
        "V01" to "接続層と ComputerCase が、電源の切れた台を順番待ちに入れない",
        "V02" to "ColdBootCause.forColdStart が決める",
        "V09" to "読んだ後に MachineRestore が決める（進む順は SaveRules.planRestore）",
        "V10" to "読んだ後に MachineRestore が決める",
        "V11" to "列挙・読みの失敗は MachineSaveStore と MachineRestore が決める（#1312）",
        "V12" to "読んだ後に MachineRestore が決める",
    )

    @TestFactory
    fun `判定は、保存の規則の表のマスごとに決まったとおり`(): List<DynamicTest> = cells.map { (cell, check) -> dynamicTest(cell) { check() } }

    @Test
    fun `振り直す判定は、ログに出す理由を持つ`() {
        assertTrue(SaveRules.precheckClaim("broken", null, 0, 0, null, self)!!.reason.contains("id=broken"))
        val unreadable = SaveRules.decideClaim(id, 0, OwnerLookup.Unreadable("I/O error"), self) as ClaimDecision.Reassign
        assertEquals("owner.bin of $id is unreadable: I/O error", unreadable.reason)
    }

    /** 設計書の「保存の規則」の節の表で、先頭の列がマスの ID の行（ID → 行の全体） */
    private fun rows(): List<Pair<String, String>> {
        val row = Regex("""^\| ([CVX]\d\d) \| .*""")
        return File("../docs/design/persistence.md").readLines()
            .dropWhile { it != "## 保存の規則" }
            .drop(1)
            .takeWhile { !it.startsWith("## ") }
            .mapNotNull { line -> row.matchEntire(line)?.let { it.groupValues[1] to line } }
    }

    @Test
    fun `設計書の表のマスは、テストしたマスと純粋な関数の外で決まるマスにちょうど分かれる`() {
        val listed = rows().map { it.first }
        assertEquals(listed.distinct(), listed, "マスの ID が重なっている")
        assertEquals(emptySet<String>(), cells.keys intersect decidedElsewhere.keys)
        assertEquals((cells.keys + decidedElsewhere.keys).sorted(), listed.filterNot { it.startsWith("X") }.sorted())
    }

    @Test
    fun `設計書の理由の表には、冷えた起動の理由がすべて出てくる`() {
        val named = rows().filter { it.first.startsWith("X") }
            // 2 列目の先頭が理由の名前（X01・X02 は ColdBootCause ではない）
            .mapNotNull { (_, line) -> Regex("""^\| X\d\d \| `([A-Z_]+)`""").find(line)?.groupValues?.get(1) }
        assertEquals(ColdBootCause.entries.map { it.name }.toSet(), named.toSet())
    }
}
