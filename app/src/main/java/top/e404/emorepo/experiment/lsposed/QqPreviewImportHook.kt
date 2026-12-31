package top.e404.emorepo.experiment.lsposed

import android.app.Activity
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/** 为 QQ 旧式表情抽屉追加导入入口。 */
internal object QqPreviewImportHook {
    private val hookedLegacyListenerMethods = ConcurrentHashMap.newKeySet<Method>()
    private val hookedLegacyShowMethods = ConcurrentHashMap.newKeySet<Method>()
    private val legacySources = Collections.synchronizedMap(WeakHashMap<Any, LegacySource>())

    fun installLegacyPanel(classLoader: ClassLoader) {
        val itemClass = Class.forName(LEGACY_ACTION_ITEM_CLASS, false, classLoader)
        val constructor = itemClass.getDeclaredConstructor().apply { isAccessible = true }
        val factory = Class.forName(LEGACY_FACTORY_CLASS, false, classLoader)
        val create = factory.declaredMethods.single { method ->
            Modifier.isStatic(method.modifiers) && method.returnType.name == LEGACY_SHEET_CLASS &&
                method.parameterTypes.map { it.name } == listOf(LEGACY_PARAM_CLASS)
        }
        XposedBridge.hookMethod(create, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val panel = param.result ?: return
                val show = panel.javaClass.getMethod("show")
                if (!hookedLegacyShowMethods.add(show)) return
                try {
                    XposedBridge.hookMethod(show, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val sheet = param.thisObject
                            val listener = findLegacyListener(sheet) ?: return
                            val fragment = instanceFields(listener.javaClass)
                                .singleOrNull { it.type.name == AIO_EMOTION_FRAGMENT_CLASS }
                                ?.apply { isAccessible = true }?.get(listener) ?: return
                            val activity = findActivity(fragment) ?: return
                            if (!QqLspModeGate.isLsposedEnabled(activity)) return
                            val file = resolveLegacyFile(fragment) ?: return
                            if (!hookLegacyClick(listener, itemClass)) return
                            val source = LegacySource(WeakReference(activity), file)
                            if (appendLegacyItem(sheet, itemClass, constructor, source)) {
                                QqPanelIntegration.log("已追加 QQ 旧式表情预览导入菜单")
                            }
                        }
                    })
                } catch (error: Throwable) {
                    hookedLegacyShowMethods.remove(show)
                    QqPanelIntegration.log("安装 QQ 旧式表情抽屉失败", error)
                }
            }
        })
    }

    private fun hookLegacyClick(listener: Any, itemClass: Class<*>): Boolean {
        val click = listener.javaClass.declaredMethods.singleOrNull { method ->
            method.returnType == Void.TYPE && method.parameterTypes.firstOrNull() == itemClass
        }?.apply { isAccessible = true } ?: return false
        if (!hookedLegacyListenerMethods.add(click)) return true
        try {
            XposedBridge.hookMethod(click, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val item = param.args.firstOrNull() ?: return
                    if (readInt(item, "action", "id") != LEGACY_ACTION_ID) return
                    val source = legacySources.remove(item) ?: return
                    param.result = null
                    val activity = source.activity.get() ?: return
                    if (!QqLspModeGate.isLsposedEnabled(activity)) return
                    runCatching { param.args.getOrNull(1)?.javaClass?.getMethod("dismiss")?.invoke(param.args[1]) }
                        .onFailure { QqPanelIntegration.log("关闭 QQ 旧式表情抽屉失败", it) }
                    EmoRepoMessageMenuHook.startResolvedPreviewImport(activity, source.file)
                }
            })
        } catch (error: Throwable) {
            hookedLegacyListenerMethods.remove(click)
            QqPanelIntegration.log("绑定 QQ 旧式表情按钮点击失败", error)
            return false
        }
        return true
    }

    private fun appendLegacyItem(
        panel: Any,
        itemClass: Class<*>,
        constructor: Constructor<*>,
        source: LegacySource,
    ): Boolean {
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val queue = ArrayDeque<Pair<Any, Int>>().apply { add(panel to 0) }
        while (queue.isNotEmpty()) {
            val (current, depth) = queue.removeFirst()
            if (!visited.add(current)) continue
            for (field in instanceFields(current.javaClass)) {
                field.isAccessible = true
                val value = runCatching { field.get(current) }.getOrNull() ?: continue
                if (field.type.isArray && field.type.componentType == List::class.java) {
                    @Suppress("UNCHECKED_CAST")
                    val rows = value as? Array<List<Any>> ?: continue
                    for (row in rows) {
                        @Suppress("UNCHECKED_CAST")
                        val items = row as? MutableList<Any> ?: continue
                        if (items.none(itemClass::isInstance)) continue
                        if (items.none { item -> readString(item, "label") in LEGACY_OPERATION_LABELS }) continue
                        val existing = items.firstOrNull { item -> readInt(item, "action", "id") == LEGACY_ACTION_ID }
                        if (existing != null) {
                            legacySources[existing] = source
                            return false
                        }
                        val custom = constructor.newInstance()
                        setField(custom, LEGACY_ACTION_ID, "action", "id")
                        setField(custom, MENU_TITLE, "label")
                        setField(custom, readInt(items.first(), "icon") ?: 0, "icon")
                        legacySources[custom] = source
                        items.add(0, custom)
                        return true
                    }
                }
                if (depth < OBJECT_SEARCH_DEPTH && field.type.name.contains("ShareActionSheet")) {
                    queue.add(value to depth + 1)
                }
            }
        }
        return false
    }

    private fun findLegacyListener(panel: Any): Any? {
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val queue = ArrayDeque<Pair<Any, Int>>().apply { add(panel to 0) }
        while (queue.isNotEmpty()) {
            val (current, depth) = queue.removeFirst()
            if (!visited.add(current)) continue
            for (field in instanceFields(current.javaClass)) {
                field.isAccessible = true
                val value = runCatching { field.get(current) }.getOrNull() ?: continue
                if (field.type.name == LEGACY_LISTENER_CLASS) return value
                if (depth < OBJECT_SEARCH_DEPTH && field.type.name.contains("ShareActionSheet")) {
                    queue.add(value to depth + 1)
                }
            }
        }
        return null
    }

    private fun resolveLegacyFile(fragment: Any): File? {
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val queue = ArrayDeque<Pair<Any, Int>>().apply { add(fragment to 0) }
        var record: Any? = null
        var modelFile: File? = null
        while (queue.isNotEmpty() && modelFile == null) {
            val (current, depth) = queue.removeFirst()
            if (!visited.add(current)) continue
            if (current !== fragment) modelFile = findKnownModelFile(current)
            instanceFields(current.javaClass).forEach { field ->
                field.isAccessible = true
                val value = runCatching { field.get(current) }.getOrNull() ?: return@forEach
                if (isMessageRecord(value)) record = value
                if (depth < OBJECT_SEARCH_DEPTH && LEGACY_SOURCE_PREFIXES.any { prefix ->
                        value.javaClass.name.startsWith(prefix)
                    }
                ) queue.add(value to depth + 1)
            }
        }
        return record?.let { resolveMessageFile(fragment, it) } ?: modelFile
    }

    fun resolveEmotionPreviewFile(fragment: Any, model: Any): File? {
        val record = instanceFields(model.javaClass)
            .singleOrNull { it.type.name == QQ_MESSAGE_RECORD_CLASS }
            ?.apply { isAccessible = true }?.get(model) ?: return null
        return resolveMessageFile(fragment, record)
    }

    private fun resolveMessageFile(fragment: Any, record: Any): File? {
        val resolver = fragment.javaClass.declaredMethods.singleOrNull { method ->
            method.returnType == File::class.java && method.parameterTypes.size == 1 &&
                method.parameterTypes[0].isAssignableFrom(record.javaClass)
        }?.apply { isAccessible = true } ?: return null
        return runCatching { resolver.invoke(fragment, record) as? File }
            .onFailure { QqPanelIntegration.log("读取 QQ 表情预览原文件失败", it) }
            .getOrNull()?.takeIf { file -> file.isFile && file.length() > 0L }
    }

    private fun findKnownModelFile(model: Any): File? {
        val fieldFile = instanceFields(model.javaClass)
            .filter { field -> field.type == String::class.java }
            .firstNotNullOfOrNull { field ->
                field.isAccessible = true
                existingFile(runCatching { field.get(model) as? String }.getOrNull())
            }
        if (fieldFile != null) return fieldFile
        return generateSequence(model.javaClass) { current -> current.superclass }
            .flatMap { current -> current.declaredMethods.asSequence() }
            .filter { method -> method.parameterTypes.isEmpty() && method.returnType == String::class.java }
            .firstNotNullOfOrNull { method ->
                method.isAccessible = true
                existingFile(runCatching { method.invoke(model) as? String }.getOrNull())
            }
    }

    private fun existingFile(path: String?): File? = path?.takeIf(String::isNotBlank)?.let(::File)
        ?.takeIf { candidate -> candidate.isFile && candidate.length() > 0L }

    private fun isMessageRecord(value: Any): Boolean = generateSequence(value.javaClass) { current ->
        current.superclass
    }.any { current -> current.name == QQ_MESSAGE_RECORD_CLASS }

    private fun findActivity(owner: Any): Activity? = owner.javaClass.methods.firstNotNullOfOrNull { method ->
        if (method.parameterTypes.isEmpty() && Activity::class.java.isAssignableFrom(method.returnType)) {
            runCatching { method.invoke(owner) as? Activity }.getOrNull()
        } else {
            null
        }
    }

    private fun instanceFields(type: Class<*>): Sequence<java.lang.reflect.Field> =
        generateSequence(type) { current -> current.superclass }
            .flatMap { current -> current.declaredFields.asSequence() }
            .filterNot { field -> Modifier.isStatic(field.modifiers) }

    private fun readInt(target: Any, vararg names: String): Int? = names.firstNotNullOfOrNull { name ->
        findField(target.javaClass, name)?.let { field -> runCatching { field.getInt(target) }.getOrNull() }
    }

    private fun readString(target: Any, vararg names: String): String? = names.firstNotNullOfOrNull { name ->
        findField(target.javaClass, name)?.let { field -> runCatching { field.get(target) as? String }.getOrNull() }
    }

    private fun setField(target: Any, value: Any, vararg names: String) {
        val field = names.firstNotNullOfOrNull { name -> findField(target.javaClass, name) }
            ?: error("QQ 菜单字段不存在：${names.joinToString()}")
        when (value) {
            is Int -> field.setInt(target, value)
            else -> field.set(target, value)
        }
    }

    private fun findField(type: Class<*>, name: String) = instanceFields(type)
        .firstOrNull { field -> field.name == name }
        ?.apply { isAccessible = true }

    private data class LegacySource(val activity: WeakReference<Activity>, val file: File)

    private const val LEGACY_FACTORY_CLASS = "com.tencent.mobileqq.widget.share.ShareActionSheetFactory"
    private const val LEGACY_SHEET_CLASS = "com.tencent.mobileqq.widget.share.ShareActionSheet"
    private const val LEGACY_PARAM_CLASS = "com.tencent.mobileqq.widget.share.ShareActionSheetV2\$Param"
    private const val LEGACY_ACTION_ITEM_CLASS =
        "com.tencent.mobileqq.utils.ShareActionSheetBuilder\$ActionSheetItem"
    private const val LEGACY_LISTENER_CLASS =
        "com.tencent.mobileqq.widget.share.ShareActionSheet\$OnItemClickListener"
    private const val AIO_EMOTION_FRAGMENT_CLASS =
        "com.tencent.mobileqq.emotionintegrate.AIOEmotionFragment"
    private const val QQ_MESSAGE_RECORD_CLASS = "com.tencent.mobileqq.data.MessageRecord"
    private const val LEGACY_ACTION_ID = 0x0E405
    private const val OBJECT_SEARCH_DEPTH = 3
    private const val MENU_TITLE = "表情仓"

    private val LEGACY_OPERATION_LABELS = setOf("添加到表情", "查看表情", "保存到手机", "定位聊天")
    private val LEGACY_SOURCE_PREFIXES = listOf(
        "com.tencent.mobileqq.emotionintegrate.",
        "com.tencent.mobileqq.emoticonview.",
    )
}
