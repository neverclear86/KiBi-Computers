package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Assertions.assertTrue
import pro.ikili.kibicomputers.core.runtime.WasmAsyncStack
import pro.ikili.kibicomputers.core.runtime.WasmAsyncState
import pro.ikili.kibicomputers.core.runtime.WasmFuelHandler
import pro.ikili.kibicomputers.core.runtime.WasmFunctionType
import pro.ikili.kibicomputers.core.runtime.WasmHostFunction
import pro.ikili.kibicomputers.core.runtime.WasmInstance
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmValueType

// 待機点に変換したモジュールを、カーネルなしで巻き戻しながら動かすための共通の部品（#1262）。
// 退避先（SaveStack）・燃料切れの処理（FuelUnwinder）・待つ import（suspendingImport）・巻き直しのループ（callRewinding）

/**
 * 巻き戻しで退避した値と参照を持つ、テストの退避先。数を数え、中身を見る・書き換えることができる。
 *
 * [acceptRefs] が偽なら参照を積ませない（既定の実装と同じく例外。参照を退避しないはずのモジュールに使う）
 */
internal class SaveStack(private val acceptRefs: Boolean = true) : WasmAsyncStack {
    val values = ArrayList<Long>()
    val refs = ArrayList<Any>()

    /** 同時に積んだ値・参照の数の最大 */
    var maxValues = 0
        private set
    var maxRefs = 0
        private set

    /** [pushRef] で積んだ数の合計 */
    var refPushes = 0
        private set

    /** [rewindCost] で知らされた燃料の和と、知らされた回数 */
    var rewindFuel = 0L
        private set
    var rewindCalls = 0
        private set

    /** [pushSite] で知らされた (待ち点の番号, そのフレームの巻き直しの燃料) */
    val sites = ArrayList<Pair<Long, Long>>()

    /** [refRoots] を空にする（数え直しの根を渡さない形と比べる） */
    var hideRoots = false

    val isEmpty: Boolean get() = values.isEmpty() && refs.isEmpty()

    override fun push(value: Long) {
        values += value
        maxValues = maxOf(maxValues, values.size)
    }

    override fun pop(): Long = values.removeAt(values.size - 1)

    override fun pushRef(value: Any) {
        if (!acceptRefs) super.pushRef(value)
        refs += value
        refPushes++
        maxRefs = maxOf(maxRefs, refs.size)
    }

    override fun popRef(): Any = if (acceptRefs) refs.removeAt(refs.size - 1) else super.popRef()

    override fun refRoots(): Array<Any?> = if (hideRoots) arrayOfNulls(0) else refs.toTypedArray()

    override fun pushSite(site: Long, frameFuel: Long) {
        push(site)
        sites += site to frameFuel
    }

    override fun rewindCost(fuel: Long) {
        rewindFuel += fuel
        rewindCalls++
    }
}

/**
 * 燃料が切れるたびに巻き戻す処理。巻き直しで着いたら、呼ぶ側が入れた残り（[callRewinding] の `fuel`）で続ける。
 * 巻き戻せない所（止まりうる関数でない関数の中）では [grant] を補充して続ける
 */
internal class FuelUnwinder(private val grant: Long) : WasmFuelHandler {
    /** 巻き戻した回数 */
    var unwinds = 0
        private set

    /** 巻き直しで、止まった呼び出しに着いた回数 */
    var arrivals = 0
        private set

    /** 巻き戻せない所で切れた回数 */
    var blocking = 0
        private set

    override fun onFuelExhausted(instance: WasmInstance, remaining: Long): Long {
        blocking++
        return grant
    }

    override fun onFuelExhaustedUnwindable(instance: WasmInstance, remaining: Long): Long {
        if (instance.asyncState == WasmAsyncState.REWINDING) {
            arrivals++
            instance.asyncState = WasmAsyncState.NORMAL
            return instance.fuel
        }
        unwinds++
        instance.asyncState = WasmAsyncState.UNWINDING
        return remaining
    }
}

/**
 * 待つ import。[unwind] が真を返した呼び出しは巻き戻し（[unwind] は巻き直しでない呼び出しごとに 1 回呼ぶ）、巻き直しで着いたときに [value] の値を返す。
 * 偽なら巻き戻さずに [value] の値を返す。巻き直しで着いたときは、[stack] に退避した値が残っていないことも確かめる
 */
internal fun suspendingImport(stack: SaveStack, unwind: () -> Boolean = { true }, value: (LongArray) -> Long): WasmHostFunction =
    WasmHostFunction { instance, args ->
        if (instance.module.isAsyncified && instance.asyncState == WasmAsyncState.REWINDING) {
            assertTrue(stack.isEmpty, "巻き直しで着いたのに、退避した値が残っている")
            instance.asyncState = WasmAsyncState.NORMAL
            longArrayOf(value(args))
        } else if (unwind()) {
            instance.asyncState = WasmAsyncState.UNWINDING
            longArrayOf(0)
        } else {
            longArrayOf(value(args))
        }
    }

/** 待つ import `w.wait`（`() -> i32`。[suspendingImport]）を足す。[value] は、待った後か、巻き戻さないときに返す値 */
internal fun WasmInstanceConfig.Builder.waitImport(stack: SaveStack, unwind: () -> Boolean = { true }, value: () -> Long): WasmInstanceConfig.Builder =
    hostFunction("w", "wait", WasmFunctionType.of(emptyList(), listOf(WasmValueType.I32)), suspendingImport(stack, unwind) { value() })

/**
 * export [name] を呼び、巻き戻して戻るたびに巻き直して、最後まで動かした結果を返す（変換していないモジュールは 1 回呼ぶだけ）。
 * [fuel] があれば、巻き直しの前に燃料の残りをそれにする。[beforeRewind] は、巻き直しの前（状態を変える前）に、何回目か（1 から）を渡して呼ぶ
 */
internal fun WasmInstance.callRewinding(name: String, vararg args: Long, fuel: Long? = null, beforeRewind: (round: Int) -> Unit = {}): LongArray =
    rewinding({ fuel }, beforeRewind) { call(name, *args) }

/** [callRewinding] のループ。[call] は export の呼び出し、[fuel] は巻き直しごとに入れる燃料の残り（`null` なら変えない） */
internal inline fun <T> WasmInstance.rewinding(fuel: () -> Long?, beforeRewind: (round: Int) -> Unit = {}, call: () -> T): T {
    var result = call()
    var round = 0
    while (module.isAsyncified && asyncState == WasmAsyncState.UNWINDING) {
        beforeRewind(++round)
        asyncState = WasmAsyncState.REWINDING
        // 計測コードは残りをローカルに控えるので、呼び直す前に入れる
        fuel()?.let { this.fuel = it }
        result = call()
    }
    return result
}
