package pro.ikili.kibicomputers.core.log

/**
 * 同じもの（モジュールのハッシュなど）のログを1回だけ出すための、最近の [limit] 個の覚え。あふれたら、最も前に使ったものから忘れる。
 * どのスレッドから呼んでもよい。
 */
internal class RecentKeys<K : Any>(private val limit: Int = DEFAULT_LIMIT) {
    private val keys = object : LinkedHashMap<K, Unit>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Unit>?): Boolean = size > limit
    }

    /** [key] を覚える。もう覚えていれば `false` */
    fun add(key: K): Boolean = synchronized(keys) { keys.put(key, Unit) == null }

    companion object {
        /** 覚えておく数の既定 */
        const val DEFAULT_LIMIT: Int = 1024
    }
}
