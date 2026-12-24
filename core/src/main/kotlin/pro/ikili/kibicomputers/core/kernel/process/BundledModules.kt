package pro.ikili.kibicomputers.core.kernel.process

/**
 * MOD に同梱した WASM（標準 OS・testboot のイメージの中のプログラムと lua.wasm）の一覧（#1267）。
 *
 * 一覧は、ビルド（`core/build.gradle.kts` の `bundledModuleHashes`）が同梱物から作る SHA-256（16進小文字。1 行に 1 つ）のリソース [RESOURCE]。
 * 同梱かどうかは、パスでなく中身で見分ける（利用者は `/bin` にも別の物を置ける）。種類が決まっていて全台で共有するので、
 * プログラムのヒープの勘定（[Program.heapWeight]）と読み込みの待ちのバイト数（[ProgramCache]）では 0 と数え、ほかのプログラムが枠を
 * 埋めても標準 OS と Lua が動くようにする。
 *
 * スレッド: どのスレッドから呼んでもよい。
 */
internal object BundledModules {
    /** 一覧のリソース */
    const val RESOURCE: String = "/kibicomputers/bundled-modules.txt"

    private val LOG: System.Logger = System.getLogger("kibicomputers.kernel")

    /** 同梱の WASM の SHA-256（16進小文字）の全部 */
    val hashes: Set<String> by lazy {
        val stream = BundledModules::class.java.getResourceAsStream(RESOURCE)
        if (stream == null) {
            // ビルドの誤り。空のまま動くが、枠が埋まると標準 OS も断られうるので、気付けるように出す（RuntimeSelfCheck でも確かめる）
            LOG.log(System.Logger.Level.ERROR, "同梱の WASM の一覧 $RESOURCE がない。標準 OS のプログラムも、上限のあるヒープの勘定に数える")
            emptySet()
        } else {
            stream.bufferedReader().useLines { lines -> lines.filter { it.isNotEmpty() }.toHashSet() }
        }
    }

    /** 元のバイト列の SHA-256（16進小文字）が [sha256] の WASM は、同梱のものか */
    fun contains(sha256: String): Boolean = sha256 in hashes
}
