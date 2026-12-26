package pro.ikili.kibicomputers.core.runtime.component.link

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.WasmSharedFuel
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmTrapKind
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonType
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonValue
import pro.ikili.kibicomputers.core.testing.KnownDifferences
import pro.ikili.kibicomputers.core.testing.TestJson
import pro.ikili.kibicomputers.core.testing.WastJson

/**
 * Component Model の仕様のテスト（`test/values`・`test/linking`・`test/resources` の wast と `test/async/reentrance.wast`）を、リンカーで動かす（#263・#265・#705）。
 *
 * wast は仕様のリポジトリ（https://github.com/WebAssembly/component-model 、コミット dd1fefc0c618382359feca6f2c758a2b3ef21c36、
 * Apache-2.0 WITH LLVM-exception）から写したもの（`src/test/resources/component-spec/`。`values/post-return.wast` は仕様の
 * `nyi.txt` にあり、同梱の wasm-tools でも読めないので入れていない）。`wasm-tools json-from-wast` で命令の並びとバイナリにして動かす。
 *
 * 計測なしと計測あり（燃料を共有する形。#692）の両方で動かす。`json-from-wast` はファイルごとに 1 回だけ走らせ、出力を両方で
 * 使い回す。計測ありの失敗の鍵には `metered:` を前に付ける。計測ありでは、燃料切れのトラップは `assert_trap` の成功に数えない。
 *
 * トラップのメッセージは比べない（トラップしたことだけを確かめる）。まだ扱えない機能（async #266 など）で
 * 通らないものは [KNOWN] に理由と一緒に挙げる。挙げたものが通るようになったら、[KNOWN] から外す（ずれたら落ちる）
 */
class ComponentSpecTest {
    private val files = listOf(
        "values-alignment",
        "values-concat",
        "values-numerics",
        "values-realloc",
        "values-strings",
        "values-transcode",
        "values-variants",
        "linking-link-time-virtualization",
        "linking-shared-everything-dynamic-linking",
        "linking-tags",
        "linking-unit",
        "resources-borrows",
        "resources-handle-table",
        "resources-multiple-resources",
        "async-reentrance",
    )

    @Test
    fun `仕様のwastを動かす`() {
        val failures = LinkedHashMap<String, String>()
        val passed = IntArray(2)
        for (name in files) {
            val outputs = jsonFromWast(name)
            for ((i, metered) in listOf(false, true).withIndex()) {
                val r = SpecRun(name, outputs, metered)
                r.run()
                passed[i] += r.passed
                failures.putAll(r.failures)
            }
        }
        KNOWN.assertMatches(failures)
        assertTrue(passed[0] >= 250, "計測なしで通った数が少ない: ${passed[0]}")
        assertTrue(passed[1] >= 250, "計測ありで通った数が少ない: ${passed[1]}")
    }

    /** [name] の wast を `json-from-wast` にかけた出力（重いので、ファイルごとに 1 回だけ） */
    private fun jsonFromWast(name: String): Map<String, ByteArray> {
        val wast = requireNotNull(javaClass.getResourceAsStream("/component-spec/$name.wast")) { "$name.wast がない" }.readBytes()
        return WastJson.convert(name, wast)
    }

    /** [metered] なら、core モジュールに燃料の計測を入れ、インスタンスの間で燃料を共有して動かす */
    private class SpecRun(val name: String, val outputs: Map<String, ByteArray>, val metered: Boolean) {
        val failures = LinkedHashMap<String, String>()
        var passed = 0
        private var current: LinkedComponent? = null
        private var currentError: String? = null
        private val definitions = HashMap<String, ByteArray>()
        private val instances = HashMap<String, Pair<LinkedComponent?, String?>>()

        fun run() {
            val json = TestJson.parse(String(outputs.getValue(WastJson.SCRIPT), Charsets.UTF_8)) as Map<*, *>
            fun wasm(file: Any?): ByteArray = outputs["${WastJson.DIR}/$file"] ?: error("$name: $file がない")
            val prefix = if (metered) METERED else ""
            try {
                for (c in json["commands"] as List<*>) {
                    c as Map<*, *>
                    val key = "$prefix$name:${(c["line"] as Number).toInt()}"
                    try {
                        when (c["type"]) {
                            "module" -> instantiate(key, wasm(c["filename"]), c["name"] as String?)
                            "module_definition" -> definitions[c["name"] as String] = wasm(c["filename"])
                            "module_instance" -> instantiate(key, definitions.getValue(c["module"] as String), c["instance"] as String?)
                            "assert_return" -> assertReturn(key, c)
                            "assert_trap" -> assertTrap(key, c)
                            "assert_invalid" -> assertInvalid(key, wasm(c["filename"]))
                            else -> failures[key] = "扱わない命令 ${c["type"]}"
                        }
                    } catch (e: Throwable) {
                        failures[key] = "想定外の例外: $e"
                    }
                }
            } finally {
                current?.close()
                instances.values.forEach { it.first?.close() }
            }
        }

        private fun instantiate(key: String, bytes: ByteArray, name: String?) {
            val result = try {
                val p = ComponentProgram.load(LinkTesting.runtime, bytes, ComponentHost.NONE, metered, policy = LinkTesting.ANY_IMPORT)
                LinkedComponent.instantiate(p.plan, LinkEnv.NONE, if (metered) WasmSharedFuel(FUEL) else null) to null
            } catch (e: WasmLoadException) {
                null to "読み込めない: ${e.message}"
            } catch (e: Exception) {
                null to "インスタンス化できない: $e"
            }
            result.second?.let { failures[key] = it } ?: passed++
            current = result.first
            currentError = result.second
            if (name != null) instances[name] = result
        }

        private fun target(key: String, action: Map<*, *>): LinkedComponent? {
            val module = action["module"] as String?
            val (c, err) = if (module != null) instances[module] ?: (null to "インスタンス $module がない") else current to currentError
            if (c == null) failures[key] = "インスタンスがない（${err ?: "?"}）"
            return c
        }

        private fun invoke(key: String, c: LinkedComponent, action: Map<*, *>): CanonValue? {
            val field = action["field"] as String
            val f = c.function(field) ?: error("export $field がない")
            val args = (action["args"] as List<*>).mapIndexed { i, a -> value(a as Map<*, *>, f.function.params[i]) }
            return c.call(f, args)
        }

        private fun assertReturn(key: String, cmd: Map<*, *>) {
            val action = cmd["action"] as Map<*, *>
            val c = target(key, action) ?: return
            val f = c.function(action["field"] as String)
            val result = try {
                invoke(key, c, action)
            } catch (e: WasmTrapException) {
                failures[key] = "トラップした: ${e.message}"
                return
            }
            val expected = (cmd["expected"] as List<*>).map { value(it as Map<*, *>, f!!.function.result!!) }
            val actual = listOfNotNull(result)
            if (expected == actual) passed++ else failures[key] = "結果が違う: $actual（期待 $expected）"
        }

        private fun assertTrap(key: String, cmd: Map<*, *>) {
            val action = cmd["action"] as Map<*, *>
            val c = target(key, action) ?: return
            try {
                val r = invoke(key, c, action)
                failures[key] = "トラップしない（$r。期待: ${cmd["text"]}）"
            } catch (e: WasmTrapException) {
                // 計測ありで燃料が切れたのは、期待したトラップではない（FUEL は十分に大きいので、切れたら計測の不具合）
                if (e.kind == WasmTrapKind.FUEL_EXHAUSTED) failures[key] = "燃料が切れた: ${e.message}" else passed++
            }
        }

        private fun assertInvalid(key: String, bytes: ByteArray) {
            try {
                ComponentProgram.load(LinkTesting.runtime, bytes, ComponentHost.NONE, metered, policy = LinkTesting.ANY_IMPORT)
                failures[key] = "読み込めてしまう"
            } catch (e: WasmLoadException) {
                passed++
            }
        }

        /** wast の値（json）を、型 [t] の値にする */
        private fun value(v: Map<*, *>, t: CanonType): CanonValue {
            val x = v["value"]
            return when (v["type"]) {
                "bool" -> if (x as Boolean) CanonValue.TRUE else CanonValue.FALSE
                "u8", "s8", "u16", "s16", "u32", "s32" -> CanonValue.I32((x as String).toLong().toInt())
                "u64" -> CanonValue.I64(java.lang.Long.parseUnsignedLong(x as String))
                "s64" -> CanonValue.I64((x as String).toLong())
                "f32" -> CanonValue.F32(java.lang.Float.intBitsToFloat((x as String).toLong().toInt()))
                "f64" -> CanonValue.F64(java.lang.Double.longBitsToDouble(java.lang.Long.parseUnsignedLong(x as String)))
                "char" -> CanonValue.Char((x as String).codePointAt(0))
                "string" -> CanonValue.Str.of(x as String)
                "list" -> {
                    val e = (t as CanonType.ListOf).element
                    val items = (x as List<*>).map { value(it as Map<*, *>, e) }
                    if (e == CanonType.U8) CanonValue.Bytes(ByteArray(items.size) { (items[it] as CanonValue.I32).value.toByte() }) else CanonValue.Items(items)
                }
                "tuple" -> CanonValue.Fields((x as List<*>).mapIndexed { i, it -> value(it as Map<*, *>, (t as CanonType.Fields).fieldTypes[i]) })
                "record" -> CanonValue.Fields((x as List<*>).mapIndexed { i, it -> value((it as List<*>)[1] as Map<*, *>, (t as CanonType.Fields).fieldTypes[i]) })
                "variant" -> {
                    t as CanonType.Variant
                    x as Map<*, *>
                    val i = t.names.indexOf(x["case"] as String)
                    CanonValue.Case(i, (x["payload"] as Map<*, *>?)?.let { value(it, t.caseTypes[i]!!) })
                }
                "enum" -> CanonValue.Case((t as CanonType.Enum).names.indexOf(x as String), null)
                "flags" -> {
                    t as CanonType.Flags
                    CanonValue.Flags((x as List<*>).fold(0) { acc, n -> acc or (1 shl t.names.indexOf(n as String)) })
                }
                "option" -> if (x == null) CanonValue.NONE else CanonValue.some(value(x as Map<*, *>, (t as CanonType.Option).type))
                "result" -> {
                    t as CanonType.Result
                    x as Map<*, *>
                    if (x.containsKey("Ok")) {
                        CanonValue.ok((x["Ok"] as Map<*, *>?)?.let { value(it, t.ok!!) })
                    } else {
                        CanonValue.err((x["Err"] as Map<*, *>?)?.let { value(it, t.err!!) })
                    }
                }
                else -> error("扱わない値 ${v["type"]}")
            }
        }
    }

    private companion object {
        /** 計測ありの失敗の鍵の前に付けるもの */
        const val METERED = "metered:"

        /** 計測ありで 1 つのインスタンスに渡す燃料（切れないほど大きく） */
        const val FUEL = 1L shl 40

        /** 通らないと分かっているもの（`ファイル:行` → 理由。計測ありは前に [METERED]） */
        val KNOWN = KnownDifferences {
            val both = listOf("", METERED)
            fun add(reason: String, issue: Int?, file: String, vararg lines: Int) =
                differ(reason, issue, both.flatMap { form -> lines.map { "$form$file:$it" } })
            val map = "map 型（component-model-map）は検証器で有効にしていない（扱わないとした型）"
            val async = "async（stackful）の機能を使う"
            val multiMemory = "core モジュールのメモリは 1 つまで（p1 と同じ上限。ModuleLimits・検証器の multi-memory）"
            add(map, 264, "values-concat", 463, 723, 729, 732, 741, 748, 755, 762, 770, 788)
            add(async, 266, "values-variants", 83, 183, 184, 185, 186)
            add(async, 266, "async-reentrance", 202, 237, 242, 346, 352, 429, 441, 521, 530, 658, 674, 786, 790, 864)
            add(multiMemory, null, "linking-unit", 261, 295, 296, 297, 298, 299, 300, 301, 302, 308, 344, 345, 346, 347, 348, 349, 350, 351, 355, 374, 375)
        }
    }
}
