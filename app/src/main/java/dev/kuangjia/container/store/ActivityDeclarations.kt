package dev.kuangjia.container.store

import android.content.ComponentName
import android.content.pm.ActivityInfo

/** ComponentResolver registers declarations in order; a later identical component replaces it. */
object ActivityDeclarations {
    @JvmStatic fun resolve(activities: Array<out ActivityInfo>, packageName: String, name: String): ActivityInfo? =
        activities.lastOrNull { it.packageName == packageName && it.name == name }

    @JvmStatic fun unique(activities: Array<out ActivityInfo>): List<ActivityInfo> =
        activities.associateBy { ComponentName(it.packageName, it.name) }.values.toList()
}
