package android.app
open class Application: android.content.Context()
class ActivityManager {
    val appTasks = emptyList<AppTask>()
    class AppTask { fun setExcludeFromRecents(value: Boolean) {} }
}
