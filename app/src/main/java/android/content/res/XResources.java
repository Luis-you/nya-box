package android.content.res;

import android.util.*;
import android.graphics.drawable.*;
import android.view.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LayoutInflated;

/** Container resource implementation. No system-wide resource interception. */
public class XResources extends Resources {
    private static final Map<String, State> states = new ConcurrentHashMap<>();
    private final String path, packageName;
    private final State state;
    private static final class State {
        final Map<Integer,Object> replacements = new ConcurrentHashMap<>();
        final Map<Integer,XposedBridge.CopyOnWriteSortedSet<XC_LayoutInflated>> layouts = new ConcurrentHashMap<>();
    }
    public XResources(AssetManager assets, DisplayMetrics metrics, Configuration config, String path, String pkg) {
        super(assets,metrics,config); this.path=path; packageName=pkg; state=states.computeIfAbsent(path,k->new State());
    }
    public boolean hasReplacement(int id) { return state.replacements.containsKey(id); }
    public String getPackageName() { return packageName; }
    public String getResDir() { return path; }
    public static void clearGuestState() { states.clear(); }
    public void setReplacement(int id,Object value) {
        if(id==0) throw new NotFoundException("Invalid resource id");
        if(value==null) {state.replacements.remove(id);return;}
        if(!(value instanceof Boolean || value instanceof Integer || value instanceof CharSequence || value instanceof String[] || value instanceof int[] || value instanceof CharSequence[] || value instanceof DimensionReplacement || value instanceof DrawableLoader || value instanceof XResForwarder))
            throw new IllegalArgumentException("Unsupported resource replacement type: "+value.getClass());
        String type = getResourceTypeName(id);
        if (!java.util.Arrays.asList("string", "bool", "integer", "array", "color", "dimen", "drawable", "mipmap").contains(type))
            throw new UnsupportedOperationException("Resource table/XML rewriting is not implemented: " + type);
        state.replacements.put(id,value);
    }
    public void setReplacement(String fullName,Object value) {setReplacement(getIdentifier(fullName,null,null),value);}
    public void setReplacement(String pkg,String type,String name,Object value) {setReplacement(getIdentifier(name,type,pkg),value);}
    public static void setSystemWideReplacement(int id,Object value) {throw new UnsupportedOperationException("System-wide resources are outside this container");}
    public static void setSystemWideReplacement(String pkg,String type,String name,Object value) {throw new UnsupportedOperationException("System-wide resources are outside this container");}
    public XC_LayoutInflated.Unhook hookLayout(int id,XC_LayoutInflated callback) {
        getResourceName(id);
        state.layouts.computeIfAbsent(id,k->new XposedBridge.CopyOnWriteSortedSet<>()).add(callback);
        return callback.new Unhook(path,id);
    }
    public XC_LayoutInflated.Unhook hookLayout(String pkg,String type,String name,XC_LayoutInflated callback) {return hookLayout(getIdentifier(name,type,pkg),callback);}
    public XC_LayoutInflated.Unhook hookLayout(String fullName,XC_LayoutInflated callback) {return hookLayout(getIdentifier(fullName,null,null),callback);}
    public static void unhookLayout(String path,int id,XC_LayoutInflated callback) {
        State s=states.get(path);if(s!=null && s.layouts.containsKey(id))s.layouts.get(id).remove(callback);
    }
    public void dispatchLayout(int id,View view) {
        XposedBridge.CopyOnWriteSortedSet<XC_LayoutInflated> callbacks=state.layouts.get(id);
        if(callbacks==null)return;
        XC_LayoutInflated.LayoutInflatedParam p=new XC_LayoutInflated.LayoutInflatedParam(callbacks);
        p.view=view;p.res=this;p.resNames=new ResourceNames(id,getResourcePackageName(id),getResourceEntryName(id),getResourceTypeName(id));
        TypedValue value=new TypedValue();super.getValue(id,value,true);
        String file=String.valueOf(value.string);int slash=file.lastIndexOf('/');int prior=file.lastIndexOf('/',slash-1);
        p.variant=slash<0?"layout":file.substring(prior+1,slash);
        de.robv.android.xposed.callbacks.XCallback.callAll(p);
    }
    public static class ResourceNames {
        public final int id; public final String pkg,name,type,fullName;
        private ResourceNames(int i,String p,String n,String t){id=i;pkg=p;name=n;type=t;fullName=p+":"+t+"/"+n;}
        public boolean equals(String p,String n,String t,int i){return(p==null||p.equals(pkg))&&(n==null||n.equals(name))&&(t==null||t.equals(type))&&(i==0||i==id);}
    }
    public static abstract class DrawableLoader {
        public abstract Drawable newDrawable(XResources res,int id) throws Throwable;
        public Drawable newDrawableForDensity(XResources res,int id,int density) throws Throwable{return newDrawable(res,id);}
    }
    public static class DimensionReplacement {
        private final float value;private final int unit;
        public DimensionReplacement(float value,int unit){this.value=value;this.unit=unit;}
        public float getDimension(DisplayMetrics m){return TypedValue.applyDimension(unit,value,m);}
        public int getDimensionPixelOffset(DisplayMetrics m){return (int)getDimension(m);}
        public int getDimensionPixelSize(DisplayMetrics m){int r=(int)(getDimension(m)+0.5f);return r!=0?r:value==0?0:value>0?1:-1;}
    }
    @Override public boolean getBoolean(int id) {
        Object v=state.replacements.get(id);if(v instanceof XResForwarder){XResForwarder f=(XResForwarder)v;return f.getResources().getBoolean(f.getId());}
        return v instanceof Boolean?(Boolean)v:super.getBoolean(id);
    }
    @Override public int getInteger(int id) {
        Object v=state.replacements.get(id);if(v instanceof XResForwarder){XResForwarder f=(XResForwarder)v;return f.getResources().getInteger(f.getId());}
        return v instanceof Integer?(Integer)v:super.getInteger(id);
    }
    @Override public CharSequence getText(int id) {
        Object v=state.replacements.get(id);if(v instanceof XResForwarder){XResForwarder f=(XResForwarder)v;return f.getResources().getText(f.getId());}
        return v instanceof CharSequence?(CharSequence)v:super.getText(id);
    }
    @Override public String[] getStringArray(int id) {
        Object v=state.replacements.get(id);if(v instanceof XResForwarder){XResForwarder f=(XResForwarder)v;return f.getResources().getStringArray(f.getId());}
        return v instanceof String[]?((String[])v).clone():super.getStringArray(id);
    }
    @Override public CharSequence[] getTextArray(int id) {
        Object v=state.replacements.get(id);if(v instanceof XResForwarder){XResForwarder f=(XResForwarder)v;return f.getResources().getTextArray(f.getId());}
        return v instanceof CharSequence[]?((CharSequence[])v).clone():super.getTextArray(id);
    }
    @Override public int[] getIntArray(int id) {
        Object v=state.replacements.get(id);if(v instanceof XResForwarder){XResForwarder f=(XResForwarder)v;return f.getResources().getIntArray(f.getId());}
        return v instanceof int[]?((int[])v).clone():super.getIntArray(id);
    }
    @Override public String getString(int id){return getText(id).toString();}
    @Override public String getString(int id,Object... args){return String.format(getConfiguration().getLocales().get(0),getString(id),args);}
    @Override public CharSequence getText(int id,CharSequence def){try{return getText(id);}catch(NotFoundException e){return def;}}
    @Override public int getColor(int id){return getColor(id,null);}
    @Override public int getColor(int id,Theme theme){Object v=state.replacements.get(id);if(v instanceof Integer)return (Integer)v;if(v instanceof XResForwarder){XResForwarder f=(XResForwarder)v;return f.getResources().getColor(f.getId(),theme);}return super.getColor(id,theme);}
    @Override public ColorStateList getColorStateList(int id){return getColorStateList(id,null);}
    @Override public ColorStateList getColorStateList(int id,Theme theme){Object v=state.replacements.get(id);if(v instanceof Integer)return ColorStateList.valueOf((Integer)v);if(v instanceof XResForwarder){XResForwarder f=(XResForwarder)v;return f.getResources().getColorStateList(f.getId(),theme);}return super.getColorStateList(id,theme);}
    @Override public float getDimension(int id) {Object v=state.replacements.get(id);if(v instanceof DimensionReplacement)return ((DimensionReplacement)v).getDimension(getDisplayMetrics());if(v instanceof XResForwarder){XResForwarder f=(XResForwarder)v;return f.getResources().getDimension(f.getId());}return super.getDimension(id);}
    @Override public int getDimensionPixelSize(int id) {Object v=state.replacements.get(id);if(v instanceof DimensionReplacement)return ((DimensionReplacement)v).getDimensionPixelSize(getDisplayMetrics());if(v instanceof XResForwarder){XResForwarder f=(XResForwarder)v;return f.getResources().getDimensionPixelSize(f.getId());}return super.getDimensionPixelSize(id);}
    @Override public int getDimensionPixelOffset(int id) {Object v=state.replacements.get(id);if(v instanceof DimensionReplacement)return ((DimensionReplacement)v).getDimensionPixelOffset(getDisplayMetrics());if(v instanceof XResForwarder){XResForwarder f=(XResForwarder)v;return f.getResources().getDimensionPixelOffset(f.getId());}return super.getDimensionPixelOffset(id);}
    @Override public Drawable getDrawable(int id){return getDrawable(id,null);}
    @Override public Drawable getDrawable(int id,Theme theme){return drawable(id,0,theme);}
    @Override public Drawable getDrawableForDensity(int id,int density){return drawable(id,density,null);}
    @Override public Drawable getDrawableForDensity(int id,int density,Theme theme){return drawable(id,density,theme);}
    private Drawable drawable(int id,int density,Theme theme){
        Object v=state.replacements.get(id);
        if(v instanceof Integer)return new ColorDrawable((Integer)v);
        if(v instanceof XResForwarder){XResForwarder f=(XResForwarder)v;return f.getResources().getDrawableForDensity(f.getId(),density,theme);}
        if(v instanceof DrawableLoader)try{Drawable d=((DrawableLoader)v).newDrawableForDensity(this,id,density);if(d!=null)return d;}catch(Throwable e){XposedBridge.log(e);}
        return super.getDrawableForDensity(id,density,theme);
    }
}
