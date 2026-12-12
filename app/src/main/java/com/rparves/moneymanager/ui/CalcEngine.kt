package com.rparves.moneymanager.ui

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * Tiny calculator used on the Add/Edit screen.
 *
 * The expression is kept as display text using the symbols + − × ÷ and %.
 * × and ÷ bind tighter than + and −. A percent works like a pocket calculator:
 * "500 + 10%" = 550, "500 − 10%" = 450, "200 × 15%" = 30, "15%" = 0.15.
 */
object CalcEngine {
    const val PLUS = '+'
    const val MINUS = '−'
    const val TIMES = '×'
    const val DIVIDE = '÷'
    const val PERCENT = '%'
    private val OPS = setOf(PLUS, MINUS, TIMES, DIVIDE)
    private const val MAX_LEN = 60
    private val MC = MathContext.DECIMAL64

    fun isOp(c: Char) = c in OPS

    /** The number being typed at the end of the expression (digits and dot). */
    private fun lastNumber(expr: String): String = expr.takeLastWhile { it.isDigit() || it == '.' }

    fun press(expr: String, key: String): String = when (key) {
        "C" -> ""
        "⌫" -> expr.dropLast(1)
        "." -> {
            val n = lastNumber(expr)
            when {
                expr.length >= MAX_LEN || n.contains('.') -> expr
                expr.lastOrNull() == PERCENT -> expr
                n.isEmpty() -> expr + "0."
                else -> "$expr."
            }
        }
        "%" -> {
            val last = expr.lastOrNull()
            if (last != null && (last.isDigit()) && expr.length < MAX_LEN) "$expr%" else expr
        }
        "+", "−", "×", "÷" -> {
            val op = key[0]
            val last = expr.lastOrNull()
            when {
                last == null -> expr // nothing to operate on yet
                isOp(last) -> expr.dropLast(1) + op // swap operator
                last == '.' -> expr.dropLast(1) + op
                expr.length >= MAX_LEN -> expr
                else -> expr + op
            }
        }
        else -> { // digits, "0" and "00"
            if (key.isEmpty() || !key.all { it.isDigit() }) expr
            else {
                val n = lastNumber(expr)
                when {
                    expr.length + key.length > MAX_LEN -> expr
                    expr.lastOrNull() == PERCENT -> expr // need an operator after %
                    n == "0" -> expr.dropLast(1) + key.trimStart('0').ifEmpty { "0" } // no leading zeros
                    n.isEmpty() && key == "00" -> expr + "0"
                    else -> expr + key
                }
            }
        }
    }

    /** Result of the expression, ignoring a dangling operator or dot. Null when empty or invalid. */
    fun evaluate(expr: String): Result? {
        var e = expr
        while (e.isNotEmpty() && (isOp(e.last()) || e.last() == '.')) e = e.dropLast(1)
        if (e.isEmpty()) return null
        return try {
            val p = Parser(e)
            val v = p.expression()
            if (!p.done()) null else Result(v, null)
        } catch (_: ArithmeticException) {
            Result(null, "Can't divide by zero")
        } catch (_: IllegalStateException) {
            null
        }
    }

    data class Result(val value: BigDecimal?, val error: String?)

    /** Plain string for the amount field: up to 2 decimals, no grouping. */
    fun toAmount(v: BigDecimal): String = v.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().let {
        if (it.scale() < 0) it.setScale(0) else it
    }.toPlainString()

    /** Readable number for the calculator display, e.g. 12,345.5 */
    fun pretty(v: BigDecimal): String {
        val f = DecimalFormat("#,##0.########", DecimalFormatSymbols(Locale.US))
        f.roundingMode = RoundingMode.HALF_UP
        return f.format(v)
    }

    /** Adds thousands separators to the numbers inside an expression for display. */
    fun prettyExpr(expr: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < expr.length) {
            val c = expr[i]
            if (c.isDigit()) {
                var j = i
                while (j < expr.length && expr[j].isDigit()) j++
                val digits = expr.substring(i, j)
                out.append(String.format(Locale.US, "%,d", digits.toBigInteger()))
                // keep leading zeros typed after a dot untouched
                i = j
                if (i < expr.length && expr[i] == '.') {
                    var k = i + 1
                    while (k < expr.length && expr[k].isDigit()) k++
                    out.append(expr, i, k)
                    i = k
                }
            } else {
                out.append(c); i++
            }
        }
        return out.toString().replace("+", " + ").replace("−", " − ").replace("×", " × ").replace("÷", " ÷ ")
    }

    private class Parser(val s: String) {
        var i = 0
        fun done() = i >= s.length

        // expression = term (('+' | '−') term)*
        fun expression(): BigDecimal {
            var acc = term().value
            while (!done() && (s[i] == PLUS || s[i] == MINUS)) {
                val op = s[i++]
                val t = term()
                // "a + b%" means a + (a × b / 100)
                val rhs = if (t.barePercent) acc.multiply(t.value, MC) else t.value
                acc = if (op == PLUS) acc.add(rhs, MC) else acc.subtract(rhs, MC)
            }
            return acc
        }

        class Term(val value: BigDecimal, val barePercent: Boolean)

        // term = factor (('×' | '÷') factor)*
        fun term(): Term {
            val first = factor()
            var acc = first.first
            var single = true
            while (!done() && (s[i] == TIMES || s[i] == DIVIDE)) {
                single = false
                val op = s[i++]
                val f = factor().first
                acc = if (op == TIMES) acc.multiply(f, MC) else {
                    if (f.signum() == 0) throw ArithmeticException("div0")
                    acc.divide(f, MC)
                }
            }
            return Term(acc, single && first.second)
        }

        // factor = number '%'?
        fun factor(): Pair<BigDecimal, Boolean> {
            val start = i
            while (!done() && (s[i].isDigit() || s[i] == '.')) i++
            check(i > start) { "number expected" }
            var v = s.substring(start, i).toBigDecimalOrNull() ?: error("bad number")
            var pct = false
            if (!done() && s[i] == PERCENT) {
                i++; pct = true
                v = v.divide(BigDecimal(100), MC)
            }
            return v to pct
        }
    }
}
