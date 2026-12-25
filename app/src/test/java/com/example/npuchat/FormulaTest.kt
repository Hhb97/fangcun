package com.example.npuchat

import org.junit.Assert.assertEquals
import org.junit.Test

class FormulaTest {
    /** 用 # 代替美元符号，免得和 Kotlin 的字符串模板混淆。 */
    private fun check(expected: String, source: String) =
        assertEquals(expected.replace('#', '$'), Formula.readable(source.replace('#', '$')))

    @Test
    fun convertsWhatModelsWrite() {
        check("涨价金额：200 × 20% = 200 × 0.20 = 40 元", """涨价金额：#200 \times 20\% = 200 \times 0.20 = 40# 元""")
        check("T = 24/2 = 12", """##T = \frac{24}{2} = 12##""")
        check("鸡的数量为 C（只）", "鸡的数量为 #C#（只）")
        check("因为 1 小于 9", "因为 #1# 小于 #9#")
        check("2(35 - T) + 4T = 94", "##2(35 - T) + 4T = 94##")
        check("E = mc²", """\[E = mc^2\]""")
        check("x² + y₁ = 10⁻³", "#x^2 + y_1 = 10^{-3}#")
        check("90°", """#90^\circ#""")
        check("速度 = 路程/时间", """#\text{速度} = \frac{\text{路程}}{\text{时间}}#""")
    }

    @Test
    fun keepsMeaningOfNestedParts() {
        check("(a + b)/(2c)", """\(\frac{a + b}{2c}\)""")
        check("√2 ≈ 1.41，√(x + 1)", """#\sqrt{2} \approx 1.41#，#\sqrt{x + 1}#""")
        check("x = (-b ± √(b² - 4ac))/(2a)", """#x = \frac{-b \pm \sqrt{b^2 - 4ac}}{2a}#""")
        check("e^(kt)", "#e^{kt}#")
    }

    @Test
    fun leavesOtherTextAlone() {
        for (text in listOf("一杯 #5，两杯 #10。", "价格从 #5 涨到 #6 了", "用 `#HOME` 和 `#PATH`", """C:\Users\me""", "没有公式", "还没写完 #x + "))
            check(text, text)
    }
}
