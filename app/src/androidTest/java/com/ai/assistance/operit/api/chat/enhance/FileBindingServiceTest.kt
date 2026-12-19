package com.ai.assistance.operit.api.chat.enhance

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FileBindingServiceTest {

    private lateinit var fileBindingService: FileBindingService

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        fileBindingService = FileBindingService(context)
    }

    // The public API locates edits by content. Use the original fixture's line
    // ranges only to extract the OLD text, never to apply the edits in the test.
    private fun String.block(first: Int, last: Int): String =
        lines().subList(first - 1, last).joinToString("\n")

    private fun replace(old: String, new: String) =
        FileBindingService.StructuredEditOperation(FileBindingService.StructuredEditAction.REPLACE, old, new)

    private fun delete(old: String) =
        FileBindingService.StructuredEditOperation(FileBindingService.StructuredEditAction.DELETE, old)

    // Insertion keeps a unique anchor and appends the extra lines to it.
    private fun insertAfter(anchor: String, extra: String) = replace(anchor, "$anchor\n$extra")

    private fun applyEdits(
        originalContent: String,
        operations: List<FileBindingService.StructuredEditOperation>
    ): Pair<Boolean, String> = runBlocking {
        val (content, diff) = fileBindingService.processFileBindingOperations(originalContent, operations)
        val success = content != originalContent && !diff.startsWith("Error:")
        success to content
    }

    @Test
    fun testComplexMixedOperations_ShouldApplyCorrectly() {
        // Original file content (13 lines)
        val originalContent = """fun main() {
    println("Hello, Original World!")
    // This is a comment
    val x = 10
    val y = 20
    val z = x + y
    println("The sum is " + z)
    // Another comment
    for (i in 1..5) {
        println(i)
    }
    println("End of program")
}"""

        val operations = listOf(
            delete(originalContent.block(9, 11)),
            replace(
                originalContent.block(4, 6),
                """    val x = 100
    val y = 200
    val sum = x + y"""
            ),
            insertAfter(
                "fun main() {",
                """    // This is an inserted line
    val insertedVar = "I'm new here!"
""".removeSuffix("\n")
            ),
            insertAfter(originalContent.block(12, 13), "// This is the final line.")
        )

        // Expected result after applying all operations
        val expectedContent = """fun main() {
    // This is an inserted line
    val insertedVar = "I'm new here!"
    println("Hello, Original World!")
    // This is a comment
    val x = 100
    val y = 200
    val sum = x + y
    println("The sum is " + z)
    // Another comment
    println("End of program")
}
// This is the final line."""

        val (success, resultContent) = applyEdits(originalContent, operations)

        assertEquals(true, success)
        assertEquals(expectedContent, resultContent)
    }

    @Test
    fun testBoundaryOperations_AtStartAndEndOfFile() {
        val originalContent = """
line 1
line 2
line 3
line 4
line 5
        """.trimIndent()

        // The append must survive deletion of the last two original lines.
        val operations = listOf(
            replace("line 1", "First line replaced"),
            insertAfter("line 5", "Appended after last line"),
            delete("line 4\nline 5")
        )

        val expectedContent = """
First line replaced
line 2
line 3
Appended after last line
        """.trimIndent()

        val (success, resultContent) = applyEdits(originalContent, operations)
        assertEquals(true, success)
        assertEquals(expectedContent, resultContent.trim())
    }

    @Test
    fun testInsertOnlyOperations_InMiddleOfFile() {
        val originalContent = """
Line 1
Line 2
Line 5
Line 6
        """.trimIndent()

        val operations = listOf(insertAfter("Line 2", "Line 3\nLine 4"))

        val expectedContent = """
Line 1
Line 2
Line 3
Line 4
Line 5
Line 6
        """.trimIndent()

        val (success, resultContent) = applyEdits(originalContent, operations)
        assertEquals(true, success)
        assertEquals(expectedContent, resultContent.trim())
    }

    @Test
    fun testFuzzyReplace_ShouldNotEarlyStopOnWrongWindowSize() = runBlocking {
        val originalContent = """
<div id=\"catDetail\" class=\"cat-detail\">
    <p>点击上面的小猫图片查看详细信息</p>
</div>
</div>
</div>
</div>
</div>
<script src=\"js/app.js\"></script>
        """.trimIndent()

        val oldContent = """
<div id=\"catDetail\" class=\"cat-detail\">
    <p>点击上面的小猫图片查看详细信息</p>
</div>
</div>
</div>
</div>
</div>
        """.trimIndent()

        val newContent = """
<div id=\"catDetail\" class=\"cat-detail\">
    <p>点击上面的小猫图片查看详细信息</p>
</div>
</div>
        """.trimIndent()

        val (resultContent, _) = fileBindingService.processFileBindingOperations(
            originalContent = originalContent,
            operations =
                listOf(
                    FileBindingService.StructuredEditOperation(
                        action = FileBindingService.StructuredEditAction.REPLACE,
                        oldContent = oldContent,
                        newContent = newContent
                    )
                )
        )

        val expectedContent = """
<div id=\"catDetail\" class=\"cat-detail\">
    <p>点击上面的小猫图片查看详细信息</p>
</div>
</div>
<script src=\"js/app.js\"></script>
        """.trimIndent()

        assertEquals(expectedContent, resultContent.trim())
    }

    @Test
    fun testHighComplexityMixedOperations_ShouldSucceed() {
        val originalContent = """
fun main() {
    println("Hello, World!")

    val x = 10
    val y = 20

    if (x > 5) {
        println("x is greater than 5")
    } else {
        println("x is not greater than 5")
    }

    for (i in 1..5) {
        println("loop iteration ${"$"}i")
    }

    // This is a comment
    val z = x + y
    println("Result: ${"$"}z")
}
        """.trimIndent()

        val operations = listOf(
            replace("""    println("Hello, World!")""", """    println("Hello, Complex World!")"""),
            insertAfter(
                originalContent.block(5, 6),
                """    // A new check
    if (y == 20) {
        println("y is 20!")
    }"""
            ),
            delete(originalContent.block(7, 11)),
            replace(
                originalContent.block(13, 15),
                """    // New loop
    (1..3).forEach {
        println("New iteration ${"$"}it")
    }"""
            ),
            insertAfter(
                "    val z = x + y",
                """    val a = z * 2
    println("New value: ${"$"}a")"""
            )
        )

        val expectedContent = """
fun main() {
    println("Hello, Complex World!")

    val x = 10
    val y = 20

    // A new check
    if (y == 20) {
        println("y is 20!")
    }

    // New loop
    (1..3).forEach {
        println("New iteration ${"$"}it")
    }

    // This is a comment
    val z = x + y
    val a = z * 2
    println("New value: ${"$"}a")
    println("Result: ${"$"}z")
}
        """.trimIndent()

        val (success, resultContent) = applyEdits(originalContent, operations)
        assertEquals(true, success)
        assertEquals(expectedContent, resultContent.trim())
    }

    @Test
    fun testExtremeComplexity_TortureTest() {
        val originalContent = """
// File: Calculator.kt
package com.example.math

class Calculator {
    private var lastResult: Double = 0.0

    /**
     * Adds two integers and returns the sum.
     * Also updates the lastResult.
     */
    fun add(a: Int, b: Int): Int {
        val result = a + b
        lastResult = result.toDouble()
        return result
    }

    /*
     * This is a block comment
     * for the subtract function.
     */
    fun subtract(a: Int, b: Int): Int {
        // Simple subtraction
        val result = a - b
        lastResult = result.toDouble()
        return result
    }

    fun multiply(a: Int, b: Int): Int {
        return a * b
    }

    fun getLastResult(): Double {
        return lastResult
    }
}
        """.trimIndent()

        val operations = listOf(
            replace(
                originalContent.block(1, 4),
                """// File: AdvancedCalculator.kt
package com.example.adv_math

class AdvancedCalculator {"""
            ),
            insertAfter(originalContent.block(12, 13), "        // A new comment line"),
            replace(
                originalContent.block(21, 26),
                """    fun subtract(a: Int, b: Int): Int {
        // A more complex subtraction
        val result = a - b - 1
        lastResult = result.toDouble()
        return result
    }"""
            ),
            delete(originalContent.block(28, 31)),
            insertAfter(
                originalContent.block(32, 34),
                """    fun power(base: Double, exp: Double): Double {
        return Math.pow(base, exp)
    }"""
            )
        )

        val expectedContent = """
// File: AdvancedCalculator.kt
package com.example.adv_math

class AdvancedCalculator {
    private var lastResult: Double = 0.0

    /**
     * Adds two integers and returns the sum.
     * Also updates the lastResult.
     */
    fun add(a: Int, b: Int): Int {
        val result = a + b
        lastResult = result.toDouble()
        // A new comment line
        return result
    }

    /*
     * This is a block comment
     * for the subtract function.
     */
    fun subtract(a: Int, b: Int): Int {
        // A more complex subtraction
        val result = a - b - 1
        lastResult = result.toDouble()
        return result
    }

    fun getLastResult(): Double {
        return lastResult
    }
    fun power(base: Double, exp: Double): Double {
        return Math.pow(base, exp)
    }
}
        """.trimIndent()

        val (success, resultContent) = applyEdits(originalContent, operations)
        assertEquals(true, success)
        assertEquals(expectedContent, resultContent.trim())
    }
}
