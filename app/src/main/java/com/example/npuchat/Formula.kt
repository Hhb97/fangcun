package com.example.npuchat

/**
 * 把模型输出的 LaTeX 公式改写成普通文字，例如 `$200 \times 20\%$` 变成 200 × 20%。
 * 只求看得懂，不做真正的公式排版；不认识的命令去掉反斜杠后原样保留。
 */
object Formula {
    private val display = Regex("\\$\\$(.+?)\\$\\$|\\\\\\[(.+?)\\\\]", RegexOption.DOT_MATCHES_ALL)
    // 美元符号也用来写价格：开头后面、结尾前面不能有空格，结尾后面不能是数字
    private val inline = Regex("(?<![\\\\$])\\$(?![\\s$])([^$\\n]*?[^\\s\\\\$])\\$(?![\\d$])|\\\\\\((.+?)\\\\\\)")
    private val code = Regex("`[^`\\n]+`")

    private val symbols = mapOf(
        "times" to "×", "div" to "÷", "cdot" to "·", "pm" to "±", "mp" to "∓", "ast" to "*",
        "le" to "≤", "leq" to "≤", "ge" to "≥", "geq" to "≥", "ne" to "≠", "neq" to "≠", "approx" to "≈", "equiv" to "≡", "sim" to "∼",
        "infty" to "∞", "partial" to "∂", "nabla" to "∇", "sum" to "∑", "prod" to "∏", "int" to "∫",
        "to" to "→", "rightarrow" to "→", "leftarrow" to "←", "Rightarrow" to "⇒", "implies" to "⇒", "Leftrightarrow" to "⇔", "iff" to "⇔",
        "therefore" to "∴", "because" to "∵", "in" to "∈", "notin" to "∉", "subset" to "⊂", "cup" to "∪", "cap" to "∩",
        "forall" to "∀", "exists" to "∃", "angle" to "∠", "triangle" to "△", "perp" to "⊥", "parallel" to "∥",
        "circ" to "°", "degree" to "°", "ldots" to "…", "cdots" to "…", "dots" to "…", "hbar" to "ħ",
        "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ε", "varepsilon" to "ε", "theta" to "θ", "lambda" to "λ",
        "mu" to "μ", "nu" to "ν", "pi" to "π", "rho" to "ρ", "sigma" to "σ", "tau" to "τ", "phi" to "φ", "varphi" to "φ", "psi" to "ψ", "omega" to "ω",
        "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Pi" to "Π", "Sigma" to "Σ", "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
        "quad" to "  ", "qquad" to "  ", "left" to "", "right" to "", "displaystyle" to "",
    )
    private const val DIGITS = "0123456789+-=()"
    private val superscripts = (DIGITS + "n").zip("⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻⁼⁽⁾ⁿ").toMap()
    private val subscripts = DIGITS.zip("₀₁₂₃₄₅₆₇₈₉₊₋₌₍₎").toMap()

    private val wrapper = Regex("\\\\(?:text|textbf|mathrm|mathbf|mathit|mathbb|operatorname|boxed)\\s*\\{([^{}]*)\\}")
    private val fraction = Regex("\\\\[dt]?frac\\s*\\{([^{}]*)\\}\\s*\\{([^{}]*)\\}")
    private val root = Regex("\\\\sqrt\\s*\\{([^{}]*)\\}")
    private val script = Regex("([\\^_])(?:\\{([^{}]*)\\}|(\\\\[a-zA-Z]+|[^\\s{}(\\\\]))")
    private val environment = Regex("\\\\(?:begin|end)\\s*\\{[^{}]*\\}")
    private val command = Regex("\\\\([a-zA-Z]+)\\s?")

    /** 单独一个数、一个变量或一个词，不加括号也不会看错。 */
    private val atom = Regex("[\\d.]+%?|[\\u4e00-\\u9fff]+|\\p{L}[₀-₉⁰-⁹²³ⁿ]*")

    /** 改写 [source] 里的公式，行内代码不动。 */
    fun readable(source: String): String {
        if ('$' !in source && '\\' !in source) return source
        val out = StringBuilder()
        var from = 0
        for (match in code.findAll(source)) {
            out.append(replace(source.substring(from, match.range.first))).append(match.value)
            from = match.range.last + 1
        }
        return out.append(replace(source.substring(from))).toString()
    }

    private fun replace(text: String): String {
        fun convert(match: MatchResult) = convert(match.groupValues.drop(1).first { it.isNotEmpty() })
        return inline.replace(display.replace(text, ::convert), ::convert)
    }

    private fun convert(formula: String): String {
        var text = formula.trim().replace(environment, "").replace("\\\\", "\n").replace("&", "")
        // 从最里层的花括号开始，一层层往外换
        while (true) {
            val next = text.replace(wrapper) { it.groupValues[1] }
                .replace(script) { script(it.groupValues[1] == "^", it.groupValues[2] + it.groupValues[3]) }
                .replace(fraction) { "${group(it.groupValues[1])}/${group(it.groupValues[2])}" }
                .replace(root) { "√${group(it.groupValues[1])}" }
            if (next == text) break
            text = next
        }
        return symbols(text)
            .replace(Regex("\\\\([%$#_{}])"), "$1")
            .replace(Regex("\\\\[,;:! ]"), " ")
            .replace(Regex("[{}]"), "")
            .replace(Regex(" {3,}"), "  ").trim()
    }

    private fun symbols(text: String) = text.replace(command) {
        val name = it.groupValues[1]
        val symbol = symbols[name] ?: name
        // 命令后面的空格只是分隔用的，字母类的保留一个，免得连成一串
        if (it.value.endsWith(' ') && symbol.isNotEmpty() && symbol != "°") "$symbol " else symbol
    }

    private fun script(up: Boolean, content: String): String {
        val text = symbols(content).trim()
        if (text == "°") return "°"
        val table = if (up) superscripts else subscripts
        if (text.all { it in table }) return text.map { table.getValue(it) }.joinToString("")
        return (if (up) "^" else "_") + group(text)
    }

    private fun group(text: String) = text.trim().let { if (atom.matches(it)) it else "($it)" }
}
