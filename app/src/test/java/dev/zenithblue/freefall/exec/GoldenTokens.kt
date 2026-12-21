package dev.zenithblue.freefall.exec

import java.io.File

/**
 * `tools/tests/golden_v1/token_counts.tsv`: every element line the reference converter asked
 * the model's tokenizer about, with its number of tokens (`<tokens><TAB><line>`). The unit
 * tests have no tokenizer, so they count with this table; `tools/native_test.sh --model` checks
 * that the app's tokenizer (llama.cpp) gives the same number for every row.
 */
object GoldenTokens {
    val dir: File = sequenceOf(File("../tools/tests/golden_v1"), File("tools/tests/golden_v1")).first { it.isDirectory }

    /** line -> tokens of the line with its newline. Only "\n" ends a row (a line may hold U+2028). */
    val table: Map<String, Int> by lazy {
        File(dir, "token_counts.tsv").readText(Charsets.UTF_8).split("\n").filter { it.isNotEmpty() }.associate {
            val tab = it.indexOf('\t')
            it.substring(tab + 1) to it.substring(0, tab).toInt()
        }
    }

    /**
     * What [PromptV1.render] takes as `count`. Fails for anything the table does not hold, and
     * for anything that is not one line with its newline. [asked] collects the lines.
     */
    fun counter(asked: MutableSet<String>? = null): (String) -> Int = { text ->
        check(text.endsWith("\n") && text.indexOf('\n') == text.length - 1) { "not one line with its newline: $text" }
        val line = text.dropLast(1)
        asked?.add(line)
        table[line] ?: error("token_counts.tsv has no row for the line: $line (run tools/executor_v1/make_golden.py --tokenizer …)")
    }
}
