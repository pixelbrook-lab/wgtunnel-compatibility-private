package android.os
object Looper {
    private var mainThread = true
    fun getMainLooper() = this
    fun myLooper(): Looper? = if (mainThread) this else null
    fun background(action: () -> Unit) { mainThread = false; try { action() } finally { mainThread = true } }
}
class Handler(val looper: Looper) {
    fun post(action: Runnable): Boolean { posted.add(action); return true }
    fun postDelayed(action: Runnable, delay: Long): Boolean { delayed.add(action); return true }
    fun removeCallbacks(action: Runnable) { delayed.remove(action); posted.remove(action) }
    companion object {
        val posted = mutableListOf<Runnable>()
        val delayed = mutableListOf<Runnable>()
        fun flush() { while(posted.isNotEmpty()) posted.removeAt(0).run() }
        fun timeout() { val pending=delayed.toList(); delayed.clear(); pending.forEach { it.run() } }
        fun reset() { posted.clear(); delayed.clear() }
    }
}
object Build { object VERSION { var SDK_INT = 34 }; object VERSION_CODES { const val UPSIDE_DOWN_CAKE = 34; const val R = 30 } }
object SystemClock { fun elapsedRealtime() = System.nanoTime()/1_000_000L }
