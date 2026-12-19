package io.b0xp.kohako.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TD-02: 0.2.0 は起動直後に落ちた。原因は Registration の正規表現の `}`（エスケープなし）で、
 * JVM の java.util.regex は文字として通すが、Android の正規表現（ICU）は構文エラーにする
 * （PatternSyntaxException → ExceptionInInitializerError）。JVM の単体テストでは再現しないので、
 * アプリの全ソースの正規表現の文字列を読み、`{` `}` が「エスケープ済み」か「回数指定 {n} {n,} {n,m}」の
 * どちらかであることを確かめる（仕様 relay-spec.md「中継アプリ」7）。
 */
class RegexPortabilityTest {
    private val raw = Regex("Regex\\(\"\"\"(.*?)\"\"\"")
    private val plain = Regex("Regex\\(\"((?:[^\"\\\\]|\\\\.)*)\"")
    private val quantifier = Regex("^\\{[0-9]+(,[0-9]*)?\\}")

    /** `{` `}` がエスケープ済みか回数指定だけなら null、そうでなければ問題の位置を返す。 */
    private fun braceProblem(pattern: String): Int? {
        var i = 0
        while (i < pattern.length) {
            val c = pattern[i]
            when {
                c == '\\' -> i += 2
                c == '{' -> {
                    val m = quantifier.find(pattern.substring(i)) ?: return i
                    i += m.value.length
                }
                c == '}' -> return i
                else -> i++
            }
        }
        return null
    }

    private fun patterns(): List<Pair<String, String>> {
        val root = File("src/main/java")
        assertTrue("ソースが見つからない: ${root.absolutePath}", root.isDirectory)
        return root.walk().filter { it.extension == "kt" }.flatMap { f ->
            val text = f.readText()
            raw.findAll(text).map { f.name to it.groupValues[1] } +
                plain.findAll(text).map { f.name to it.groupValues[1].replace("\\\\", "\\") }
        }.toList()
    }

    @Test
    fun `判定そのもの`() {
        assertEquals(null, braceProblem("^[A-Z0-9]{8}$"))
        assertEquals(null, braceProblem("^[A-Za-z0-9-]{8,64}$"))
        assertEquals(null, braceProblem("^\\s*\\{\\s*\"error\"\\s*\\}$"))
        assertEquals(6, braceProblem("^\\s*\\{}"))
        assertEquals(1, braceProblem("a{b"))
    }

    @Test
    fun `アプリの正規表現は Android でも組み立てられる書き方だけ`() {
        val found = patterns()
        assertTrue("正規表現が 1 つも見つからない（読み方が壊れている）", found.size >= 5)
        val bad = found.mapNotNull { (file, p) -> braceProblem(p)?.let { "$file: $p（位置 $it）" } }
        assertTrue("Android（ICU）で構文エラーになる正規表現:\n" + bad.joinToString("\n"), bad.isEmpty())
    }
}
