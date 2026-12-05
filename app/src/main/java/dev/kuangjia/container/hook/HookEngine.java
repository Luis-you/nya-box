package dev.kuangjia.container.hook;

import io.github.libxposed.api.XposedInterface.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import android.util.Log;

/** One permanent native dispatcher per method. Removing a callback never invalidates in-flight backups. */
public final class HookEngine {
    private static final Map<Executable, Dispatcher> dispatchers = new ConcurrentHashMap<>();
    public static HookBuilder builder(Executable method) { return builder(method, HookEngine.class); }
    public static HookBuilder builder(Executable method, Object owner) {
        Objects.requireNonNull(owner);
        if ((!(method instanceof Method) && !(method instanceof Constructor)) || Modifier.isAbstract(method.getModifiers()))
            throw new UnsupportedOperationException("Only concrete methods and constructors are supported");
        return new HookBuilder() {
            int priority = 50;
            String id;
            public HookBuilder setId(String value) { id = value; return this; }
            ExceptionMode mode = ExceptionMode.DEFAULT;
            public HookBuilder setPriority(int value) { priority = value; return this; }
            public HookBuilder setExceptionMode(ExceptionMode value) { mode = Objects.requireNonNull(value); return this; }
            public HookHandle intercept(Hooker hooker) {
                Objects.requireNonNull(hooker);
                synchronized (dispatchers) {
                    Dispatcher dispatcher = dispatchers.get(method);
                    if (dispatcher == null) {
                        dispatcher = new Dispatcher(method);
                        try {
                            dispatcher.backup = NativeBridge.hook(method, dispatcher,
                                    Dispatcher.class.getMethod("dispatch", Object[].class));
                        } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
                        if (dispatcher.backup == null) throw new IllegalStateException("Native hook failed: " + method + "\n" + NativeBridge.diagnostics());
                        dispatcher.backup.setAccessible(true);
                        dispatchers.put(method, dispatcher);
                    }
                    synchronized (dispatcher) {
                        Entry entry = new Entry(priority, mode, hooker, owner, id);
                        List<Entry> next = new ArrayList<>(Arrays.asList(dispatcher.entries));
                        if (id != null) next.removeIf(e -> e.owner == owner && id.equals(e.id));
                        next.add(entry);
                        next.sort(Comparator.comparingInt((Entry e) -> e.priority).reversed());
                        dispatcher.entries = next.toArray(new Entry[0]);
                        return new Handle(dispatcher, entry);
                    }
                }
            }
        };
    }
    public static Object invokeOriginal(Method method, Object receiver, Object[] args)
            throws InvocationTargetException, IllegalAccessException {
        Dispatcher dispatcher = dispatchers.get(method);
        Method original = dispatcher == null ? method : dispatcher.backup;
        original.setAccessible(true);
        return original.invoke(receiver, args);
    }
    private static final class Entry {
        final int priority;
        final ExceptionMode mode;
        final Hooker hooker;
        final Object owner;
        final String id;
        Entry(int p, ExceptionMode m, Hooker h, Object o, String i) {
            priority = p; mode = m; hooker = h; owner = o; id = i;
        }
    }
    private static final class Handle implements HookHandle {
        final Dispatcher dispatcher;
        final Entry entry;
        Handle(Dispatcher d, Entry e) { dispatcher = d; entry = e; }
        public Executable getExecutable() { return dispatcher.target; }
        public String getId() { return entry.id; }
        public void unhook() {
            synchronized (dispatcher) {
                List<Entry> next = new ArrayList<>(Arrays.asList(dispatcher.entries));
                if (next.remove(entry)) dispatcher.entries = next.toArray(new Entry[0]);
            }
        }
        public HookHandle replaceHook(Hooker hooker) {
            Objects.requireNonNull(hooker);
            synchronized (dispatcher) {
                Entry[] next = dispatcher.entries.clone();
                for (int i = 0; i < next.length; i++) if (next[i] == entry) {
                    Entry replacement = new Entry(entry.priority, entry.mode, hooker, entry.owner, entry.id);
                    next[i] = replacement;
                    dispatcher.entries = next;
                    return new Handle(dispatcher, replacement);
                }
                throw new IllegalStateException("Hook handle was removed or replaced");
            }
        }
    }
    public static final class Dispatcher {
        final Executable target;
        volatile Entry[] entries = new Entry[0];
        volatile Method backup;
        Dispatcher(Executable target) { this.target = target; }
        public Object dispatch(Object[] raw) throws Throwable {
            boolean isStatic = Modifier.isStatic(target.getModifiers());
            Object receiver = isStatic ? null : raw[0];
            Object[] args = isStatic ? raw : Arrays.copyOfRange(raw, 1, raw.length);
            // Hook registration occurs before guest code starts. The volatile backup also publishes to other threads.
            if (backup == null) throw new IllegalStateException("Hook registration is not complete");
            return invoke(entries, 0, receiver, args, new IdentityHashMap<>());
        }
        Object invoke(Entry[] list, int offset, Object receiver, Object[] args, Map<Object,Object> locals) throws Throwable {
            if (offset == list.length) {
                try { return backup.invoke(receiver, args); }
                catch (InvocationTargetException e) { throw e.getCause(); }
            }
            Entry entry = list[offset];
            ChainImpl chain = new ChainImpl(this, list, offset + 1, receiver, args, locals);
            try { return entry.hooker.intercept(chain); }
            catch (Throwable failure) {
                if (entry.mode == ExceptionMode.PASSTHROUGH || failure == chain.failure) throw failure;
                Log.e("KuangjiaHook", "Protected module callback failure: " + target, failure);
                // Never execute the original twice when an after-hook throws.
                if (!chain.called) return chain.proceed();
                if (chain.failure != null) throw chain.failure;
                return chain.result;
            }
        }
    }
    /** Runtime adapters may share one parameter object across a single invocation, never across calls. */
    public static Object callLocal(Chain chain, Object key, java.util.function.Supplier<Object> factory) {
        if (!(chain instanceof ChainImpl)) throw new IllegalArgumentException("Foreign hook chain");
        return ((ChainImpl)chain).locals.computeIfAbsent(key, ignored -> factory.get());
    }
    private static final class ChainImpl implements Chain {
        final Dispatcher dispatcher;
        final Entry[] entries;
        final int next;
        final Object receiver;
        final Object[] args;
        final Map<Object,Object> locals;
        boolean called;
        Object result;
        Throwable failure;
        ChainImpl(Dispatcher d, Entry[] e, int n, Object r, Object[] a, Map<Object,Object> locals) {
            this.locals = locals;
            dispatcher = d; entries = e; next = n; receiver = r; args = a;
        }
        public Executable getExecutable() { return dispatcher.target; }
        public Object getThisObject() { return receiver; }
        public List<Object> getArgs() { return Collections.unmodifiableList(Arrays.asList(args)); }
        public Object getArg(int index) { return args[index]; }
        public Object proceed() throws Throwable { return proceedWith(receiver, args); }
        public Object proceed(Object[] replacement) throws Throwable { return proceedWith(receiver, replacement); }
        public Object proceedWith(Object replacement) throws Throwable { return proceedWith(replacement, args); }
        public Object proceedWith(Object replacement, Object[] values) throws Throwable {
            Objects.requireNonNull(values);
            if (values.length != dispatcher.target.getParameterCount()) throw new IllegalArgumentException("Argument count mismatch");
            called = true; failure = null;
            try { result = dispatcher.invoke(entries, next, replacement, values.clone(), locals); return result; }
            catch (Throwable t) { failure = t; throw t; }
        }
    }
}
