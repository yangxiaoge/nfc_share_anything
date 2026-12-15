# 保留 Android 四大组件与自定义 HCE 服务
-keep public class * extends android.app.Activity
-keep public class * extends android.nfc.cardemulation.HostApduService
-keep public class * extends androidx.core.content.FileProvider

# 保留数据模型（避免被过度优化导致异常）
-keep class name.yxg.nfcshare.model.** { *; }

# 保留 ViewBinding 与接口回调
-keepclassmembers class * extends androidx.viewbinding.ViewBinding {
    public static ** inflate(...);
    public static ** bind(...);
}
-keep interface name.yxg.nfcshare.transfer.SocketTransportManager$Listener { *; }
