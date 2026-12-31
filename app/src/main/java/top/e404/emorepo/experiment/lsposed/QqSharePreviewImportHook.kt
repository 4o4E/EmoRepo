package top.e404.emorepo.experiment.lsposed

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/** Bind the visible preview to its own QQ share panel and follow that panel into its action row. */
internal object QqSharePreviewImportHook {
    private fun interface PreviewSource {
        fun capture(): ((Context) -> Unit)?
    }

    private val previewSource = ThreadLocal<PreviewSource>()
    private val initializingPart = ThreadLocal<Session?>()

    // QQ creates the panel, action part and adapter on the UI thread.
    private val sessionsByParam = WeakHashMap<Any, Session>()
    private val sessionsByPart = WeakHashMap<Any, Session>()
    private val sessionsByAdapter = WeakHashMap<Any, Session>()
    private val sessionsByAction = WeakHashMap<Any, WeakReference<Session>>()
    private val hookedClicks = mutableSetOf<Method>()
    private val hookedSetData = mutableSetOf<Method>()
    private val actionSequence = AtomicLong()

    fun install(context: Context, loader: ClassLoader) {
        val itemClass = QqSymbolLocator.resolveMethod(
            context, loader, QqSymbolLocator.MethodTarget.PREVIEW_APPEND_ACTION_ITEM, QqPanelIntegration::log,
        ).declaringClass
        val item = ActionContract(itemClass)
        val panelParamClass = loader.loadClass(PANEL_PARAM_CLASS)
        val partClass = loader.loadClass(ACTION_PART_CLASS)
        val partConstructor = partClass.getDeclaredConstructor(panelParamClass)
        val initView = partClass.getDeclaredMethod("onInitView", View::class.java)
        val apiClass = loader.loadClass(SHARE_PANEL_API_CLASS)
        val createPanel = apiClass.declaredMethods.single { method ->
            method.name == "createSharePanel" && method.parameterTypes.size == 2 &&
                Activity::class.java.isAssignableFrom(method.parameterTypes[0]) &&
                method.parameterTypes[1] == String::class.java &&
                method.returnType.isInterface
        }
        val fragmentClass = loader.loadClass(PANEL_FRAGMENT_CLASS)
        val fragmentParam = checkNotNull(instanceField(fragmentClass, panelParamClass))
        val fragmentViewCreated = fragmentClass.getDeclaredMethod("onViewCreated", View::class.java, Bundle::class.java)
        val dismiss = fragmentClass.getMethod("dismiss")
        val recyclerClass = loader.loadClass(RECYCLER_CLASS)
        val adapterBase = loader.loadClass("$RECYCLER_CLASS\$Adapter")
        val attachAdapter = recyclerClass.getMethod("setAdapter", adapterBase)
        val callbackType = loader.loadClass("kotlin.jvm.functions.Function1")
        hookAdapters(attachAdapter, initView, callbackType, item)
        XposedBridge.hookMethod(fragmentViewCreated, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val session = sessionsByParam[fragmentParam.get(param.thisObject)] ?: return
                session.fragment = WeakReference(param.thisObject)
            }
        })
        XposedBridge.hookMethod(partConstructor, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val session = sessionsByParam[param.args[0]] ?: return
                sessionsByPart[param.thisObject] = session
            }
        })
        XposedBridge.hookMethod(createPanel, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val source = previewSource.get() ?: return
                val activity = param.args[0] as Activity
                val panel = param.result ?: return
                if (!QqLspModeGate.isLsposedEnabled(activity)) return
                runCatching {
                    val panelParam = instanceField(panel.javaClass, panelParamClass)?.get(panel)
                        ?: error("QQ 分享面板缺少唯一参数")
                    val importAction = source.capture() ?: return
                    sessionsByParam[panelParam] = Session(
                        WeakReference(activity), dismiss, importAction,
                    )
                }.onFailure { QqPanelIntegration.log("绑定 QQ 预览原图失败", it) }
            }
        })
        runCatching {
            val show = loader.loadClass(GALLERY_MORE_PART_CLASS).declaredMethods.single { method ->
                method.name == "showActionSheet" && method.returnType == Void.TYPE &&
                    method.parameterTypes.map { it.name } == listOf(GALLERY_MEDIA_INFO_CLASS, "boolean")
            }
            hookSource(show) { param -> EmoRepoMessageMenuHook.capturePreviewImport(param.thisObject) }
            QqPanelIntegration.log("已安装 QQ 聊天图片预览分享入口")
        }.onFailure { QqPanelIntegration.log("安装 QQ 聊天图片预览分享入口失败", it) }

        runCatching {
            val show = QqSymbolLocator.resolveMethod(
                context, loader, QqSymbolLocator.MethodTarget.EMOTION_PREVIEW_SHARE, QqPanelIntegration::log,
            )
            val modelIndex = show.parameterTypes.indices.single { index ->
                show.parameterTypes[index].methods.any {
                    it.parameterTypes.isEmpty() && it.returnType.name == QqSymbolLocator.QQ_PIC_ELEMENT_CLASS
                }
            }
            val fragmentIndex = show.parameterTypes.indexOfFirst { it.name == EMOTION_PREVIEW_FRAGMENT_CLASS }
            hookSource(show) { param ->
                val model = param.args[modelIndex] ?: return@hookSource null
                val fragment = if (fragmentIndex >= 0) param.args[fragmentIndex] else param.thisObject
                val file = fragment?.let { QqPreviewImportHook.resolveEmotionPreviewFile(it, model) }
                if (file != null) {
                    val importFile: (Context) -> Unit = { activity ->
                        QqPanelIntegration.log("使用 QQ 表情预览原文件：size=${file.length()}")
                        EmoRepoMessageMenuHook.startResolvedPreviewImport(activity, file)
                    }
                    importFile
                } else {
                    EmoRepoMessageMenuHook.captureEmotionPreviewImport(model)
                }
            }
            QqPanelIntegration.log("已安装 QQ 聊天表情预览分享入口")
        }.onFailure { QqPanelIntegration.log("安装 QQ 聊天表情预览分享入口失败", it) }
    }

    private fun hookSource(
        method: Method,
        source: (XC_MethodHook.MethodHookParam) -> ((Context) -> Unit)?,
    ) {
        XposedBridge.hookMethod(method, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                param.setObjectExtra(PREVIOUS_SCOPE, previewSource.get())
                previewSource.set(PreviewSource { source(param) })
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                previewSource.set(param.getObjectExtra(PREVIOUS_SCOPE) as? PreviewSource)
            }
        })
    }

    private fun hookAdapters(
        attachAdapter: Method,
        initView: Method,
        callbackType: Class<*>,
        item: ActionContract,
    ) {
        XposedBridge.hookMethod(initView, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                param.setObjectExtra(PREVIOUS_SCOPE, initializingPart.get())
                initializingPart.set(sessionsByPart[param.thisObject])
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                initializingPart.set(param.getObjectExtra(PREVIOUS_SCOPE) as? Session)
            }
        })
        XposedBridge.hookMethod(attachAdapter, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val session = initializingPart.get() ?: return
                val adapter = param.args[0] ?: return
                if (!adapter.javaClass.name.startsWith(ACTION_PACKAGE)) return
                val setData = adapter.javaClass.declaredMethods.singleOrNull { method ->
                    method.name == "setData" && method.returnType == Void.TYPE &&
                        method.parameterTypes.contentEquals(arrayOf(List::class.java))
                } ?: return
                runCatching {
                    val callback = instanceField(adapter.javaClass, callbackType)?.get(adapter) ?: return
                    val click = callback.javaClass.declaredMethods.singleOrNull { method ->
                        method.returnType == Void.TYPE && method.parameterTypes.contentEquals(arrayOf(item.baseType))
                    } ?: return
                    if (click !in hookedClicks) {
                        hookClick(click, item)
                        hookedClicks.add(click)
                    }
                    if (setData !in hookedSetData) {
                        XposedBridge.hookMethod(setData, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val binding = sessionsByAdapter[param.thisObject] ?: return
                                runCatching { appendAction(param, binding, item) }
                                    .onFailure { QqPanelIntegration.log("追加 QQ 预览分享入口失败", it) }
                            }
                        })
                        hookedSetData.add(setData)
                    }
                    sessionsByAdapter[adapter] = session
                }.onFailure { QqPanelIntegration.log("绑定 QQ 预览操作行失败", it) }
            }
        })
    }

    private fun appendAction(param: XC_MethodHook.MethodHookParam, session: Session, item: ActionContract) {
        val activity = session.activity.get() ?: return
        if (!QqLspModeGate.isLsposedEnabled(activity)) return
        val adapter = param.thisObject
        val selectedAdapter = session.operationAdapter?.get()
        if (selectedAdapter != null && selectedAdapter !== adapter) return
        val actions = param.args[0] as? List<*> ?: return
        val nativeAction = actions.firstOrNull { action ->
            action != null && item.baseType.isInstance(action) &&
                (item.id.invoke(action) in NATIVE_ICON_IDS || item.label.invoke(action)?.toString() in NATIVE_ICON_LABELS)
        } ?: return
        val icon = item.icon.invoke(nativeAction) as Int
        if (icon == 0) return
        val custom = session.action ?: item.constructor.newInstance(
            "emorepo_import_${actionSequence.incrementAndGet()}", icon, "表情仓",
        ).also { action ->
            session.action = action
            sessionsByAction[action] = WeakReference(session)
            QqPanelIntegration.log("已追加 QQ 预览分享菜单")
        }
        session.operationAdapter = WeakReference(adapter)
        if (actions.none { it === custom }) param.args[0] = listOf(custom) + actions
    }

    private fun hookClick(click: Method, item: ActionContract) {
        XposedBridge.hookMethod(click, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val action = param.args[0] ?: return
                if (!item.baseType.isInstance(action)) return
                val actionId = item.id.invoke(action) as? String ?: return
                if (!actionId.startsWith("emorepo_import_")) return
                param.result = null
                val session = sessionsByAction.remove(action)?.get() ?: return
                val activity = session.activity.get() ?: return
                if (activity.isFinishing || activity.isDestroyed || !QqLspModeGate.isLsposedEnabled(activity)) return
                val fragment = session.fragment?.get() ?: return
                runCatching {
                    session.dismiss.invoke(fragment)
                    session.importAction(activity)
                }.onFailure { QqPanelIntegration.log("打开 QQ 预览导入列表失败", it) }
            }
        })
    }

    private fun instanceField(type: Class<*>, fieldClass: Class<*>) =
        generateSequence(type) { it.superclass }.flatMap { it.declaredFields.asSequence() }
            .filter { field -> !Modifier.isStatic(field.modifiers) && field.type == fieldClass }
            .singleOrNull()?.apply { isAccessible = true }

    private class ActionContract(item: Class<*>) {
        val baseType: Class<*> = requireNotNull(item.superclass)
        val constructor: Constructor<*> = item.getConstructor(
            String::class.java, Int::class.javaPrimitiveType, CharSequence::class.java,
        )
        val id = getter(String::class.java)
        val icon = getter(Int::class.javaPrimitiveType!!)
        val label = getter(CharSequence::class.java)

        private fun getter(type: Class<*>): Method = baseType.declaredMethods.single {
            !Modifier.isStatic(it.modifiers) && it.parameterTypes.isEmpty() && it.returnType == type
        }.apply { isAccessible = true }
    }

    private class Session(
        val activity: WeakReference<Activity>,
        val dismiss: Method,
        val importAction: (Context) -> Unit,
    ) {
        var fragment: WeakReference<Any>? = null
        var operationAdapter: WeakReference<Any>? = null
        var action: Any? = null
    }

    private const val PREVIOUS_SCOPE = "emorepo.previousScope"
    private const val ACTION_PACKAGE = "com.tencent.mobileqq.sharepanel.action."
    private const val ACTION_PART_CLASS = "${ACTION_PACKAGE}ShareActionPart"
    private const val PANEL_FRAGMENT_CLASS = "com.tencent.mobileqq.sharepanel.fragment.SharePanelDialogFragment"
    private const val PANEL_PARAM_CLASS = "com.tencent.mobileqq.sharepanel.launcher.SharePanelParam"
    private const val SHARE_PANEL_API_CLASS = "com.tencent.mobileqq.sharepanel.api.impl.SharePanelApiImpl"
    private const val RECYCLER_CLASS = "androidx.recyclerview.widget.RecyclerView"
    private const val EMOTION_PREVIEW_FRAGMENT_CLASS = "com.tencent.mobileqq.emotionintegrate.AIOEmotionFragment"
    private const val GALLERY_MORE_PART_CLASS = "com.tencent.qqnt.aio.gallery.part.NTAIOLayerMorePart"
    private const val GALLERY_MEDIA_INFO_CLASS = "com.tencent.richframework.gallery.bean.RFWLayerItemMediaInfo"
    private val NATIVE_ICON_IDS = setOf("favorite", "save", "save_to_phone", "add_emote")
    private val NATIVE_ICON_LABELS = setOf("收藏", "保存到手机", "添加到表情")
}
