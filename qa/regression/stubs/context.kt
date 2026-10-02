package android.content
open class Context {
    open val packageName: String = "com.zaneschepke.wireguardautotunnel.debug"
    val services = mutableMapOf<Class<*>, Any>()
    open val applicationContext: Context get() = this
    @Suppress("UNCHECKED_CAST")
    fun <T> getSystemService(type: Class<T>): T = services[type] as T
    fun getSystemService(name: String): Any? = null
    companion object { const val ACTIVITY_SERVICE = "activity" }
}
