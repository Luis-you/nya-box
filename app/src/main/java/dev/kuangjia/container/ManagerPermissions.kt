package dev.kuangjia.container

import android.Manifest.permission
import android.annotation.SuppressLint

/** Host runtime permissions used by imported applications; grants always come from Android. */
internal object ManagerPermissions {
    data class Group(val key: String, val title: String, val summary: String, val permissions: List<String>)

    // Permission names are inlined constants. Explicit sdk branches are also exercised by
    // version-boundary fixtures; production callers pass Build.VERSION.SDK_INT.
    @SuppressLint("InlinedApi")
    fun groups(sdk: Int): List<Group> = buildList {
        if (sdk >= 33) add(Group("notifications", "通知", "允许应用显示通知", listOf(permission.POST_NOTIFICATIONS)))
        if (sdk >= 33) {
            add(Group("photos", "照片和视频", "允许读取照片和视频，也可选择部分内容",
                listOf(permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VIDEO) +
                    if (sdk >= 34) listOf(permission.READ_MEDIA_VISUAL_USER_SELECTED) else emptyList()))
            add(Group("audio", "音频文件", "允许读取设备上的音频", listOf(permission.READ_MEDIA_AUDIO)))
        } else {
            add(Group("storage", "存储", "允许读取共享存储中的文件",
                listOf(permission.READ_EXTERNAL_STORAGE) + if (sdk <= 28) listOf(permission.WRITE_EXTERNAL_STORAGE) else emptyList()))
        }
        add(Group("camera", "相机", "供拍照、扫码等功能使用", listOf(permission.CAMERA)))
        add(Group("microphone", "麦克风", "供语音聊天和录音使用", listOf(permission.RECORD_AUDIO)))
        add(Group("location", "位置", "供定位和附近设备发现使用",
            listOf(permission.ACCESS_COARSE_LOCATION, permission.ACCESS_FINE_LOCATION)))
        if (sdk >= 31) add(Group("bluetooth", "附近设备", "允许发现和连接蓝牙及附近的 Wi-Fi 设备",
            listOf(permission.BLUETOOTH_SCAN, permission.BLUETOOTH_CONNECT) +
                if (sdk >= 33) listOf(permission.NEARBY_WIFI_DEVICES) else emptyList()))
        add(Group("phone", "电话状态", "允许读取通话状态和移动网络信息", listOf(permission.READ_PHONE_STATE)))
    }

    fun missing(groups: List<Group>, granted: (String) -> Boolean): List<String> {
        val missing = groups.flatMap { group ->
            // Full media access already includes selected items; don't re-prompt for that subset.
            if (group.key == "photos" && granted(permission.READ_MEDIA_IMAGES) && granted(permission.READ_MEDIA_VIDEO))
                emptyList() else group.permissions.filterNot(granted)
        }.distinct().toMutableList()
        // Android requires coarse and fine in the same request when upgrading approximate location.
        if (permission.ACCESS_FINE_LOCATION in missing && permission.ACCESS_COARSE_LOCATION !in missing)
            missing += permission.ACCESS_COARSE_LOCATION
        return missing
    }

    fun status(group: Group, granted: (String) -> Boolean): String {
        if (group.key == "photos") {
            if (granted(permission.READ_MEDIA_IMAGES) && granted(permission.READ_MEDIA_VIDEO)) return "已授权"
            if (granted(permission.READ_MEDIA_VISUAL_USER_SELECTED)) return "已选部分内容"
        }
        if (group.key == "location" && granted(permission.ACCESS_COARSE_LOCATION) && !granted(permission.ACCESS_FINE_LOCATION))
            return "大致位置"
        val count = group.permissions.count(granted)
        return when (count) { 0 -> "未授权"; group.permissions.size -> "已授权"; else -> "部分授权" }
    }
}
