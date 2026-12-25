package com.example.npuchat

/** 轻量的语法高亮：只区分注释、字符串、数字和关键字，不做语法分析，没写完的代码也能处理。 */
object CodeHighlighter {
    enum class Kind { COMMENT, STRING, NUMBER, KEYWORD }

    data class Token(val start: Int, val end: Int, val kind: Kind)

    private class Grammar(comment: String, keywords: String, val ignoreCase: Boolean = false) {
        val keywords = keywords.split(' ').toSet()
        val pattern = Regex("($comment)|($STRING)|($NUMBER)|([A-Za-z_]\\w*)")
    }

    private const val STRING =
        "\"\"\"[\\s\\S]*?(?:\"\"\"|$)|'''[\\s\\S]*?(?:'''|$)|\"(?:\\\\.|[^\"\\\\\\n])*\"?|'(?:\\\\.|[^'\\\\\\n])*'?|`[^`]*`?"
    private const val NUMBER = "\\b(?:0[xX][0-9a-fA-F_]+|\\d[\\d_]*(?:\\.\\d+)?(?:[eE][+-]?\\d+)?[fFlLuU]?)\\b"
    private const val BLOCK_COMMENT = "/\\*[\\s\\S]*?(?:\\*/|$)"

    private val cLike = Grammar(
        "//[^\\n]*|$BLOCK_COMMENT",
        "abstract as async await auto bool boolean break byte case catch char class companion const constexpr continue " +
            "data default defer delete do double else enum export extends extern false final finally float fn for from fun " +
            "func function go goto if implements import in inline instanceof int interface internal is let long match mod " +
            "mut namespace new nil null nullptr object open operator override package private protected pub public range " +
            "return sealed self short signed sizeof static string struct super suspend switch template this throw throws " +
            "trait true try type typedef typeof undefined unsigned use using val var virtual void volatile when where while yield",
    )
    private val python = Grammar(
        "#[^\\n]*",
        "False None True and as assert async await break class continue def del elif else except finally for from global " +
            "if import in is lambda nonlocal not or pass raise return self try while with yield",
    )
    private val shell = Grammar(
        "(?<![\\w$])#[^\\n]*",
        "case do done echo elif else end esac exit export fi for function if in local return set sudo then until while",
    )
    private val sql = Grammar(
        "--[^\\n]*|$BLOCK_COMMENT",
        "add all alter and as asc between by case create default delete desc distinct drop else end exists foreign from " +
            "group having in index inner insert into is join key left like limit not null on or order outer primary " +
            "references right select set table then union unique update values view when where with",
        ignoreCase = true,
    )
    private val markup = Grammar("<!--[\\s\\S]*?(?:-->|$)", "")

    private fun grammar(language: String): Grammar? = when (language.lowercase()) {
        "python", "py" -> python
        "bash", "sh", "shell", "zsh", "powershell", "ps1", "yaml", "yml", "toml", "ruby", "rb", "r", "dockerfile", "makefile" -> shell
        "sql", "mysql", "postgresql", "sqlite" -> sql
        "html", "xml", "svg", "vue" -> markup
        "text", "txt", "plaintext", "plain", "output", "console", "markdown", "md" -> null
        else -> cLike
    }

    fun tokens(code: String, language: String): List<Token> {
        val grammar = grammar(language) ?: return emptyList()
        return grammar.pattern.findAll(code).mapNotNull { match ->
            val kind = when {
                match.groups[1] != null -> Kind.COMMENT
                match.groups[2] != null -> Kind.STRING
                match.groups[3] != null -> Kind.NUMBER
                (if (grammar.ignoreCase) match.value.lowercase() else match.value) in grammar.keywords -> Kind.KEYWORD
                else -> return@mapNotNull null
            }
            Token(match.range.first, match.range.last + 1, kind)
        }.toList()
    }
}
