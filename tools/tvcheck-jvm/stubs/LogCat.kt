package com.adulthub.tv.diagnostics

/** Captures what the controller logged so a test can assert on it instead of on a device logcat. */
object AppLog {
    private val sink = java.util.concurrent.ConcurrentLinkedQueue<String>()

    fun d(tag: String, message: String): Int = write("D", tag, message)

    fun w(tag: String, message: String): Int = write("W", tag, message)

    fun w(tag: String, message: String, throwable: Throwable?): Int = write("W", tag, message)

    fun e(tag: String, message: String): Int = write("E", tag, message)

    fun drain(): List<String> {
        val out = ArrayList<String>()
        while (true) {
            val line = sink.poll() ?: break
            out.add(line)
        }
        return out
    }

    private fun write(level: String, tag: String, message: String): Int {
        sink.add("$level/$tag $message")
        return 0
    }
}
