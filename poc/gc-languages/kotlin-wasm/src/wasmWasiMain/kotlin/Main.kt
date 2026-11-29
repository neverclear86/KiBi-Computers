// #1071 の素材: 実際の GC 言語のモジュールの形（クラスの階層、open・interface のメソッド、コレクション、ラムダ、
// 文字列テンプレート、例外、標準ライブラリ）を一通り使う、中くらいのプログラム。小さな式の言語の字句解析・構文解析・評価と、
// 在庫の集計をして、結果を標準出力に書く。

// ---- 式の言語 ----

sealed class Token {
    data class Num(val value: Long) : Token()
    data class Ident(val name: String) : Token()
    data class Op(val symbol: Char) : Token()
    object LParen : Token()
    object RParen : Token()
    object Comma : Token()
    object End : Token()
}

class ParseException(message: String, val position: Int) : Exception("$message (at $position)")

class EvalException(message: String) : RuntimeException(message)

class Lexer(private val text: String) {
    private var pos = 0

    fun tokens(): List<Token> {
        val out = mutableListOf<Token>()
        while (true) {
            val t = next()
            out += t
            if (t == Token.End) return out
        }
    }

    private fun next(): Token {
        while (pos < text.length && text[pos].isWhitespace()) pos++
        if (pos >= text.length) return Token.End
        val c = text[pos]
        return when {
            c.isDigit() -> {
                val start = pos
                while (pos < text.length && text[pos].isDigit()) pos++
                Token.Num(text.substring(start, pos).toLong())
            }
            c.isLetter() -> {
                val start = pos
                while (pos < text.length && (text[pos].isLetterOrDigit() || text[pos] == '_')) pos++
                Token.Ident(text.substring(start, pos))
            }
            c == '(' -> { pos++; Token.LParen }
            c == ')' -> { pos++; Token.RParen }
            c == ',' -> { pos++; Token.Comma }
            c in "+-*/%^<>=" -> { pos++; Token.Op(c) }
            else -> throw ParseException("unexpected character '$c'", pos)
        }
    }
}

interface Expr {
    fun eval(env: Env): Long
    fun <R> accept(visitor: ExprVisitor<R>): R
}

interface ExprVisitor<R> {
    fun visitNum(e: NumExpr): R
    fun visitVar(e: VarExpr): R
    fun visitBinary(e: BinaryExpr): R
    fun visitCall(e: CallExpr): R
    fun visitNeg(e: NegExpr): R
}

class NumExpr(val value: Long) : Expr {
    override fun eval(env: Env): Long = value
    override fun <R> accept(visitor: ExprVisitor<R>): R = visitor.visitNum(this)
}

class VarExpr(val name: String) : Expr {
    override fun eval(env: Env): Long = env.lookup(name)
    override fun <R> accept(visitor: ExprVisitor<R>): R = visitor.visitVar(this)
}

class NegExpr(val inner: Expr) : Expr {
    override fun eval(env: Env): Long = -inner.eval(env)
    override fun <R> accept(visitor: ExprVisitor<R>): R = visitor.visitNeg(this)
}

enum class BinOp(val symbol: Char, val precedence: Int, val apply: (Long, Long) -> Long) {
    LT('<', 1, { a, b -> if (a < b) 1 else 0 }),
    GT('>', 1, { a, b -> if (a > b) 1 else 0 }),
    EQ('=', 1, { a, b -> if (a == b) 1 else 0 }),
    ADD('+', 2, { a, b -> a + b }),
    SUB('-', 2, { a, b -> a - b }),
    MUL('*', 3, { a, b -> a * b }),
    DIV('/', 3, { a, b -> if (b == 0L) throw EvalException("division by zero") else a / b }),
    MOD('%', 3, { a, b -> if (b == 0L) throw EvalException("division by zero") else a % b }),
    POW('^', 4, { a, b ->
        var r = 1L
        repeat(b.toInt()) { r *= a }
        r
    }),
    ;

    companion object {
        fun of(symbol: Char): BinOp = entries.firstOrNull { it.symbol == symbol } ?: throw EvalException("unknown operator $symbol")
    }
}

class BinaryExpr(val op: BinOp, val left: Expr, val right: Expr) : Expr {
    override fun eval(env: Env): Long = op.apply(left.eval(env), right.eval(env))
    override fun <R> accept(visitor: ExprVisitor<R>): R = visitor.visitBinary(this)
}

class CallExpr(val name: String, val args: List<Expr>) : Expr {
    override fun eval(env: Env): Long {
        val f = env.function(name)
        val values = args.map { it.eval(env) }
        if (values.size != f.arity) throw EvalException("$name expects ${f.arity} arguments, got ${values.size}")
        return f.invoke(values)
    }

    override fun <R> accept(visitor: ExprVisitor<R>): R = visitor.visitCall(this)
}

class Parser(private val tokens: List<Token>) {
    private var pos = 0

    fun parse(): Expr {
        val e = expression(0)
        if (peek() != Token.End) throw ParseException("trailing input", pos)
        return e
    }

    private fun peek(): Token = tokens[pos]

    private fun advance(): Token = tokens[pos++]

    private fun expression(minPrecedence: Int): Expr {
        var left = unary()
        while (true) {
            val t = peek()
            if (t !is Token.Op) break
            val op = BinOp.of(t.symbol)
            if (op.precedence < minPrecedence) break
            advance()
            val nextMin = if (op == BinOp.POW) op.precedence else op.precedence + 1
            left = BinaryExpr(op, left, expression(nextMin))
        }
        return left
    }

    private fun unary(): Expr {
        val t = peek()
        if (t is Token.Op && t.symbol == '-') {
            advance()
            return NegExpr(unary())
        }
        return primary()
    }

    private fun primary(): Expr = when (val t = advance()) {
        is Token.Num -> NumExpr(t.value)
        is Token.Ident -> if (peek() == Token.LParen) {
            advance()
            val args = mutableListOf<Expr>()
            if (peek() != Token.RParen) {
                while (true) {
                    args += expression(0)
                    if (peek() != Token.Comma) break
                    advance()
                }
            }
            if (advance() != Token.RParen) throw ParseException("expected ')'", pos)
            CallExpr(t.name, args)
        } else {
            VarExpr(t.name)
        }
        Token.LParen -> expression(0).also { if (advance() != Token.RParen) throw ParseException("expected ')'", pos) }
        else -> throw ParseException("unexpected token $t", pos)
    }
}

fun interface Builtin {
    fun call(args: List<Long>): Long
}

class Function(val arity: Int, private val body: Builtin) {
    fun invoke(args: List<Long>): Long = body.call(args)
}

open class Env(private val parent: Env? = null) {
    private val vars = HashMap<String, Long>()
    private val functions = LinkedHashMap<String, Function>()

    open fun lookup(name: String): Long = vars[name] ?: parent?.lookup(name) ?: throw EvalException("undefined variable $name")

    fun define(name: String, value: Long) {
        vars[name] = value
    }

    fun defineFunction(name: String, arity: Int, body: Builtin) {
        functions[name] = Function(arity, body)
    }

    fun function(name: String): Function = functions[name] ?: parent?.function(name) ?: throw EvalException("undefined function $name")

    fun names(): Set<String> = vars.keys + functions.keys + (parent?.names() ?: emptySet())
}

class TracingEnv(parent: Env, private val log: MutableList<String>) : Env(parent) {
    override fun lookup(name: String): Long = super.lookup(name).also { log += "read $name=$it" }
}

class Printer : ExprVisitor<String> {
    override fun visitNum(e: NumExpr): String = e.value.toString()
    override fun visitVar(e: VarExpr): String = e.name
    override fun visitBinary(e: BinaryExpr): String = "(${e.left.accept(this)} ${e.op.symbol} ${e.right.accept(this)})"
    override fun visitCall(e: CallExpr): String = "${e.name}(${e.args.joinToString(", ") { it.accept(this) }})"
    override fun visitNeg(e: NegExpr): String = "-${e.inner.accept(this)}"
}

class DepthCounter : ExprVisitor<Int> {
    override fun visitNum(e: NumExpr): Int = 1
    override fun visitVar(e: VarExpr): Int = 1
    override fun visitBinary(e: BinaryExpr): Int = 1 + maxOf(e.left.accept(this), e.right.accept(this))
    override fun visitCall(e: CallExpr): Int = 1 + (e.args.maxOfOrNull { it.accept(this) } ?: 0)
    override fun visitNeg(e: NegExpr): Int = 1 + e.inner.accept(this)
}

class ConstantFolder : ExprVisitor<Expr> {
    override fun visitNum(e: NumExpr): Expr = e
    override fun visitVar(e: VarExpr): Expr = e
    override fun visitNeg(e: NegExpr): Expr {
        val inner = e.inner.accept(this)
        return if (inner is NumExpr) NumExpr(-inner.value) else NegExpr(inner)
    }

    override fun visitBinary(e: BinaryExpr): Expr {
        val l = e.left.accept(this)
        val r = e.right.accept(this)
        return if (l is NumExpr && r is NumExpr) {
            try {
                NumExpr(e.op.apply(l.value, r.value))
            } catch (ex: EvalException) {
                BinaryExpr(e.op, l, r)
            }
        } else {
            BinaryExpr(e.op, l, r)
        }
    }

    override fun visitCall(e: CallExpr): Expr = CallExpr(e.name, e.args.map { it.accept(this) })
}

fun standardEnv(): Env = Env().apply {
    define("answer", 42)
    defineFunction("max", 2) { (a, b) -> maxOf(a, b) }
    defineFunction("min", 2) { (a, b) -> minOf(a, b) }
    defineFunction("abs", 1) { (a) -> if (a < 0) -a else a }
    defineFunction("fib", 1) { (n) ->
        var a = 0L
        var b = 1L
        repeat(n.toInt()) {
            val t = a + b
            a = b
            b = t
        }
        a
    }
    defineFunction("sum", 3) { args -> args.sum() }
    defineFunction("gcd", 2) { (x, y) ->
        var a = x
        var b = y
        while (b != 0L) {
            val t = a % b
            a = b
            b = t
        }
        a
    }
}

// ---- 在庫の集計 ----

enum class Category { TOOL, FOOD, BLOCK, MACHINE }

abstract class Item(val name: String, val category: Category) : Comparable<Item> {
    abstract val unitPrice: Int
    open fun describe(): String = "$name [$category] @ $unitPrice"
    override fun compareTo(other: Item): Int = compareValuesBy(this, other, { it.category }, { it.name })
}

class Tool(name: String, val durability: Int) : Item(name, Category.TOOL) {
    override val unitPrice: Int get() = durability / 10 + 5
    override fun describe(): String = super.describe() + " durability=$durability"
}

class Food(name: String, val saturation: Double) : Item(name, Category.FOOD) {
    override val unitPrice: Int get() = (saturation * 3).toInt() + 1
}

class Block(name: String, val hardness: Float) : Item(name, Category.BLOCK) {
    override val unitPrice: Int get() = (hardness * 2).toInt() + 1
}

class Machine(name: String, val energyPerTick: Int, val parts: List<Item>) : Item(name, Category.MACHINE) {
    override val unitPrice: Int get() = parts.sumOf { it.unitPrice } * 2 + energyPerTick
    override fun describe(): String = super.describe() + " parts=${parts.joinToString("/") { it.name }}"
}

data class Stack(val item: Item, val count: Int)

class Inventory {
    private val slots = ArrayList<Stack>()

    fun add(item: Item, count: Int): Inventory {
        require(count > 0) { "count must be positive: $count" }
        val i = slots.indexOfFirst { it.item.name == item.name }
        if (i >= 0) slots[i] = slots[i].copy(count = slots[i].count + count) else slots += Stack(item, count)
        return this
    }

    fun remove(name: String, count: Int) {
        val i = slots.indexOfFirst { it.item.name == name }
        check(i >= 0) { "no item $name" }
        val left = slots[i].count - count
        if (left < 0) throw IllegalStateException("not enough $name: ${slots[i].count} < $count")
        if (left == 0) slots.removeAt(i) else slots[i] = slots[i].copy(count = left)
    }

    fun totalValue(): Long = slots.fold(0L) { acc, s -> acc + s.item.unitPrice.toLong() * s.count }

    fun byCategory(): Map<Category, List<Stack>> = slots.groupBy { it.item.category }

    fun sorted(): List<Stack> = slots.sortedWith(compareBy<Stack> { it.item }.thenByDescending { it.count })

    fun report(): String = buildString {
        for ((category, stacks) in byCategory().entries.sortedBy { it.key }) {
            appendLine("== $category (${stacks.sumOf { it.count }}) ==")
            for (s in stacks.sortedBy { it.item.name }) appendLine("  ${s.count} x ${s.item.describe()}")
        }
        appendLine("total value: ${totalValue()}")
    }
}

fun main() {
    val env = standardEnv()
    val programs = listOf(
        "1 + 2 * 3",
        "(1 + 2) * 3 ^ 2",
        "max(answer, fib(20)) - min(3, 4)",
        "gcd(1071, 462) + abs(-5)",
        "sum(1, 2, 3) * x",
        "10 / (5 - 5)",
        "undefined + 1",
        "2 ^ 3 ^ 2",
        "1 < 2 = 1",
        "max(1)",
        "3 # 4",
    )
    val log = mutableListOf<String>()
    val traced = TracingEnv(env, log).apply { define("x", 7) }
    val printer = Printer()
    var ok = 0
    for (source in programs) {
        try {
            val expr = Parser(Lexer(source).tokens()).parse()
            val folded = expr.accept(ConstantFolder())
            val value = expr.eval(traced)
            ok++
            println("${expr.accept(printer)} => ${folded.accept(printer)} = $value (depth ${expr.accept(DepthCounter())})")
        } catch (e: ParseException) {
            println("parse error: ${e.message} at ${e.position}")
        } catch (e: EvalException) {
            println("eval error: ${e.message}")
        }
    }
    println("ok=$ok/${programs.size}, reads=${log.size}, names=${traced.names().sorted().joinToString()}")

    val pickaxe = Tool("pickaxe", 250)
    val bread = Food("bread", 6.0)
    val stone = Block("stone", 1.5f)
    val furnace = Machine("electric_furnace", 32, listOf(stone, stone, pickaxe))
    val inv = Inventory()
        .add(pickaxe, 2)
        .add(bread, 16)
        .add(stone, 64)
        .add(furnace, 1)
        .add(bread, 8)
    try {
        inv.remove("bread", 30)
    } catch (e: IllegalStateException) {
        println("error: ${e.message}")
    }
    inv.remove("stone", 4)
    print(inv.report())
    val top = inv.sorted().take(2).map { "${it.item.name}:${it.count}" }
    println("top=$top")
    val words = "the quick brown fox jumps over the lazy dog the end".split(' ')
    val freq = words.groupingBy { it }.eachCount().entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
    println(freq.take(3).joinToString { "${it.key}=${it.value}" })
    val seq = generateSequence(1) { it * 3 }.takeWhile { it < 10_000 }.filter { it % 2 == 1 }.toList()
    println("seq=$seq sum=${seq.sum()} avg=${seq.average()}")
}
