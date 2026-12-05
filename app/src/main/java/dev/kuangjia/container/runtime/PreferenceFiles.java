package dev.kuangjia.container.runtime;

import android.util.Xml;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import java.lang.reflect.*;
import java.nio.file.StandardCopyOption;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;
import org.xmlpull.v1.XmlPullParser;

/** Single private-path and XML implementation shared by settings and legacy readers. */
public final class PreferenceFiles {
    private PreferenceFiles() {}
    public static File resolve(File data, String name) {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0)
            throw new IllegalArgumentException("Preferences: invalid file name");
        return validate(data, new File(new File(data, "shared_prefs"), name + ".xml"));
    }
    public static File validate(File data, File candidate) {
        try {
            // Android may alias /data/user/0 to /data/data. Resolve trusted ancestors,
            // but never allow the application's own directory to redirect elsewhere.
            File root = new File(data.getAbsoluteFile().getParentFile().getCanonicalFile(), data.getName());
            if (!root.equals(data.getCanonicalFile()))
                throw new SecurityException("Preferences: redirected application root");
            File directory = new File(root, "shared_prefs");
            File file = candidate.getAbsoluteFile();
            if (!file.getParentFile().getCanonicalFile().equals(directory) || !file.getName().endsWith(".xml") ||
                !file.getCanonicalFile().getParentFile().equals(directory) || !directory.getCanonicalFile().equals(directory))
                throw new SecurityException("Preferences: file outside module shared_prefs");
            File backup = new File(file.getPath() + ".bak");
            if (!backup.getCanonicalFile().getParentFile().equals(directory) || Files.isSymbolicLink(file.toPath()) ||
                    Files.isSymbolicLink(backup.toPath()) || Files.isSymbolicLink(directory.toPath()))
                throw new SecurityException("Preferences: redirected preference or backup");
            return file.getCanonicalFile();
        } catch (IOException e) { throw new IllegalStateException("Preferences: path resolution failed", e); }
    }
    /** Uses the same ContextImpl cache and SharedPreferencesImpl objects as the normal file API. */
    @android.annotation.SuppressLint({"BlockedPrivateApi", "SoonBlockedPrivateApi"})
    public static SharedPreferences open(Context base, File file, int mode, boolean track) {
        synchronized (SettingsShutdown.preferenceLock) {
            synchronized (Platform.CONTEXT) {
                SharedPreferences prefs = (SharedPreferences) invoke(Platform.OPEN, implementation(base), file, mode);
                if (track) SettingsShutdown.track(file, prefs);
                return prefs;
            }
        }
    }

    public static boolean delete(Context base, File data, String name) {
        File file = resolve(data, name);
        return mutate(base, file, null, null);
    }

    public static boolean move(Context sourceBase, File sourceData, Context targetBase, File targetData, String name) {
        File source = resolve(sourceData, name), target = resolve(targetData, name);
        if (source.equals(target)) return true;
        return mutate(sourceBase, source, targetBase, target);
    }

    private static final class Cached {
        final Map<File, SharedPreferences> cache;
        final File key;
        final SharedPreferences prefs;
        final Object memoryLock, diskLock;
        final int mode;
        Cached(Map<File, SharedPreferences> cache, File key, SharedPreferences prefs) {
            this.cache = cache; this.key = key; this.prefs = prefs;
            if (!Platform.PREFS.isInstance(prefs)) throw new IllegalStateException("Preferences: unsupported cache object");
            memoryLock = field(Platform.MEMORY_LOCK, prefs);
            diskLock = field(Platform.DISK_LOCK, prefs);
            mode = (Integer) field(Platform.MODE, prefs);
            if (!key.equals(field(Platform.FILE, prefs)) || !backup(key).equals(field(Platform.BACKUP, prefs)))
                throw new IllegalStateException("Preferences: cache path mismatch");
        }
    }

    private static boolean mutate(Context sourceBase, File source, Context targetBase, File target) {
        // Also serializes the settings disk comparison. Never hold a disk/cache lock while
        // draining commit(): a queued writer needs those very locks to finish.
        synchronized (SettingsShutdown.preferenceLock) {
            Object from = implementation(sourceBase), to = target == null ? null : implementation(targetBase);
            for (;;) {
                List<Cached> cached = new ArrayList<>();
                synchronized (Platform.CONTEXT) {
                    collect(cached, cache(from), source);
                    if (target != null) collect(cached, cache(to), target);
                }
                for (Cached entry : cached) {
                    entry.prefs.getAll(); // Finish the asynchronous initial load, including .bak recovery.
                    boolean pending;
                    synchronized (entry.memoryLock) { pending = (Integer) field(Platform.IN_FLIGHT, entry.prefs) != 0; }
                    // An empty commit on a never-written cache would itself create a file and
                    // turn an absent-source move into an overwrite. Only drain actual writers.
                    if (pending && !entry.prefs.edit().commit()) return false;
                }
                synchronized (Platform.CONTEXT) {
                    List<Cached> current = new ArrayList<>();
                    collect(current, cache(from), source);
                    if (target != null) collect(current, cache(to), target);
                    if (!same(cached, current)) continue;
                    // Platform writes take diskLock then (inside writeToFile) memoryLock.
                    // Check in-flight count only after both locks; apply may race the drain.
                    Boolean result = locked(current, 0, () -> {
                        for (Cached entry : current)
                            if ((Integer) field(Platform.IN_FLIGHT, entry.prefs) != 0) return null;
                        return changeFiles(from, source, to, target, current);
                    });
                    if (result != null) return result;
                }
            }
        }
    }

    private interface Mutation { Boolean run(); }
    private static Boolean locked(List<Cached> entries, int index, Mutation action) {
        if (index == entries.size()) return action.run();
        Cached entry = entries.get(index);
        synchronized (entry.diskLock) {
            synchronized (entry.memoryLock) { return locked(entries, index + 1, action); }
        }
    }

    private static boolean changeFiles(Object from, File source, Object to, File target, List<Cached> cached) {
        requireRegular(source); requireRegular(backup(source));
        if (target != null) { requireRegular(target); requireRegular(backup(target)); }
        if (target != null && !source.exists() && !backup(source).exists()) return true;
        boolean sourceTracked = SettingsShutdown.untrack(source);
        boolean targetTracked = target != null && SettingsShutdown.untrack(target);
        int sourceMode = Context.MODE_PRIVATE, targetMode = Context.MODE_PRIVATE;
        for (Cached entry : cached) {
            if (sameFile(entry.key, source)) sourceMode = entry.mode;
            else targetMode = entry.mode;
        }
        boolean success = false;
        try {
            if (target == null) {
                Files.deleteIfExists(source.toPath());
                Files.deleteIfExists(backup(source).toPath());
            } else if (source.exists() || backup(source).exists()) {
                File parent = target.getParentFile();
                if (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) return false;
                // Only this XML and its platform backup, never similarly prefixed preferences.
                if (source.exists()) Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                if (backup(source).exists()) Files.move(backup(source).toPath(), backup(target).toPath(), StandardCopyOption.REPLACE_EXISTING);
                else Files.deleteIfExists(backup(target).toPath());
            }
            success = true;
            return true;
        } catch (IOException failure) {
            return false; // Same boolean failure contract as ContextImpl; partial I/O is not success.
        } finally {
            for (Cached entry : cached) entry.cache.remove(entry.key);
            // Retire stale settings objects too: an empty commit on a deleted/moved object
            // could otherwise recreate its old file at shutdown. Failed partial moves are
            // re-opened from the remaining files rather than compared with stale memory.
            if (sourceTracked && (!success || target != null) && (source.exists() || backup(source).exists()))
                SettingsShutdown.track(source, (SharedPreferences) invoke(Platform.OPEN, from, source, sourceMode));
            if (target != null && (sourceTracked || targetTracked) && (target.exists() || backup(target).exists()))
                SettingsShutdown.track(target, (SharedPreferences) invoke(Platform.OPEN, to, target, targetMode));
        }
    }

    private static File backup(File file) { return new File(file.getPath() + ".bak"); }
    private static void requireRegular(File file) {
        if (Files.isSymbolicLink(file.toPath()) || (Files.exists(file.toPath()) && !Files.isRegularFile(file.toPath())))
            throw new SecurityException("Preferences: invalid preference file");
    }
    private static boolean sameFile(File a, File b) {
        try { return a.getCanonicalFile().equals(b.getCanonicalFile()); }
        catch (IOException e) { throw new IllegalStateException("Preferences: cache path resolution failed", e); }
    }
    private static void collect(List<Cached> result, Map<File, SharedPreferences> cache, File file) {
        for (Map.Entry<File, SharedPreferences> entry : cache.entrySet())
            if (sameFile(entry.getKey(), file)) result.add(new Cached(cache, entry.getKey(), entry.getValue()));
    }
    private static boolean same(List<Cached> a, List<Cached> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++)
            if (a.get(i).prefs != b.get(i).prefs || a.get(i).cache != b.get(i).cache || !a.get(i).key.equals(b.get(i).key)) return false;
        return true;
    }
    @SuppressWarnings("unchecked") private static Map<File, SharedPreferences> cache(Object impl) {
        return (Map<File, SharedPreferences>) invoke(Platform.CACHE, impl);
    }
    private static Context implementation(Context context) {
        Set<Context> seen = Collections.newSetFromMap(new IdentityHashMap<Context, Boolean>());
        while (context instanceof ContextWrapper && seen.add(context)) context = ((ContextWrapper) context).getBaseContext();
        if (!Platform.CONTEXT.isInstance(context)) throw new IllegalArgumentException("Preferences: no platform ContextImpl");
        return context;
    }
    private static Object field(Field field, Object owner) {
        try { return field.get(owner); }
        catch (IllegalAccessException e) { throw new IllegalStateException("Preferences: platform field unavailable", e); }
    }
    private static Object invoke(Method method, Object owner, Object... args) {
        try { return method.invoke(owner, args); }
        catch (InvocationTargetException e) {
            Throwable cause = e.getTargetException();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new IllegalStateException("Preferences: platform operation failed", cause);
        } catch (IllegalAccessException e) { throw new IllegalStateException("Preferences: platform method unavailable", e); }
    }
    @android.annotation.SuppressLint({"BlockedPrivateApi", "SoonBlockedPrivateApi"})
    private static final class Platform {
        static final Class<?> CONTEXT, PREFS;
        static final Method OPEN, CACHE;
        static final Field FILE, BACKUP, MODE, MEMORY_LOCK, DISK_LOCK, IN_FLIGHT;
        static {
            try {
                CONTEXT = Class.forName("android.app.ContextImpl");
                PREFS = Class.forName("android.app.SharedPreferencesImpl");
                OPEN = CONTEXT.getDeclaredMethod("getSharedPreferences", File.class, int.class); OPEN.setAccessible(true);
                CACHE = CONTEXT.getDeclaredMethod("getSharedPreferencesCacheLocked"); CACHE.setAccessible(true);
                FILE = declared("mFile"); BACKUP = declared("mBackupFile"); MODE = declared("mMode");
                MEMORY_LOCK = declared("mLock"); DISK_LOCK = declared("mWritingToDiskLock"); IN_FLIGHT = declared("mDiskWritesInFlight");
            } catch (ReflectiveOperationException e) { throw new IllegalStateException("Preferences: unsupported platform cache", e); }
        }
        private static Field declared(String name) throws NoSuchFieldException {
            Field field = PREFS.getDeclaredField(name); field.setAccessible(true); return field;
        }
    }

    public static byte[] bytes(File file) throws IOException {
        File source = new File(file.getPath() + ".bak");
        BasicFileAttributes attributes;
        try { attributes=Files.readAttributes(source.toPath(),BasicFileAttributes.class); }
        catch(NoSuchFileException missingBackup) {
            source=file;
            try { attributes=Files.readAttributes(source.toPath(),BasicFileAttributes.class); }
            catch(NoSuchFileException missingFile) { return null; }
        }
        // AccessDenied and other I/O failures must not masquerade as absent defaults.
        if (!attributes.isRegularFile() || attributes.size() > 4 * 1024 * 1024) throw new IOException("Preferences: invalid file or size");
        try (InputStream in = new FileInputStream(source); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192]; int count;
            while ((count = in.read(buffer)) != -1) {
                if (out.size() + count > 4 * 1024 * 1024) throw new IOException("Preferences: size limit");
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        }
    }
    public static String fingerprint(byte[] bytes) {
        if (bytes == null) return "missing";
        try { return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    public static Map<String,Object> parse(byte[] bytes) throws Exception {
        Map<String,Object> values = new HashMap<>();
        if (bytes == null) return values;
        XmlPullParser xml = Xml.newPullParser();
        xml.setInput(new ByteArrayInputStream(bytes), "UTF-8");
        if (xml.nextTag() != XmlPullParser.START_TAG || !"map".equals(xml.getName())) throw new IOException("Preferences: expected map");
        while (xml.nextTag() == XmlPullParser.START_TAG) {
            String tag = xml.getName(), key = xml.getAttributeValue(null, "name"), value = xml.getAttributeValue(null, "value");
            if (key == null || values.containsKey(key)) throw new IOException("Preferences: missing or duplicate key");
            Object result;
            if (tag.equals("string")) result = xml.nextText();
            else if (tag.equals("set")) {
                Set<String> set = new HashSet<>();
                while (xml.nextTag() == XmlPullParser.START_TAG) {
                    if (!"string".equals(xml.getName())) throw new IOException("Preferences: invalid set element");
                    set.add(xml.nextText());
                }
                result = set;
            } else {
                switch (tag) {
                    case "int": result = Integer.valueOf(value); break;
                    case "long": result = Long.valueOf(value); break;
                    case "float": result = Float.valueOf(value); break;
                    case "boolean":
                        if (!"true".equals(value) && !"false".equals(value)) throw new IOException("Preferences: invalid boolean");
                        result = Boolean.valueOf(value); break;
                    default: throw new IOException("Preferences: unsupported value type");
                }
                if (xml.nextTag() != XmlPullParser.END_TAG) throw new IOException("Preferences: unexpected nested value");
            }
            if (xml.getEventType() != XmlPullParser.END_TAG || !tag.equals(xml.getName())) throw new IOException("Preferences: invalid closing tag");
            values.put(key, result);
        }
        if (!"map".equals(xml.getName())) throw new IOException("Preferences: incomplete map");
        while (xml.next() != XmlPullParser.END_DOCUMENT) {
            if (xml.getEventType() == XmlPullParser.START_TAG || (xml.getEventType() == XmlPullParser.TEXT && !xml.isWhitespace())) throw new IOException("Preferences: trailing data");
        }
        return values;
    }
    public static Map<String,Object> copy(Map<String,?> values) {
        Map<String,Object> result = new HashMap<>();
        for (Map.Entry<String,?> entry : values.entrySet()) {
            Object value = entry.getValue();
            result.put(entry.getKey(), value instanceof Set ? new HashSet<>((Set<?>)value) : value);
        }
        return result;
    }
}
