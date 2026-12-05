package dev.kuangjia.container.runtime

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.DisplayMetrics
import android.view.*
import android.view.inputmethod.InputMethodManager
import dev.kuangjia.container.hook.HookEngine
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.IdentityHashMap
import java.util.WeakHashMap

/** Cached window observation only. No display refresh, service lookup or input callback. */
object WindowDiagnostics {
    private val activities=mutableListOf<WeakReference<Activity>>()
    private val roots=WeakHashMap<View,WeakReference<Activity>>()
    private val cleanup=WeakHashMap<View,()->Unit>()
    private val limits=WeakHashMap<View,Limit>()
    private val backLimits=WeakHashMap<Activity,Limit>()
    private var installed=false

    internal class Limit(private val maximum: Int) {
        private var count=0
        private val previous=linkedMapOf<String,String>()
        @Synchronized fun admit(key: String,value: String): Boolean {
            if(count>=maximum || previous[key]==value) return false
            previous[key]=value; count++
            return true
        }
    }
    internal data class Cached(val readable: Boolean,val value: Any?) {
        fun present(): String = if(readable) (value!=null).toString() else "unavailable"
        fun type(): String = if(readable) value?.javaClass?.name ?: "none" else "unavailable"
        fun same(other: Cached): String = if(readable && other.readable) (value!=null && value===other.value).toString() else "unavailable"
    }
    internal fun readCached(owner: Any?,name: String): Cached = if(owner==null) Cached(false,null) else runCatching {
        Cached(true,Reflection.get(owner,name))
    }.getOrDefault(Cached(false,null))
    internal fun cached(owner: Any?,name: String): Any? = readCached(owner,name).value
    internal fun cachedDisplay(display: Any?): String {
        val info=cached(display,"mDisplayInfo")
        return "displayCached=${cached(display,"mDisplayId") as? Int ?: "unavailable"} rotationCached=${cached(info,"rotation") as? Int ?: "unavailable"}"
    }
    private fun viewRoot(view: View): Any? = cached(cached(view,"mAttachInfo"),"mViewRootImpl")
    private fun insets(view: View): WindowInsets? = cached(viewRoot(view),"mLastWindowInsets") as? WindowInsets
    private fun decor(activity: Activity): View? = cached(cached(activity,"mWindow"),"mDecor") as? View
    private fun emit(view: View,key: String,message: String) = runCatching {
        if(limits.getOrPut(view) { Limit(64) }.admit(key,message)) RuntimeLog.line(message)
    }
    private fun detach(view: View) {
        runCatching { cleanup.remove(view)?.invoke() }
        roots.remove(view); limits.remove(view)
    }
    internal fun removeFocusObservers(view: View,registered: ViewTreeObserver,
                                     focus: ViewTreeObserver.OnWindowFocusChangeListener,
                                     global: ViewTreeObserver.OnGlobalFocusChangeListener?=null) {
        // Attaching merges a floating observer into the live one and kills the original.
        val current=runCatching { view.viewTreeObserver }.getOrNull()
        listOfNotNull(registered,current?.takeUnless { it===registered }).forEach { observer ->
            runCatching { if(observer.isAlive) observer.removeOnWindowFocusChangeListener(focus) }
            runCatching { if(observer.isAlive && global!=null) observer.removeOnGlobalFocusChangeListener(global) }
        }
    }

    fun untrack(activity: Activity) {
        activities.removeAll { it.get() == null || it.get() === activity }
        roots.entries.filter { it.value.get() === activity }.map { it.key }.forEach { detach(it) }
        backLimits.remove(activity)
    }
    fun track(activity: Activity) {
        activities.removeAll { it.get()==null || it.get()?.isDestroyed==true }
        activities.add(WeakReference(activity))
        runCatching { decor(activity)?.let { observe(it,activity,"main") } }
        if(installed) return
        installed=true
        runCatching {
            Class.forName("android.view.WindowManagerGlobal").declaredMethods.filter { it.name in setOf("addView","updateViewLayout","removeView") }.forEach { method ->
                HookEngine.builder(method).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept { chain ->
                    val input=runCatching {
                        val args=chain.args
                        (args.firstOrNull() as? View) to args.filterIsInstance<WindowManager.LayoutParams>().firstOrNull()
                    }.getOrNull() ?: return@intercept chain.proceed()
                    val view=input.first
                    val params=input.second
                    val owner=runCatching { view?.let { findOwner(it,params) } }.getOrNull()
                    try {
                        val result=chain.proceed()
                        if(view!=null && owner!=null) {
                            if(method.name=="addView") runCatching { observe(view,owner,"attached") }
                            runCatching { snapshot(view,owner,method.name,params) }
                            if(method.name=="removeView") runCatching { detach(view) }
                        }
                        result
                    } catch(t: Throwable) {
                        if(owner!=null) runCatching { RuntimeLog.line("WINDOW_OPERATION_FAILED operation=${method.name} activity=${owner.javaClass.name} error=${t.javaClass.name}") }
                        throw t
                    }
                }
            }
        }.onFailure { runCatching { RuntimeLog.line("WINDOW_DIAGNOSTICS_UNAVAILABLE error=${it.javaClass.name}") } }
    }
    private fun findOwner(view: View,params: WindowManager.LayoutParams?): Activity? {
        roots[view]?.get()?.let { return it }
        return activities.mapNotNull { it.get() }.firstOrNull { activity ->
            var context: Context?=view.context
            var match=false
            repeat(12) {
                if(context===activity || context===cached(activity,"mBase")) match=true
                context=cached(context,"mBase") as? Context
            }
            val main=decor(activity)
            val window=cached(activity,"mWindow")
            match || (params?.token!=null && (params.token===main?.windowToken || params.token===cached(window,"mAppToken")))
        }
    }
    private fun observe(view: View,activity: Activity,kind: String) {
        if(roots.containsKey(view)) return
        roots[view]=WeakReference(activity)
        limits[view]=Limit(64)
        val reference=WeakReference(activity)
        val pending=mutableListOf<Runnable>()
        fun cancel() { pending.forEach { runCatching { view.removeCallbacks(it) } }; pending.clear() }
        fun schedule() {
            cancel()
            for(delay in listOf(100L,400L,1000L)) {
                val task=Runnable { runCatching {
                    reference.get()?.takeUnless { it.isDestroyed }?.let { owner ->
                        if(view.isAttachedToWindow) {
                            snapshot(view,owner,"$kind-settled-$delay")
                            inputSnapshot(view,kind,delay)
                            emit(view,"context","WINDOW_CONTEXT kind=$kind activity=${owner.javaClass.name}\n${contextSnapshot(view.context)}")
                            if(kind=="main") backSnapshot(view,owner,"settled")
                        }
                    }
                } }
                pending += task; view.postDelayed(task,delay)
            }
        }
        val focus=ViewTreeObserver.OnWindowFocusChangeListener { runCatching { schedule() } }
        val global=ViewTreeObserver.OnGlobalFocusChangeListener { _, focused -> runCatching { InputStallSampler.editorFocused(focused); schedule() } }
        val layout=View.OnLayoutChangeListener { _, l,t,r,b,ol,ot,or,ob ->
            if(l!=ol || t!=ot || r!=or || b!=ob) runCatching { schedule() }
        }
        val observer=view.viewTreeObserver
        val attach=object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { runCatching { schedule() } }
            override fun onViewDetachedFromWindow(v: View) { runCatching { detach(v) } }
        }
        cleanup[view]={
            cancel()
            removeFocusObservers(view,observer,focus,global)
            runCatching { view.removeOnLayoutChangeListener(layout) }
            runCatching { view.removeOnAttachStateChangeListener(attach) }
        }
        try {
            observer.addOnWindowFocusChangeListener(focus)
            observer.addOnGlobalFocusChangeListener(global)
            view.addOnLayoutChangeListener(layout); view.addOnAttachStateChangeListener(attach)
            schedule()
        } catch(failure: Throwable) { detach(view); throw failure }
    }
    private fun inputSnapshot(root: View,kind: String,delay: Long) {
        val focused=root.findFocus()
        val context=focused?.context ?: root.context
        val controller=cached(viewRoot(root),"mImeFocusController")
        val delegate=cached(controller,"mDelegate")
        val imm=cached(delegate,"this\$0") as? InputMethodManager
        // Never wait on IMM.mH: another thread can hold it across a system Binder call.
        val served=readCached(imm,"mServedView")
        val connection=readCached(imm,"mServedInputConnection")
        val editor=cached(imm,"mCurrentEditorInfo") as? android.view.inputmethod.EditorInfo
        val state="immState=cached-non-atomic servedMatches=${served.same(Cached(true,focused))} connectionPresent=${connection.present()} editorPackage=${editor?.packageName ?: "unavailable"}"
        val imeVisible=if(Build.VERSION.SDK_INT>=30) insets(root)?.isVisible(WindowInsets.Type.ime()) else null
        val display=cached(cached(root,"mAttachInfo"),"mDisplay")
        emit(root,"editor-$delay","WINDOW_EDITOR kind=$kind delay=$delay view=${focused?.javaClass?.name} viewFocus=${focused?.hasFocus()} windowFocus=${root.hasWindowFocus()} token=${focused?.windowToken!=null} tokenMatchesRoot=${focused!=null && focused.windowToken==root.windowToken} ${cachedDisplay(display)} identityGetter=${getterOwner(context,"getOpPackageName")} imeVisible=$imeVisible $state")
    }
    private fun snapshot(view: View,activity: Activity,operation: String,supplied: WindowManager.LayoutParams?=null) {
        val p=supplied ?: view.layoutParams as? WindowManager.LayoutParams
        val dm=cached(cached(cached(activity,"mResources"),"mResourcesImpl"),"mMetrics") as? DisplayMetrics
        val attach=cached(view,"mAttachInfo")
        val bars=if(Build.VERSION.SDK_INT>=30) insets(view)?.getInsets(WindowInsets.Type.systemBars())?.toString() else null
        emit(view,"state-$operation","WINDOW_STATE operation=$operation activity=${activity.javaClass.name} type=${p?.type} flags=${p?.flags} softInput=${p?.softInputMode} gravity=${p?.gravity} x=${p?.x} y=${p?.y} size=${view.width}x${view.height} metricsCached=${dm?.widthPixels}x${dm?.heightPixels} ${cachedDisplay(cached(attach,"mDisplay"))} focus=${view.hasWindowFocus()} token=${view.windowToken!=null} insetsCached=${bars ?: "unavailable"}")
    }
    private fun getterOwner(context: Context,name: String): String = runCatching {
        context.javaClass.getMethod(name).declaringClass.name
    }.getOrDefault("unavailable")
    internal fun contextSnapshot(context: Context): String {
        val seen=IdentityHashMap<Context,Boolean>()
        val lines=mutableListOf<String>()
        var current: Context?=context
        while(current!=null && lines.size<8 && seen.put(current,true)==null) {
            val item=current
            val info=(cached(item,"info") as? ApplicationInfo) ?: (cached(item,"mActivityInfo") as? ActivityInfo)?.applicationInfo
            val source=cached(item,"mAttributionSource")
            val state=cached(source,"mAttributionSourceState")
            lines += "  context=${item.javaClass.name} logicalCached=${info?.packageName ?: (cached(item,"mBasePackageName") as? String) ?: "unavailable"} opFieldCached=${cached(item,"mOpPackageName") as? String ?: "unavailable"} attributionPackageCached=${cached(state,"packageName") as? String ?: "unavailable"} attributionUidCached=${cached(state,"uid") as? Int ?: "unavailable"} attributionPidCached=${cached(state,"pid") as? Int ?: "unavailable"} opGetter=${getterOwner(item,"getOpPackageName")} attributionGetter=${getterOwner(item,"getAttributionSource") }"
            current=if(item is ContextWrapper) cached(item,"mBase") as? Context else null
        }
        return lines.joinToString("\n")
    }
    fun activityCreated(activity: Activity) = runCatching {
        val view=decor(activity) ?: return@runCatching
        emit(view,"activity-context","ACTIVITY_CONTEXT activity=${activity.javaClass.name}\n${contextSnapshot(activity)}")
        backSnapshot(view,activity,"created")
    }
    private data class Callback(val readable: Boolean,val value: Any?=null,val priority: Int?=null) {
        fun cached()=Cached(readable,value)
    }
    private fun topCallback(state: Cached,pending: Boolean): Callback {
        if(!state.readable) return Callback(false)
        var result=Callback(true)
        if(pending) {
            val pairs=state.value as? List<*> ?: return Callback(false)
            if(pairs.size>128) return Callback(false)
            for(pair in pairs) {
                val callback=readCached(pair,"first")
                val priority=cached(pair,"second") as? Int ?: return Callback(false)
                if(!callback.readable || callback.value==null) return Callback(false)
                // Priority -2 observes system navigation but is not a consuming back callback.
                if(priority==-2) continue
                if(result.priority==null || priority>=result.priority!!) result=Callback(true,callback.value,priority)
            }
        } else {
            val groups=state.value as? Map<*,*> ?: return Callback(false)
            if(groups.size>128) return Callback(false)
            for((key,value) in groups) {
                val priority=key as? Int ?: return Callback(false)
                val callbacks=value as? List<*> ?: return Callback(false)
                val callback=callbacks.lastOrNull() ?: continue
                if(result.priority==null || priority>result.priority!!) result=Callback(true,callback,priority)
            }
        }
        return result
    }
    private fun backEnabled(info: ActivityInfo?): String {
        val flags=cached(info,"privateFlags") as? Int ?: return "unavailable"
        val enable=cached(info,"PRIVATE_FLAG_ENABLE_ON_BACK_INVOKED_CALLBACK") as? Int ?: return "unavailable"
        val disable=cached(info,"PRIVATE_FLAG_DISABLE_ON_BACK_INVOKED_CALLBACK") as? Int ?: return "unavailable"
        if(flags and enable!=0) return "activity-enabled"
        if(flags and disable!=0) return "activity-disabled"
        val app=info?.applicationInfo
        val appFlags=cached(app,"privateFlagsExt") as? Int ?: return "unavailable"
        val appEnable=cached(app,"PRIVATE_FLAG_EXT_ENABLE_ON_BACK_INVOKED_CALLBACK") as? Int ?: return "unavailable"
        return if(appFlags and appEnable!=0) "application-enabled" else "application-disabled"
    }
    private fun callbackDelegate(owner: Any): Cached = runCatching {
        var type: Class<*>?=owner.javaClass
        repeat(12) {
            val current=type ?: return@runCatching Cached(false,null)
            if(current.name=="androidx.appcompat.view.WindowCallbackWrapper") {
                val field=current.getDeclaredField("mWrapped")
                if(field.type.name!="android.view.Window\$Callback") return@runCatching Cached(false,null)
                field.isAccessible=true
                return@runCatching Cached(true,field.get(owner))
            }
            type=current.superclass
        }
        Cached(false,null)
    }.getOrDefault(Cached(false,null))
    internal fun windowCallbackState(activity: Any,window: Any?): String {
        var current=readCached(window,"mCallback")
        val first=current.type()
        val visited=IdentityHashMap<Any,Boolean>()
        val path=mutableListOf<String>()
        var terminal="unavailable"
        var reaches="unavailable"
        var stop="unavailable"
        repeat(8) {
            if(stop!="unavailable") return@repeat
            if(!current.readable) { stop="unknown-delegate"; return@repeat }
            val item=current.value
            if(item==null) { terminal="none"; reaches="false"; stop="none"; return@repeat }
            if(visited.put(item,true)!=null) { stop="cycle"; return@repeat }
            path += item.javaClass.name
            if(item===activity) { terminal=item.javaClass.name; reaches="true"; stop="activity"; return@repeat }
            if(item is Activity) { terminal=item.javaClass.name; reaches="false"; stop="other-activity"; return@repeat }
            current=callbackDelegate(item)
        }
        if(stop=="unavailable") stop="limit"
        return "windowCallback=$first callbackPath=${path.joinToString("->")} callbackTerminal=$terminal callbackReachesActivity=$reaches callbackStop=$stop"
    }
    internal fun backState(activity: Any,window: Any?,root: Any?,focus: Boolean): String {
        val proxy=readCached(window,"mProxyOnBackInvokedDispatcher")
        val actual=readCached(proxy.value,"mActualDispatcher")
        val rootDispatcher=readCached(root,"mOnBackInvokedDispatcher")
        val dispatcher=if(rootDispatcher.value!=null) rootDispatcher else actual
        val queued=readCached(proxy.value,"mCallbacks")
        val pending=topCallback(queued,true)
        val registered=topCallback(readCached(dispatcher.value,"mOnBackInvokedCallbacks"),false)
        val top=if(dispatcher.value!=null) registered else pending
        val default=readCached(activity,"mDefaultBackCallback")
        val info=cached(activity,"mActivityInfo") as? ActivityInfo
        val activityToken=readCached(activity,"mToken")
        return "activity=${activity.javaClass.name} target=${info?.applicationInfo?.targetSdkVersion ?: "unavailable"} activityFlags=${cached(info,"privateFlags") as? Int ?: "unavailable"} appFlagsExt=${cached(info?.applicationInfo,"privateFlagsExt") as? Int ?: "unavailable"} backManifestCached=${backEnabled(info)} predictiveCached=${cached(dispatcher.value,"ENABLE_PREDICTIVE_BACK") as? Boolean ?: "unavailable"} enforcePredictiveCached=${cached(dispatcher.value,"ALWAYS_ENFORCE_PREDICTIVE_BACK") as? Boolean ?: "unavailable"} proxy=${proxy.type()} actual=${actual.type()} dispatcher=${dispatcher.type()} rootMatchesActual=${rootDispatcher.same(actual)} sessionBound=${readCached(dispatcher.value,"mWindowSession").present()} windowBound=${readCached(dispatcher.value,"mWindow").present()} defaultCallback=${default.type()} topSource=${if(dispatcher.value!=null) "dispatcher" else "pending"} topCallback=${top.cached().type()} priority=${top.priority ?: "unavailable"} topIsDefault=${top.cached().same(default)} topIsCompat=${top.cached().same(readCached(root,"mCompatOnBackInvokedCallback"))} rootViewMatchesDecor=${readCached(root,"mView").same(readCached(window,"mDecor"))} ${windowCallbackState(activity,window)} callbackCount=${(cached(dispatcher.value,"mAllCallbacks") as? Map<*,*>)?.size ?: "unavailable"} pendingCount=${(queued.value as? List<*>)?.size ?: "unavailable"} pendingTop=${pending.cached().type()} pendingPriority=${pending.priority ?: "unavailable"} activityToken=${activityToken.present()} windowTokenMatches=${activityToken.same(readCached(window,"mAppToken"))} focus=$focus"
    }
    private fun backSnapshot(view: View,activity: Activity,stage: String) = runCatching {
        if(Build.VERSION.SDK_INT<33) return@runCatching
        val data=backState(activity,cached(activity,"mWindow"),viewRoot(view),view.hasWindowFocus())
        if(backLimits.getOrPut(activity) { Limit(4) }.admit("back",data)) RuntimeLog.line("BACK_STATE stage=$stage $data")
    }.onFailure { runCatching { RuntimeLog.line("BACK_STATE_UNAVAILABLE type=${it.javaClass.name}") } }
}
