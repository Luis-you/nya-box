package de.robv.android.xposed;

import android.content.SharedPreferences;
import dev.kuangjia.container.runtime.ModulePreferences;
import dev.kuangjia.container.runtime.PreferenceFiles;
import dev.kuangjia.container.runtime.RuntimeLog;
import java.io.File;
import java.util.*;

/** Container implementation of the read-only legacy API; no service, chmod or file watcher. */
public final class XSharedPreferences implements SharedPreferences {
    private final File file;
    private Map<String,Object> values = Collections.emptyMap();
    private String fingerprint;
    public XSharedPreferences(String packageName) { this(packageName, packageName + "_preferences"); }
    public XSharedPreferences(String packageName, String prefFileName) { this(ModulePreferences.file(packageName,prefFileName)); }
    public XSharedPreferences(File prefFile) { file=ModulePreferences.validate(prefFile); reload(); }
    public File getFile() { return file; }
    public synchronized void reload() {
        try {
            byte[] bytes=PreferenceFiles.bytes(ModulePreferences.validate(file));
            Map<String,Object> next=PreferenceFiles.parse(bytes);
            values=next; fingerprint=PreferenceFiles.fingerprint(bytes);
            RuntimeLog.INSTANCE.line("MODULE_PREFS_READ package=" + file.getParentFile().getParentFile().getName() + " state=" + (bytes == null ? "MISSING_DEFAULTS" : "LOADED"));
        } catch (Exception e) {
            RuntimeLog.INSTANCE.line("MODULE_PREFS_READ_FAILED type=" + e.getClass().getName());
            // XML parser exceptions can embed preference text. Report type without values.
            throw new IllegalStateException("XSharedPreferences reload failed: " + e.getClass().getName());
        }
    }
    public synchronized boolean hasFileChanged() {
        try { return !Objects.equals(fingerprint,PreferenceFiles.fingerprint(PreferenceFiles.bytes(ModulePreferences.validate(file)))); }
        catch(Exception e) { RuntimeLog.INSTANCE.line("MODULE_PREFS_STAT_FAILED type="+e.getClass().getName()); throw new IllegalStateException("XSharedPreferences change check failed: "+e.getClass().getName()); }
    }
    public synchronized Map<String,?> getAll() { return PreferenceFiles.copy(values); }
    public synchronized boolean contains(String key) { return values.containsKey(key); }
    public synchronized String getString(String key,String def) { Object value=values.get(key); return value==null?def:(String)value; }
    @SuppressWarnings("unchecked") public synchronized Set<String> getStringSet(String key,Set<String> def) { Object value=values.get(key); Set<String> result=value==null?def:(Set<String>)value; return result==null?null:new HashSet<>(result); }
    public synchronized boolean getBoolean(String key,boolean def) { Object v=values.get(key); return v==null?def:(Boolean)v; }
    public synchronized int getInt(String key,int def) { Object v=values.get(key); return v==null?def:(Integer)v; }
    public synchronized long getLong(String key,long def) { Object v=values.get(key); return v==null?def:(Long)v; }
    public synchronized float getFloat(String key,float def) { Object v=values.get(key); return v==null?def:(Float)v; }
    public boolean makeWorldReadable() { throw unsupported("global file permissions"); }
    public Editor edit() { throw unsupported("write"); }
    public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { throw unsupported("listener; use reload()"); }
    public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { throw unsupported("listener; use reload()"); }
    private static UnsupportedOperationException unsupported(String operation) { return new UnsupportedOperationException("XSharedPreferences does not support " + operation); }
}
