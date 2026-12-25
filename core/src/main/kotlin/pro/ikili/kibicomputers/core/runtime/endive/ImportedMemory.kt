package pro.ikili.kibicomputers.core.runtime.endive

import pro.ikili.kibicomputers.engine.endive.runtime.ConstantEvaluators
import pro.ikili.kibicomputers.engine.endive.runtime.Instance
import pro.ikili.kibicomputers.engine.endive.wasm.UninstantiableException
import pro.ikili.kibicomputers.engine.endive.wasm.WasmEngineException
import pro.ikili.kibicomputers.engine.endive.wasm.types.ActiveDataSegment
import pro.ikili.kibicomputers.engine.endive.wasm.types.DataSegment
import pro.ikili.kibicomputers.engine.endive.wasm.types.PassiveDataSegment
import pro.ikili.kibicomputers.engine.endive.runtime.Memory as EndiveMemory

/**
 * メモリを import するインスタンスに渡す、[inner]（ほかのインスタンスが定義したメモリ）の薄い包み（#1346）。
 *
 * Endive の `memory.init` は [initPassiveSegment] にセグメントの番号しか渡さず、メモリは [initialize] で受け取った並びを引く。
 * 同じメモリを複数のインスタンスに渡すと、後から作ったインスタンスの並びで上書きされ、ほかのインスタンスのデータを読む。
 * そこで、import するインスタンスごとにこれを作り、そのインスタンスの並びだけをここに持つ。読み書きは [inner] に渡す。
 *
 * - **[inner] の `initialize` を呼ぶのは、メモリを定義したインスタンスだけ。** ここからは能動セグメントを書くだけにする。
 * - 並びは写さない。`data.drop` は、Endive がインスタンスの並び（同じ配列）を書き換えることで効く。
 * - RAM の勘定は、メモリを定義したインスタンスで 1 回だけ数える（ADR 0263）。これは数える相手に入れない。
 * - `by inner` は Java の default メソッドを渡さない。[inner] の側が上書きしているもの（[copy] と 3 引数の [initialize]）は、
 *   ここでも書く（漏れは `ImportedMemoryTest` が落とす）。
 */
internal class ImportedMemory(val inner: EndiveMemory) : EndiveMemory by inner {
    init {
        require(inner !is ImportedMemory) { "包みを重ねない" }
    }

    private var dataSegments: Array<DataSegment>? = null

    override fun initialize(instance: Instance, dataSegments: Array<DataSegment>?) = initialize(instance, dataSegments, 0)

    override fun initialize(instance: Instance, dataSegments: Array<DataSegment>?, memoryIndex: Int) {
        this.dataSegments = dataSegments
        if (dataSegments == null) return
        if (inner is WrittenPagesMemory) {
            inner.writeInitialData(instance, dataSegments, memoryIndex)
        } else {
            writeActiveSegments(inner, instance, dataSegments, memoryIndex)
        }
    }

    override fun initPassiveSegment(segmentId: Int, dest: Int, offset: Int, size: Int) {
        inner.write(dest, dataSegments!![segmentId].bytes(), offset, size)
    }

    override fun drop(segment: Int) {
        dataSegments!![segment] = PassiveDataSegment.EMPTY
    }

    override fun copy(dest: Int, src: Int, size: Int) = inner.copy(dest, src, size)
}

/** [ImportedMemory] なら、包みを外した元のメモリ。export から取ったメモリは、import し直したものかもしれないので、これを通す */
internal fun EndiveMemory.withoutImport(): EndiveMemory = if (this is ImportedMemory) inner else this

/** [segments] のうち、[memoryIndex] 番のメモリの能動セグメントを [memory] に書く。オフセットは [instance] で計算する。範囲外なら [UninstantiableException] */
internal fun writeActiveSegments(memory: EndiveMemory, instance: Instance, segments: Array<DataSegment>, memoryIndex: Int) {
    for (s in segments) {
        when (s) {
            is ActiveDataSegment -> {
                if (s.index() != memoryIndex.toLong()) continue
                val data = s.bytes()
                val offset = ConstantEvaluators.computeConstantValue(instance, s.offsetInstructions())[0].toInt()
                val limit = EndiveMemory.PAGE_SIZE * memory.pages()
                if (offset < 0 || offset.toLong() + data.size > limit) {
                    throw UninstantiableException("out of bounds memory access: attempted to access address: $offset but limit is: $limit and size: ${data.size}")
                }
                memory.write(offset, data, 0, data.size)
            }
            is PassiveDataSegment -> Unit
            else -> throw WasmEngineException("Data segment should be active or passive: $s")
        }
    }
}
