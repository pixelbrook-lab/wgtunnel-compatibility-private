package android.net.wifi
class WifiManager {
    val locks=mutableListOf<MulticastLock>()
    fun createMulticastLock(name: String) = MulticastLock().also { locks.add(it) }
    class MulticastLock {
        var isHeld=false
        var releases=0
        fun setReferenceCounted(value: Boolean) {}
        fun acquire() { isHeld=true }
        fun release() { check(isHeld); isHeld=false; releases++ }
    }
}
