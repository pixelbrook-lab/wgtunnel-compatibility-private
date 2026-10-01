package timber.log
object Timber {
    val logs=mutableListOf<String>()
    fun i(message: String) { logs.add(message) }
    fun d(message: String) { logs.add(message) }
    fun w(message: String) { logs.add(message) }
    fun w(error: Throwable, message: String) { logs.add(message) }
    fun e(message: String) { logs.add(message) }
    fun e(error: Throwable, message: String) { logs.add(message) }
}
