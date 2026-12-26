package pro.ikili.kibicomputers.core.runtime.asyncify

import pro.ikili.kibicomputers.core.runtime.WasmTrapKind
import pro.ikili.kibicomputers.core.runtime.endive.trapKind
import pro.ikili.kibicomputers.core.testing.TestJson
import pro.ikili.kibicomputers.core.testing.WastJson
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import java.math.BigInteger

/** 引数・期待する結果の値（#1262） */
internal sealed interface ScriptValue {
    /** 数値。[type] は `i32`・`i64`・`f32`・`f64`、[bits] は値のビット（i32・f32 は下位 32 ビット） */
    data class Num(val type: String, val bits: Long) : ScriptValue

    /** 期待する結果だけに使う NaN。[canonical] なら正準の NaN、そうでなければ算術の NaN（どれでも） */
    data class Nan(val type: String, val canonical: Boolean) : ScriptValue

    /** externref。`null` か、ホストの値の番号 */
    data class Extern(val id: Int?) : ScriptValue

    /** funcref。期待する結果では、[isNull] が偽なら null でない関数の参照ならどれでも */
    data class Func(val isNull: Boolean) : ScriptValue
}

/** 呼び出しの、仕様が決めた結果 */
internal sealed interface Expected {
    /** 値を決めない（最後まで動くことだけ）。変換なしのインタプリタとだけ比べる */
    data object Completes : Expected
    class Returns(val values: List<ScriptValue>) : Expected
    class Traps(val kind: WasmTrapKind) : Expected

    /** 終わらない再帰で、スタックが尽きる。尽きる深さは変換で変わるので、巻き戻さずに、トラップの種類だけを見る */
    data object Exhausts : Expected
    data object Throws : Expected
}

/** モジュールを読んでインスタンスを作った、仕様が決めた結果 */
internal enum class ModuleExpected { INSTANTIATES, UNLINKABLE, UNINSTANTIABLE }

/** 比較器（[TransformComparator]）が順に動かす命令。[key] は失敗の名前に使う（`ファイル:行` など、並びの中で 1 つに決まるもの） */
internal sealed interface ScriptCommand {
    val key: String

    /** [wasm] のインスタンスを作り、「今のインスタンス」にする（[expected] が失敗なら、今のインスタンスは変えない）。[name] があれば、その名前でも引ける */
    class Module(override val key: String, val wasm: ByteArray, val name: String? = null, val expected: ModuleExpected = ModuleExpected.INSTANTIATES) : ScriptCommand

    /** インスタンス [name]（`null` なら今のもの）の export を、[alias] という名前のモジュールとして import できるようにする */
    class Register(override val key: String, val alias: String, val name: String?) : ScriptCommand

    /** インスタンス [name]（`null` なら今のもの）の関数 [field] を呼ぶ。[global] なら、グローバル [field] を読む */
    class Action(
        override val key: String,
        val field: String,
        val args: List<ScriptValue>,
        val expected: Expected,
        val name: String? = null,
        val global: Boolean = false,
    ) : ScriptCommand
}

/**
 * 動かす命令の並び。
 *
 * @property rejected 読み込みを断ることだけを確かめる命令（`assert_invalid`・`assert_malformed`）の数。変換の比べの対象外なので、数えるだけで動かさない
 */
internal class WasmScript(val name: String, val commands: List<ScriptCommand>, val rejected: Int = 0) {
    companion object {
        /** 仕様のテスト `src/test/resources/wasm-spec/[name].wast` を読む。知らない命令があれば落とす */
        fun spec(name: String): WasmScript {
            val wast = requireNotNull(WasmScript::class.java.getResourceAsStream("/wasm-spec/$name.wast")) { "$name.wast がない" }.use { it.readBytes() }
            val outputs = WastJson.convert(name, wast)
            val json = TestJson.parse(String(outputs.getValue(WastJson.SCRIPT), Charsets.UTF_8)) as Map<*, *>
            var rejected = 0
            val seen = HashMap<String, Int>()
            val commands = ArrayList<ScriptCommand>()
            for (c in json["commands"] as List<*>) {
                c as Map<*, *>
                // 1 行に命令が 2 つ以上あれば、2 つ目から `#2`・`#3` を付ける
                val line = "$name:${(c["line"] as Number).toInt()}"
                val key = seen.merge(line, 1, Int::plus)!!.let { if (it == 1) line else "$line#$it" }
                fun wasm(): ByteArray {
                    val bytes = outputs["${WastJson.DIR}/${c["filename"]}"] ?: error("$key: ${c["filename"]} がない")
                    return if (c["module_type"] == "text") WitTool.wat(String(bytes, Charsets.UTF_8)) else bytes
                }
                val command = when (val type = c["type"]) {
                    "module" -> ScriptCommand.Module(key, wasm(), c["name"] as String?)
                    "assert_unlinkable" -> ScriptCommand.Module(key, wasm(), expected = ModuleExpected.UNLINKABLE)
                    "assert_uninstantiable" -> ScriptCommand.Module(key, wasm(), expected = ModuleExpected.UNINSTANTIABLE)
                    "register" -> ScriptCommand.Register(key, c["as"] as String, c["name"] as String?)
                    "action" -> action(key, c, Expected.Completes)
                    "assert_return" -> action(key, c, Expected.Returns((c["expected"] as List<*>).map { value(it as Map<*, *>) }))
                    "assert_trap" -> action(key, c, Expected.Traps(trapKind(c["text"] as String)))
                    "assert_exhaustion" -> action(key, c, Expected.Exhausts)
                    "assert_exception" -> action(key, c, Expected.Throws)
                    "assert_invalid", "assert_malformed" -> {
                        rejected++
                        continue
                    }
                    else -> error("$key: 知らない命令 $type")
                }
                commands += command
            }
            return WasmScript(name, commands, rejected)
        }

        private fun action(key: String, command: Map<*, *>, expected: Expected): ScriptCommand.Action {
            val a = command["action"] as Map<*, *>
            val global = when (val type = a["type"]) {
                "invoke" -> false
                "get" -> true
                else -> error("$key: 知らない動作 $type")
            }
            val args = (a["args"] as List<*>?).orEmpty().map { value(it as Map<*, *>) }
            return ScriptCommand.Action(key, a["field"] as String, args, expected, a["module"] as String?, global)
        }

        private fun value(v: Map<*, *>): ScriptValue {
            val x = v["value"] as String?
            return when (val type = v["type"] as String) {
                "i32", "i64", "f32", "f64" -> when (x) {
                    "nan:canonical" -> ScriptValue.Nan(type, canonical = true)
                    "nan:arithmetic" -> ScriptValue.Nan(type, canonical = false)
                    // 整数は符号付き、浮動小数点数はビットを符号なしで書いてある
                    else -> ScriptValue.Num(type, BigInteger(x).toLong() and if (type == "i32" || type == "f32") 0xFFFFFFFFL else -1L)
                }
                "externref" -> ScriptValue.Extern(if (x == "null") null else x!!.toInt())
                "funcref" -> ScriptValue.Func(isNull = x == "null")
                else -> error("知らない値の型 $type")
            }
        }
    }
}
