-dontwarn sun.misc.**

# 反射与指针漫步依赖精确的类名/方法名/字段名：保留 ArtLayoutStub 全部成员，
# 避免 R8 合并 NeverCall.a/b（会测得 stride=0）或删除 artMethod 等字段。
-dontobfuscate
-keep class com.minimundo.next.core.ArtLayoutStub { *; }
-keep class com.minimundo.next.core.ArtLayoutStub$* { *; }
-keep class com.minimundo.next.core.HiddenApiGate { *; }
-keep class com.minimundo.next.core.HiddenApiOffsets { *; }

# LSP AndroidHiddenApiBypass 移植路径：镜像类（测步长/读偏移/改写桩）与
# CoreOjClassLoader（字段物化载体）需按精确类名/字段名保留，NeverCall 的
# a/b/i/j/s/t 成员不可合并。
-keep class com.minimundo.next.core.HiddenApiBypass { *; }
-keep class com.minimundo.next.core.HiddenApiBypassHelper { *; }
-keep class com.minimundo.next.core.HiddenApiBypassHelper$* { *; }
-keep class com.minimundo.next.core.CoreOjClassLoader { *; }

# Manifest components and the stub pools referenced by class name.
-keep class com.minimundo.next.EngineApp { *; }
-keep class com.minimundo.next.host.LauncherActivity { *; }
-keep class com.minimundo.next.host.CloneEntryActivity { *; }
-keep class com.minimundo.next.host.AddAppActivity { *; }
-keep class com.minimundo.next.host.LocationActivity { *; }
-keep class com.minimundo.next.host.SimStore { *; }
-keep class com.minimundo.next.host.Ui { *; }
-keep class com.minimundo.next.clone.TargetProcess { *; }
-keep class com.minimundo.next.clone.TargetResetReceiver { *; }
-keep class com.minimundo.next.stub.BootstrapProvider { *; }
# R8 只靠 manifest 类名无法判定实例化路径：无 Java 引用时构造器与方法会被
# 清空并标 abstract，AppComponentFactory.newInstance 直接 InstantiationException。
-keep class com.minimundo.next.host.ApkUriProvider { *; }
-keep class com.minimundo.next.clone.CloneStubActivity { *; }
-keep class com.minimundo.next.clone.CloneStubActivity$* { *; }
-keep class com.minimundo.next.clone.CloneStubService { *; }
-keep class com.minimundo.next.clone.CloneStubService$* { *; }
-keep class com.minimundo.next.clone.CloneStubJobService { *; }
-keep class com.minimundo.next.clone.CloneStubJobService$* { *; }
-keep class com.minimundo.next.clone.CloneStubProvider { *; }
-keep class com.minimundo.next.clone.CloneStubProvider$* { *; }

# Target classes are resolved through the plugin ClassLoader.
-keepclassmembers class com.minimundo.next.clone.CloneContext { *; }

# 覆写「非 SDK / hidden 框架方法」的成员必须显式保留。
# R8 的裁剪依据是 --lib 传进去的 android.jar（SDK 桩），它不含
# Instrumentation.execStartActivity 这类 @hide 方法：于是覆写在 R8 眼里
# 既不是 override 也没有调用方，整段被删掉——源码里改了、dex 里没有，
# 现场表现为「改了但一点效果都没有」。CloneInstrumentation 靠反射挂进
# ActivityThread.mInstrumentation，同样属于 R8 看不见的调用链。
-keep class com.minimundo.next.clone.CloneInstrumentation { *; }

# CloneRuntime 里的等待/日志是行为本身：R8 在 --release 下会把
# `Future.get(timeout)` 的切片循环连同超时日志一起裁掉（实测 dex 里
# "clone prepare still running" 整段消失），等于把"可观测、有上限的等待"
# 悄悄还原成无上限等待。整类保留。
-keep class com.minimundo.next.clone.CloneRuntime { *; }
-keep class com.minimundo.next.core.CrashGuard { *; }
