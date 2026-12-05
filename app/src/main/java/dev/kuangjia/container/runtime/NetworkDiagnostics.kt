package dev.kuangjia.container.runtime

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dev.kuangjia.container.hook.HookEngine
import io.github.libxposed.api.XposedInterface
import java.net.*

object NetworkDiagnostics {
    fun category(error: Throwable): String = when(error) {
        is UnknownHostException -> "DNS"
        is javax.net.ssl.SSLException -> "TLS"
        is java.net.SocketTimeoutException -> "TIMEOUT"
        is java.net.ConnectException -> "CONNECT"
        is SecurityException -> "PERMISSION_OR_POLICY"
        else -> if(error.message?.contains("cleartext",ignoreCase=true)==true) "CLEARTEXT_POLICY" else "IO_OR_OTHER"
    }
    fun safeHost(value: String?): String = value?.takeIf { host -> host.isNotEmpty() && host.length<=253 && host.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in ".:[]_-" } } ?: "unavailable"
    fun install(context: Context, guest: ApplicationInfo) {
        runCatching {
            val cm=context.getSystemService(ConnectivityManager::class.java)
            val cap=cm.getNetworkCapabilities(cm.activeNetwork)
            val config=runCatching { ApplicationInfo::class.java.getField("networkSecurityConfigRes").getInt(guest) }.getOrNull()
            RuntimeLog.line("NETWORK_STATE internet=${cap?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)} validated=${cap?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} guestTarget=${guest.targetSdkVersion} guestCleartextFlag=${guest.flags and ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC!=0} guestNetworkConfig=$config processCleartext=${android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted}")
        }.onFailure { RuntimeLog.line("NETWORK_STATE_UNAVAILABLE error=${it.javaClass.name}") }
        RuntimeLog.line("NETWORK_COVERAGE Java DNS/HttpURLConnection/DownloadManager only; native and custom network stacks not observed; no errors does not establish connectivity")
        for(name in listOf("java.net.InetAddress","com.android.okhttp.internal.huc.HttpURLConnectionImpl","com.android.okhttp.internal.huc.HttpsURLConnectionImpl","android.app.DownloadManager")) {
            runCatching {
                Class.forName(name).declaredMethods.filter { it.name in setOf("getAllByName","connect","getInputStream","getResponseCode","enqueue") && !java.lang.reflect.Modifier.isAbstract(it.modifiers) }.forEach { method ->
                    HookEngine.builder(method).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept { chain ->
                        val host=runCatching { safeHost((chain.thisObject as? URLConnection)?.url?.host ?: if(method.name=="getAllByName") chain.args.firstOrNull() as? String else null) }.getOrDefault("unavailable")
                        try {
                            val result=chain.proceed()
                            runCatching { RuntimeLog.line("NETWORK_OPERATION operation=${method.name} host=$host result=${if(method.name=="getResponseCode") result as? Int else "completed"}") }
                            result
                        } catch(t: Throwable) { runCatching { RuntimeLog.line("NETWORK_FAILURE operation=${method.name} host=$host category=${category(t)} type=${t.javaClass.name}") }; throw t }
                    }
                }
            }.onFailure { RuntimeLog.line("NETWORK_ADAPTER_UNAVAILABLE adapter=$name error=${it.javaClass.name}") }
        }
    }
}
