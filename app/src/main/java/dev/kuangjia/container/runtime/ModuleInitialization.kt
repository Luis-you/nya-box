package dev.kuangjia.container.runtime

/** One error boundary for callback stage information, retaining the original cause. */
object ModuleInitialization {
    fun <T> run(packageName: String, entry: String, callback: String, action: () -> T): T {
        try { return action() }
        catch (failure: Throwable) {
            throw failure(packageName, entry, callback, failure)
        }
    }
    @JvmStatic fun failure(packageName: String, entry: String, callback: String, failure: Throwable): IllegalStateException {
        var cause = failure
        while (cause is java.lang.reflect.InvocationTargetException && cause.targetException != null) cause = cause.targetException
        return IllegalStateException("Module initialization failed: $packageName entry=$entry callback=$callback cause=${cause.javaClass.name}: ${cause.message}", failure)
    }
}
