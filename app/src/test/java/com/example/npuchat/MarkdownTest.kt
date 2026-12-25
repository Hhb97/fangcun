package com.example.npuchat

import com.example.npuchat.CodeHighlighter.Kind
import com.example.npuchat.Markdown.Block
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTest {
    @Test
    fun splitsTextAndCode() = assertEquals(
        listOf(Block.Text("看代码："), Block.Code("java", "int a = 1;\n\nint b;"), Block.Text("结束")),
        Markdown.parse("看代码：\n\n```java\nint a = 1;\n\nint b;\n```\n\n结束"),
    )

    @Test
    fun keepsUnfinishedCodeWhileStreaming() {
        assertEquals(listOf(Block.Code("py", "x = 1")), Markdown.parse("```py\nx = 1"))
        // 结尾的边界只输出了一半
        assertEquals(listOf(Block.Code("py", "x = 1")), Markdown.parse("```py\nx = 1\n``"))
        assertEquals(listOf(Block.Text("好的")), Markdown.parse("好的\n`"))
        assertEquals(listOf(Block.Code("", "")), Markdown.parse("```"))
    }

    @Test
    fun removesListIndentFromCode() = assertEquals(
        listOf(Block.Text("1. 安装"), Block.Code("bash", "if true; then\n  ls\nfi")),
        Markdown.parse("1. 安装\n   ```bash\n   if true; then\n     ls\n   fi\n   ```"),
    )

    @Test
    fun leavesPlainTextAlone() = assertEquals(listOf(Block.Text("用 `a` 和 **b**")), Markdown.parse("用 `a` 和 **b**\n"))

    @Test
    fun highlightsJava() {
        val code = "public int n = 10; // int 注释\nString s = \"return \\\" 1\"; /* 没写完"
        assertEquals(
            listOf(
                "public" to Kind.KEYWORD, "int" to Kind.KEYWORD, "10" to Kind.NUMBER, "// int 注释" to Kind.COMMENT,
                "\"return \\\" 1\"" to Kind.STRING, "/* 没写完" to Kind.COMMENT,
            ),
            highlight(code, "java"),
        )
    }

    @Test
    fun usesCommentStyleOfLanguage() {
        assertEquals(listOf("def" to Kind.KEYWORD, "# 注释" to Kind.COMMENT), highlight("def f(): # 注释", "Python"))
        assertEquals(listOf("SELECT" to Kind.KEYWORD, "-- 注释" to Kind.COMMENT), highlight("SELECT a -- 注释", "sql"))
        assertTrue(highlight("return 1", "text").isEmpty())
    }

    private fun highlight(code: String, language: String) =
        CodeHighlighter.tokens(code, language).map { code.substring(it.start, it.end) to it.kind }
}
