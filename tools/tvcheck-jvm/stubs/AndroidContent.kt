package android.content

abstract class Context {
    abstract val applicationContext: Context

    abstract fun getSystemService(name: String): Any?

    companion object {
        const val ACTIVITY_SERVICE = "activity"
    }
}
