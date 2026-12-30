# 仅执行代码与资源裁剪以大幅减小安装包体积，保留类名与行号便于诊断日志与遥测崩溃排查。
-dontobfuscate
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,*Annotation*

# LSPosed 模块入口（由 assets/xposed_init 反射加载）与独立 DexKit 扫描器（独立 ClassLoader 反射调用）。
-keep class top.e404.emorepo.experiment.lsposed.EmoRepoXposedEntry { *; }
-keep class top.e404.emorepo.experiment.lsposed.IsolatedDexKitRunner { *; }
-keep class org.luckypray.dexkit.** { *; }
-dontwarn de.robv.android.xposed.**

# ByteBuddy 运行时通过内部 JavaDispatcher 与嵌入式 com.android.dx DEX 编译器动态生成 QQ 菜单代理子类，需完整保留。
-keep class net.bytebuddy.** { *; }
-keep class com.android.dx.** { *; }
-dontwarn net.bytebuddy.**
-dontwarn com.android.dx.**
-dontwarn java.lang.instrument.**
-dontwarn java.lang.invoke.**
-dontwarn java.lang.management.**
-dontwarn java.security.**
-dontwarn javax.lang.model.**
-dontwarn javax.tools.**
-dontwarn sun.misc.**

# Gson / Kotlinx Serialization 协议、诊断、遥测、导航路由与更新索引模型。
-keep class top.e404.emorepo.protocol.** { *; }
-keep class top.e404.emorepo.diagnostics.** { *; }
-keep class top.e404.emorepo.update.** { *; }
-keep class top.e404.emorepo.repository.LegacyOrderMigration** { *; }
-keep,includedescriptorclasses class top.e404.emorepo.ui.**Route** { *; }

# JGit 内部通过 NLS 反射填充 TranslationBundle 字段并动态探测传输/文件系统实现。
-keep class org.eclipse.jgit.nls.TranslationBundle { *; }
-keep class * extends org.eclipse.jgit.nls.TranslationBundle { *; }
-keep class org.eclipse.jgit.transport.** { *; }
-keep class org.eclipse.jgit.util.FS** { *; }
-keep class org.eclipse.jgit.internal.storage.file.** { *; }
-dontwarn org.eclipse.jgit.**
-dontwarn org.slf4j.**
-dontwarn org.ietf.jgss.**
-dontwarn javax.naming.**
-dontwarn javax.security.**

# WorkManager 反射构造 Worker。
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Coil 3 ViewTarget 与 GIF 解码器：防止 R8 垂直合并 GenericViewTarget/ImageViewTarget 时误删 onSuccess/updateImage。
-keep class coil3.target.** { *; }
-keep class coil3.gif.** { *; }
-keep class coil3.transition.** { *; }

# OkHttp / 常见可选平台类告警抑制。
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
-dontwarn com.google.errorprone.annotations.**
