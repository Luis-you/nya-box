package de.robv.android.xposed;

import android.util.Log;
import java.lang.reflect.*;
import java.util.*;
import dev.kuangjia.container.hook.HookEngine;
import io.github.libxposed.api.XposedInterface;

/** Legacy callbacks execute through the same native dispatcher as modern callbacks. */
public final class XposedBridge {
    public static final ClassLoader BOOTCLASSLOADER = Object.class.getClassLoader();
    private static final Map<Member, Map<XC_MethodHook, XposedInterface.HookHandle>> hooks = new HashMap<>();
    public static int getXposedVersion() { return 93; }
    public static void log(String message) { Log.i("KuangjiaLegacy", message); }
    public static void log(Throwable error) { Log.e("KuangjiaLegacy", "Module failure", error); }
    public static synchronized XC_MethodHook.Unhook hookMethod(Member member, XC_MethodHook callback) {
        Objects.requireNonNull(callback);
        if (!(member instanceof Executable)) throw new IllegalArgumentException("Not executable");
        Map<XC_MethodHook, XposedInterface.HookHandle> callbacks = hooks.computeIfAbsent(member, k -> new IdentityHashMap<>());
        if (!callbacks.containsKey(callback)) {
            XposedInterface.HookHandle handle = HookEngine.builder((Executable) member, XposedBridge.class)
                .setPriority(callback.priority).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                .intercept(chain -> {
                    XC_MethodHook.MethodHookParam param = (XC_MethodHook.MethodHookParam) HookEngine.callLocal(chain, XposedBridge.class, XC_MethodHook.MethodHookParam::new);
                    param.method = member; param.thisObject = chain.getThisObject(); param.args = chain.getArgs().toArray();
                    try { callback.beforeHookedMethod(param); }
                    catch (Throwable failure) { log(failure); param.setResult(null); param.returnEarly = false; }
                    if (!param.returnEarly) {
                        try { param.setResult(chain.proceedWith(param.thisObject, param.args)); }
                        catch (Throwable failure) { param.setThrowable(failure); }
                    }
                    Object result = param.getResult(); Throwable error = param.getThrowable();
                    try { callback.afterHookedMethod(param); }
                    catch (Throwable failure) {
                        log(failure);
                        if (error != null) param.setThrowable(error); else param.setResult(result);
                    }
                    return param.getResultOrThrowable();
                });
            callbacks.put(callback, handle);
            try { dev.kuangjia.container.runtime.RuntimeLog.INSTANCE.line("MODULE_HOOK_REGISTERED family=LEGACY basicLevel=" + dev.kuangjia.container.store.LegacyMetadata.LEVEL + " callback=" + callback.getClass().getName() + " method=" + member); }
            catch (Throwable ignored) { /* Logging cannot change hook registration. */ }
        }
        return callback.new Unhook(member);
    }
    public static synchronized void unhookMethod(Member member, XC_MethodHook callback) {
        Map<XC_MethodHook, XposedInterface.HookHandle> callbacks = hooks.get(member);
        if (callbacks == null) return;
        XposedInterface.HookHandle handle = callbacks.remove(callback);
        if (handle != null) handle.unhook();
        if (callbacks.isEmpty()) hooks.remove(member);
    }
    public static synchronized void clearGuestHooks() {
        for (Map<XC_MethodHook, XposedInterface.HookHandle> values : hooks.values())
            for (XposedInterface.HookHandle handle : values.values()) handle.unhook();
        hooks.clear();
    }
    public static Set<XC_MethodHook.Unhook> hookAllMethods(Class<?> type, String name, XC_MethodHook callback) {
        Set<XC_MethodHook.Unhook> result = new HashSet<>();
        for (Method method : type.getDeclaredMethods()) if (method.getName().equals(name)) result.add(hookMethod(method, callback));
        return result;
    }
    public static Set<XC_MethodHook.Unhook> hookAllConstructors(Class<?> type, XC_MethodHook callback) {
        Set<XC_MethodHook.Unhook> result = new HashSet<>();
        for (Constructor<?> constructor : type.getDeclaredConstructors()) result.add(hookMethod(constructor, callback));
        return result;
    }
    public static Object invokeOriginalMethod(Member member, Object receiver, Object[] args) throws InvocationTargetException, IllegalAccessException {
        if (!(member instanceof Method)) throw new UnsupportedOperationException("Constructor original invocation is not implemented");
        return HookEngine.invokeOriginal((Method) member, receiver, args);
    }
    public static final class CopyOnWriteSortedSet<E> {
        private volatile Object[] values = new Object[0];
        public synchronized boolean add(E item) {
            List<Object> next = new ArrayList<>(Arrays.asList(values));
            if (next.contains(item)) return false;
            next.add(item); next.sort((a,b) -> ((Comparable<Object>)a).compareTo(b)); values = next.toArray(); return true;
        }
        public synchronized boolean remove(E item) {
            List<Object> next = new ArrayList<>(Arrays.asList(values));
            boolean result = next.remove(item); if (result) values = next.toArray(); return result;
        }
        public Object[] getSnapshot() { return values.clone(); }
    }
}
