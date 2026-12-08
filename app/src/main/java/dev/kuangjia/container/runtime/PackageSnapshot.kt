package dev.kuangjia.container.runtime

import android.content.pm.*
import android.os.Parcel

object PackageSnapshot {
    @Suppress("DEPRECATION")
    fun copy(source: PackageInfo, flags: Long, permissionGranted: (String) -> Boolean): PackageInfo {
        val parcel=Parcel.obtain()
        val result=try { source.writeToParcel(parcel,0); parcel.setDataPosition(0); PackageInfo.CREATOR.createFromParcel(parcel) } finally { parcel.recycle() }
        if(flags and PackageManager.GET_PERMISSIONS.toLong() == 0L) { result.permissions=null; result.requestedPermissions=null; result.requestedPermissionsFlags=null }
        else result.requestedPermissionsFlags=result.requestedPermissions?.mapIndexed { index, permission ->
            ((source.requestedPermissionsFlags?.getOrNull(index) ?: 0) and PackageInfo.REQUESTED_PERMISSION_GRANTED.inv()) or if(permissionGranted(permission)) PackageInfo.REQUESTED_PERMISSION_GRANTED else 0
        }?.toIntArray()
        if(flags and PackageManager.GET_ACTIVITIES.toLong()==0L) result.activities=null
        if(flags and PackageManager.GET_SERVICES.toLong()==0L) result.services=null
        if(flags and PackageManager.GET_PROVIDERS.toLong()==0L) result.providers=null
        if(flags and PackageManager.GET_RECEIVERS.toLong()==0L) result.receivers=null
        if(flags and PackageManager.GET_META_DATA.toLong()==0L) {
            result.applicationInfo?.metaData=null
            // Keep concrete array types in DEX. Combining different ComponentInfo
            // subclasses into one inferred collection can leave an Object-typed
            // receiver at the metaData field write, which ART rejects.
            for (activity: ActivityInfo in result.activities.orEmpty()) activity.metaData=null
            for (service: ServiceInfo in result.services.orEmpty()) service.metaData=null
            for (provider: ProviderInfo in result.providers.orEmpty()) provider.metaData=null
            for (receiver: ActivityInfo in result.receivers.orEmpty()) receiver.metaData=null
        }
        // Each field is independently requested. Keep the parser's legacy rotation
        // semantics and never substitute the host certificate or fabricated data.
        if(flags and PackageManager.GET_SIGNATURES.toLong()==0L) result.signatures=null
        if(flags and PackageManager.GET_SIGNING_CERTIFICATES.toLong()==0L) result.signingInfo=null
        return result
    }
}
