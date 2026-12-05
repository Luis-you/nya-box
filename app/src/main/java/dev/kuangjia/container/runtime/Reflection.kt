package dev.kuangjia.container.runtime

object Reflection {
    fun field(owner: Any, name: String): java.lang.reflect.Field {
        var type: Class<*>? = owner.javaClass
        while (type != null) {
            try { return type.getDeclaredField(name).apply { isAccessible = true } }
            catch (_: NoSuchFieldException) { type = type.superclass }
        }
        error("Missing ${owner.javaClass.name}.$name")
    }
    fun get(owner: Any, name: String): Any? = field(owner, name).get(owner)
    fun set(owner: Any, name: String, value: Any?) = field(owner, name).set(owner, value)
    fun thread(): Any = Class.forName("android.app.ActivityThread").getDeclaredMethod("currentActivityThread").invoke(null)!!
}
