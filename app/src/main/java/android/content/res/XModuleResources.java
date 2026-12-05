package android.content.res;
public class XModuleResources extends Resources {
    private XModuleResources(AssetManager a,Resources r){super(a,r.getDisplayMetrics(),r.getConfiguration());}
    public static XModuleResources createInstance(String path,XResources original){
        try {
            AssetManager a=AssetManager.class.getDeclaredConstructor().newInstance();
            int cookie=(Integer)AssetManager.class.getDeclaredMethod("addAssetPath",String.class).invoke(a,path);
            if(cookie==0)throw new IllegalArgumentException("Cannot load module resources: "+path);
            return new XModuleResources(a,original==null?Resources.getSystem():original);
        }catch(ReflectiveOperationException e){throw new IllegalStateException("Module resources unavailable",e);}
    }
    public XResForwarder fwd(int id){return new XResForwarder(this,id);}
}
