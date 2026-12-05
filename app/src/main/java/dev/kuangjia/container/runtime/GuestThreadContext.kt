package dev.kuangjia.container.runtime

/** The main thread keeps the guest loader for the single guest process lifetime. */
internal class GuestThreadContext(private val owner: Thread) : AutoCloseable {
    private var previous: ClassLoader? = null
    private var bound = false

    fun bind(loader: ClassLoader) {
        check(Thread.currentThread() === owner) { "Guest thread context must be initialized on its owner" }
        check(!bound) { "Guest thread context is already initialized" }
        previous = owner.contextClassLoader
        owner.contextClassLoader = loader
        bound = true
    }

    override fun close() {
        check(Thread.currentThread() === owner) { "Guest thread context must be restored on its owner" }
        if (!bound) return
        owner.contextClassLoader = previous
        bound = false
        previous = null
    }
}
