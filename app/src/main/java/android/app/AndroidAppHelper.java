package android.app;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import dev.kuangjia.container.runtime.GuestRuntime;
public final class AndroidAppHelper {
 public static String currentProcessName(){return GuestRuntime.INSTANCE.getProcessName();}
 public static String currentPackageName(){return GuestRuntime.INSTANCE.getInfo().packageName;}
 public static ApplicationInfo currentApplicationInfo(){return new ApplicationInfo(GuestRuntime.INSTANCE.getInfo().applicationInfo);}
 public static Application currentApplication(){return GuestRuntime.INSTANCE.currentApplicationOrNull();}
 public static SharedPreferences getSharedPreferencesForPackage(String pkg,String name,int mode){throw new UnsupportedOperationException("Legacy cross-package preferences are not implemented");}
 public static SharedPreferences getDefaultSharedPreferencesForPackage(String pkg){throw new UnsupportedOperationException("Legacy cross-package preferences are not implemented");}
 public static void reloadSharedPreferencesIfNeeded(SharedPreferences prefs){throw new UnsupportedOperationException("Legacy cross-package preferences are not implemented");}
}
