package dev.kuangjia.container.colorloader;

import android.content.Context;
import android.os.Build;
import androidx.annotation.RequiresApi;
import java.util.Map;

/** Uses only the isolated manager Context's resources. Never installs a process-wide overlay. */
public final class ManagerColorLoader {
    private ManagerColorLoader() {}
    @RequiresApi(Build.VERSION_CODES.R)
    public static boolean apply(Context context, Map<Integer, Integer> colors) {
        android.content.res.loader.ResourcesLoader loader = ColorResourcesLoaderCreator.create(context, colors);
        if (loader == null) return false;
        context.getResources().addLoaders(loader);
        return true;
    }
}
