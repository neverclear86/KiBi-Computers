package pro.ikili.kibicomputers.core.runtime

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.security.MessageDigest

/**
 * 燃料の挿入と待機点への変換の出力が、同じ入力から同じバイト列になり、[Instrumentation.VERSION] を上げずに変わらないこと（ADR 0082。#1262）。
 *
 * 保存データはモジュールを元のバイト列で持ち、戻すときに挿入・変換をやり直す。出力だけが変わると、版が同じなのに保存したプロセスを戻せなくなる。
 * 入力は、道具（wasm-tools・Zig）の更新で変わらないよう、バイト列を直に書く（コメントは、それを作った WAT）
 */
class InstrumentationDeterminismTest {
    /**
     * [wasm] は 16 進。[fuelYield] は、燃料切れも待ち点にする変換（段1）が通るか。
     * [transformed] は `w.wait` を待つ import として変換した出力、[metered] は待つ import なしで燃料の計測コードだけを入れた出力の SHA-256
     */
    private class Shape(val name: String, val wasm: String, val fuelYield: Boolean, val transformed: String, val metered: String)

    private val shapes = listOf(
        // (module (type $t (func (param i32) (result i32))) (import "w" "wait" (func $w (result i32)))
        //   (memory 1) (table 1 funcref) (global $g (mut i64) (i64.const 0)) (elem (i32.const 0) func $f)
        //   (func $f (type $t) (i32.add (local.get 0) (call $w)))
        //   (func (export "run") (param $n i32) (result i32) (local $a i64) (local $b f32) (local $c f64)
        //     (loop $l
        //       (local.set $a (i64.add (local.get $a) (i64.extend_i32_s (call_indirect (type $t) (local.get $n) (i32.const 0)))))
        //       (local.set $b (f32.add (local.get $b) (f32.const 1)))
        //       (local.set $c (f64.add (local.get $c) (f64.promote_f32 (local.get $b))))
        //       (memory.fill (i32.const 0) (local.get $n) (i32.const 4))
        //       (global.set $g (local.get $a))
        //       (br_if $l (local.tee $n (i32.sub (local.get $n) (i32.const 1)))))
        //     (i32.add (i32.wrap_i64 (local.get $a)) (i32.trunc_sat_f64_s (local.get $c)))))
        Shape(
            "段1: 数値の全部の型のローカル・call_indirect・ループ・長さに比例する命令",
            "0061736d01000000010a0260017f017f6000017f020a01017704776169740001030302000004040170000105030100010606017e0142000b0707010372756e00020907010041000b01010a" +
                "52020700200010006a0b4803017e017d017c0340200120004100110000ac7c21012002430000803f92210220032002bba02103410020004104fc0b0020012400200041016b22000d000b" +
                "2001a72003fc026a0b0033046e616d65010702000177010166020f01020400016e010161020162030163030601020100016c040401000174070401000167",
            fuelYield = true,
            transformed = "d635faeb37e4cbca733deff1af75d1f898c7e8ab34e0a43a6b85c9b9b91808c8",
            metered = "799f9c82da4a8c2215c635e79cfbae182d0e838c3079288cba0823bb97bf9210",
        ),
        // (module (import "w" "wait" (func $w (result i32)))
        //   (func (export "run") (param $n i32) (result i32)
        //     (loop $l
        //       (drop (i32x4.extract_lane 0 (v128.const i32x4 0 0 0 0)))
        //       (br_if $l (local.tee $n (i32.sub (local.get $n) (i32.const 1)))))
        //     (call $w)))
        Shape(
            "段2: 待ち点のないループの中の SIMD",
            "0061736d01000000010a026000017f60017f017f020a01017704776169740000030201010707010372756e00010a280126000340fd0c00000000000000000000000000000000fd1b001a20" +
                "0041016b22000d000b10000b001b046e616d65010401000177020601010100016e030601010100016c",
            fuelYield = false,
            transformed = "de1f83575624e49ee4041f2d8da7595793cced2176deff79e4563a2e75c3ef0d",
            metered = "fc93287d8f9e755090d76e443567bac45d08afb6064217a796a6f846d8beb705",
        ),
        // (module (import "w" "wait" (func $w (result i32))) (tag $e (param i32))
        //   (func (export "run") (result i32) (local $x exnref)
        //     (block $h (result i32 exnref)
        //       (try_table (catch_ref $e $h) (throw $e (call $w)))
        //       (unreachable))
        //     (local.set $x)
        //     (i32.add (call $w))
        //     (block $h2 (result i32)
        //       (try_table (catch $e $h2) (throw_ref (local.get $x)))
        //       (unreachable))
        //     (i32.add)))
        Shape(
            "段1: 待ち点をまたぐ exnref",
            "0061736d01000000010e036000017f60017f006000027f69020a01017704776169740000030201000d030100010707010372756e00010a29012701016902021f4001010000100008000b" +
                "000b210010006a027f1f400100000020000a0b000b6a0b0025046e616d650104010001770206010101000178030a010102000168020268320b0401000165",
            fuelYield = true,
            transformed = "34679fb46aa3dc5f2777d5acedde5aaf37bba548873cc19ab4075117e76802f7",
            metered = "09629d883380e4ff31b37a9aa94179af89d88162415568891aaf71b7fc7ae786",
        ),
        // (module (import "w" "wait" (func $w (result i32)))
        //   (func (export "run") (param $n i32) (result i32 i32)
        //     (i32.const 1) (i32.const 2)
        //     (loop $l (param i32 i32) (result i32 i32)
        //       (i32.add (call $w))
        //       (br_if $l (local.tee $n (i32.sub (local.get $n) (i32.const 1)))))))
        Shape(
            "段1: 引数と 2 つの結果を持つループ",
            "0061736d010000000112036000017f60017f027f7f60027f7f027f7f020a01017704776169740000030201010707010372756e00010a1701150041014102030210006a200041016b2200" +
                "0d000b0b001b046e616d65010401000177020601010100016e030601010100016c",
            fuelYield = true,
            transformed = "44243b16101d6fa2745fae1e1c9314f8cdfd9b5afb3e14825001c9e1b540a06a",
            metered = "e32022214e1f55616244a9ebdb810bc6ac01d9702803a8bcbc6658b7843e63ba",
        ),
        // (module (func (export "run") (param $n i32) (loop $l (br_if $l (local.tee $n (i32.sub (local.get $n) (i32.const 1)))))))
        Shape(
            "待つ import を使わない（止まりうる関数がない）",
            "0061736d0100000001050160017f00030201000707010372756e00000a10010e000340200041016b22000d000b0b0015046e616d65020601000100016e030601000100016c",
            fuelYield = true,
            transformed = "d77c83854494cf03e185c195839d77b5f63c755c0068983b5d4e5487cc509657",
            metered = "a3ec2289475bd71e8631f004b2e4607b2b8c9f6059b20ac7cc29138c663fbf07",
        ),
        // (module (import "w" "wait" (func $w (result i32))) (type $ft (func (result i32))) (table 1 funcref) (elem declare func $seven)
        //   (func $seven (result i32) (i32.const 7))
        //   (func $callee (param funcref i32) (result i32)
        //     (table.set (i32.const 0) (local.get 0))
        //     (i32.add (local.get 1) (call_indirect (type $ft) (i32.const 0))))
        //   (func (export "run") (param $a externref) (param $b externref) (result externref) (local $f funcref) (local $dead funcref)
        //     (local.set $f (ref.func $seven))
        //     (local.set $dead (ref.func $seven))
        //     (drop (ref.is_null (local.get $dead)))
        //     (i32.const 0) (ref.func $seven) (drop (call $w)) (table.set 0)
        //     (drop (call $callee (ref.func $seven) (call $w)))
        //     (drop (call $callee (local.get $f) (i32.const 0)))
        //     (local.get $b)
        //     (drop (ref.is_null (local.get $a)))
        //     (drop (call $w))))
        Shape(
            "段1: 待ち点をまたぐ funcref・externref と ref.func の値、死んでいる参照",
            "0061736d010000000111036000017f6002707f017f60026f6f016f020a010177047761697400000304030001020404017000010707010372756e0003090501030001010a4803040041070b" +
                "1000410020002600200141001100006a0b30010270d2012102d20121032003d11a4100d20110001a2600d201100010021a2002410010021a20012000d11a10001a0b0038046e616d650116" +
                "030004776169740105736576656e020663616c6c6565021201030400016101016202016603046465616404050100026674",
            fuelYield = true,
            transformed = "e35e9754a2eb925f08eb4b0ae705fb5e893adb5acb0068543775e11317a2c9c0",
            metered = "fd474115e81e272114a01cdd235306b997d5d8dab77c6341ff35c0ac40b27567",
        ),
        // (module (import "w" "wait" (func $w (result i32)))
        //   (rec (type $t (func (param i32) (result i32))) …同じ型を全部で 40 個)
        //   (table 1 funcref) (elem (i32.const 0) func $f)
        //   (func $f (type $t) (i32.add (local.get 0) (call $w)))
        //   (func (export "run") (param $n i32) (result i32)
        //     (loop $l
        //       (drop (call_indirect (type $t) (local.get $n) (i32.const 0)))
        //       (br_if $l (local.tee $n (i32.sub (local.get $n) (i32.const 1)))))
        //     (local.get $n)))
        // 即値の型の rec グループの段の数（40 × 3 = 120）が FuelCosts.TYPE_COMPARE_SLACK を超えるので、call_indirect の照合の燃料が入る
        Shape(
            "段1: 照合の燃料が足される型の call_indirect",
            "0061736d0100000001d401034e2860017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60" +
                "017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60" +
                "017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f60017f017f6000017f60017f017f020a" +
                "0101770477616974002803030200290404017000010707010372756e00020907010041000b01010a22020700200010006a0b18000340200041001100001a200041016b22000d000b20000b" +
                "0027046e616d65010a02000477616974010166020601020100016e030601020100016c040401000174",
            fuelYield = true,
            transformed = "eec8da75f60ddebc5dc731c08c8670cdbeeba1b448ce9be4267a08c86dd31dcc",
            metered = "17707c3cdd160e4ce12bb3148f354bd4715ba50ca274dc4ff5d9d9b6cb8f995c",
        ),
        // (module (import "w" "wait" (func $w (result i32)))
        //   (func (export "run") (drop (call $w)) (nop)…3943 個)
        //   (func (drop (call $w)) (nop)…3944 個))
        // 変換の出力に入る、待ち点の単価（async_push_site の引数。#1279）は、関数の大きさで分かれる。境い目（FuelCosts.ASYNC_HUGE_BODY_BYTES）の
        // すぐ下とちょうどの 2 つを置くので、単価（ASYNC_SITE・ASYNC_SITE_HUGE）と境い目のどれを変えてもハッシュが変わる
        Shape(
            "段1: 待ち点の単価が分かれる大きさの関数",
            nopFunctions(3_943, 3_944),
            fuelYield = true,
            transformed = "61c576175d4aaeda122e5d7dec320c73aaf4f37b82cb0ca657db79741b87624f",
            metered = "a1875a4d74689e73177c792ea622f60761474ff0b77581bb08003b16196488ab",
        ),
    )

    /** `w.wait` を呼んで捨てた後に `nop` が並ぶ関数を [nops] の数だけ持つモジュールの 16 進（最初の関数を `run` で export する） */
    private fun nopFunctions(vararg nops: Int): String {
        fun leb(n: Int): List<Int> = if (n < 0x80) listOf(n) else listOf(n and 0x7F or 0x80) + leb(n ushr 7)
        fun section(id: Int, body: List<Int>) = listOf(id) + leb(body.size) + body
        val bodies = nops.map { listOf(0, 0x10, 0, 0x1A) + List(it) { 0x01 } + 0x0B }
        val module = listOf(0, 0x61, 0x73, 0x6D, 1, 0, 0, 0) +
            section(1, listOf(2, 0x60, 0, 1, 0x7F, 0x60, 0, 0)) +
            section(2, listOf(1, 1, 'w'.code, 4, 'w'.code, 'a'.code, 'i'.code, 't'.code, 0, 0)) +
            section(3, listOf(nops.size) + List(nops.size) { 1 }) +
            section(7, listOf(1, 3, 'r'.code, 'u'.code, 'n'.code, 0, 1)) +
            section(10, listOf(nops.size) + bodies.flatMap { leb(it.size) + it })
        return module.joinToString("") { "%02x".format(it) }
    }

    private fun bytes(hex: String): ByteArray = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `固定したモジュールの出力は、VERSIONを上げずに変わらない`() {
        val changed = ArrayList<String>()
        for (s in shapes) {
            val wasm = bytes(s.wasm)
            val applied = Instrumentation.applyDetailed(wasm, setOf("w.wait"))
            assertEquals(s.fuelYield, applied.fuelYield, "${s.name}: ${applied.fuelYieldRejection}")
            val metered = Instrumentation.apply(wasm, emptySet())
            if (sha256(applied.bytes) != s.transformed) changed += "${s.name}: 変換 ${sha256(applied.bytes)}"
            if (sha256(metered) != s.metered) changed += "${s.name}: 挿入だけ ${sha256(metered)}"
        }
        assertEquals(
            RECORDED_VERSION to emptyList<String>(), Instrumentation.VERSION to changed,
            "挿入・変換の出力を変えたなら Instrumentation.VERSION を上げ、このテストの RECORDED_VERSION とハッシュを今の値に書き直す" +
                "（版を上げずにハッシュだけを直さない。変えたつもりがなければ、変わった原因を直す）",
        )
    }

    @Test
    fun `同じ入力から、いつも同じバイト列を作る`() {
        for (s in shapes) {
            val wasm = bytes(s.wasm)
            assertArrayEquals(Instrumentation.apply(wasm, setOf("w.wait")), Instrumentation.apply(wasm, setOf("w.wait")), s.name)
        }
    }

    private companion object {
        /** [shapes] のハッシュを測ったときの [Instrumentation.VERSION] */
        const val RECORDED_VERSION = 17
    }
}
