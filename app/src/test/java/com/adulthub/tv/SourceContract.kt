package com.adulthub.tv

import java.io.File
import org.junit.Assert.assertTrue

/**
 * Reading production sources from a unit test.
 *
 * Some guarantees are wiring rather than logic: which callback a screen installs, and in which order a
 * lifecycle branch runs. No JVM test can drive a Compose effect or an ExoPlayer listener, so those are
 * pinned on the shipped text instead. [GradlewPatchTest] reads the packaged scripts the same way.
 */
internal object SourceContract {
    private val root: File by lazy {
        val candidate = File(".").canonicalFile
        if (File(candidate, "gradlew").isFile) candidate else candidate.parentFile
    }

    fun text(vararg segments: String): String =
        File(root, segments.joinToString("/")).readText()

    /**
     * The block that starts at [header], up to and including the brace that closes it.
     *
     * A test that asks for a call inside a function body says which playback the call belongs to;
     * asking for it somewhere in the file would also pass if it had moved to another path.
     */
    fun block(source: String, header: String): String {
        val start = source.indexOf(header)
        assertTrue("no '$header' in the shipped source", start >= 0)
        var depth = 0
        var inString = false
        var escaped = false
        var inComment = false
        var index = source.indexOf('{', start)
        assertTrue("no body after '$header'", index > 0)
        while (index < source.length) {
            val char = source[index]
            when {
                inComment -> inComment = char != '\n'
                inString -> when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == '"' -> inString = false
                }

                char == '/' && source.getOrNull(index + 1) == '/' -> inComment = true
                char == '"' -> inString = true
                char == '{' -> depth += 1
                char == '}' -> {
                    depth -= 1
                    if (depth == 0) return source.substring(start, index + 1)
                }
            }
            index += 1
        }
        error("unbalanced braces after '$header'")
    }

    fun occurrences(source: String, needle: String): Int {
        var count = 0
        var index = source.indexOf(needle)
        while (index >= 0) {
            count += 1
            index = source.indexOf(needle, index + needle.length)
        }
        return count
    }
}
