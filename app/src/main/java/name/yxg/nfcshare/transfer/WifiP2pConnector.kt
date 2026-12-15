package name.yxg.nfcshare.transfer

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.NetworkInfo
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Wi-Fi Direct (P2P) 组网与直连管理器
 */
class WifiP2pConnector(private val context: Context) {

    private val manager: WifiP2pManager? =
        context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var receiver: BroadcastReceiver? = null
    private var onPeerConnectedCallback: ((WifiP2pInfo) -> Unit)? = null
    private var isGroupOwner = false

    fun init() {
        if (channel == null && manager != null) {
            channel = manager.initialize(context.applicationContext, Looper.getMainLooper(), null)
        }
        registerReceiver()
    }

    fun isSupported(): Boolean = manager != null

    /**
     * 发送方（或发起连接方）创建 P2P Group，返回 SSID 与密码用于 NFC 握手
     */
    @SuppressLint("MissingPermission")
    fun createGroup(
        onGroupReady: (ssid: String, passphrase: String) -> Unit,
        onError: (String) -> Unit
    ) {
        val mgr = manager ?: run {
            onError("当前设备不支持 Wi-Fi Direct")
            return
        }
        val ch = channel ?: run {
            init()
            channel
        } ?: run {
            onError("Wi-Fi Direct 初始化失败")
            return
        }

        // 先尝试清理旧组，再创建新组，避免残留状态导致建组失败
        mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                doCreateGroup(mgr, ch, onGroupReady, onError)
            }

            override fun onFailure(reason: Int) {
                doCreateGroup(mgr, ch, onGroupReady, onError)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun doCreateGroup(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        onGroupReady: (String, String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                // 若当前已连 Wi-Fi，优先与 STA 同频点建组（SCC 单信道并发），避免 MCC 异信道切换导致速率剧烈抖动
                val suffix = java.util.UUID.randomUUID().toString().replace("-", "").take(6).uppercase()
                val ssid = "DIRECT-NS-$suffix"
                val passphrase = java.util.UUID.randomUUID().toString().replace("-", "").take(12)
                val staFreq = getConnectedStaFrequency()
                val builder = WifiP2pConfig.Builder()
                    .setNetworkName(ssid)
                    .setPassphrase(passphrase)
                    .enablePersistentMode(false)

                if (staFreq > 0) {
                    builder.setGroupOperatingFrequency(staFreq)
                } else {
                    builder.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                }

                val config = builder.build()

                mgr.createGroup(ch, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        isGroupOwner = true
                        fetchGroupInfoWithRetry(mgr, ch, 10, onGroupReady, onError)
                    }

                    override fun onFailure(reason: Int) {
                        // 若指定频点/5GHz 建组失败，自动降级为系统默认建组
                        doCreateDefaultGroup(mgr, ch, onGroupReady, onError)
                    }
                })
                return
            } catch (_: Exception) {
                // 异常时回退默认建组
            }
        }
        doCreateDefaultGroup(mgr, ch, onGroupReady, onError)
    }

    @Suppress("DEPRECATION")
    private fun getConnectedStaFrequency(): Int {
        return try {
            val wifiMgr = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val freq = wifiMgr?.connectionInfo?.frequency ?: -1
            if (freq > 2400) freq else -1
        } catch (_: Exception) {
            -1
        }
    }

    @SuppressLint("MissingPermission")
    private fun doCreateDefaultGroup(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        onGroupReady: (String, String) -> Unit,
        onError: (String) -> Unit
    ) {
        mgr.createGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                isGroupOwner = true
                fetchGroupInfoWithRetry(mgr, ch, 10, onGroupReady, onError)
            }

            override fun onFailure(reason: Int) {
                onError("创建 P2P 热点失败 (错误码 $reason)，请检查是否已开启 Wi-Fi 和位置/附近设备权限")
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun fetchGroupInfoWithRetry(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        remainingTries: Int,
        onGroupReady: (String, String) -> Unit,
        onError: (String) -> Unit
    ) {
        mgr.requestGroupInfo(ch) { group ->
            if (group != null && !group.networkName.isNullOrBlank() && !group.passphrase.isNullOrBlank()) {
                onGroupReady(group.networkName, group.passphrase)
            } else if (remainingTries > 0) {
                mainHandler.postDelayed({
                    fetchGroupInfoWithRetry(mgr, ch, remainingTries - 1, onGroupReady, onError)
                }, 200)
            } else {
                onError("获取 P2P 热点凭证超时，请重试")
            }
        }
    }

    /**
     * 接收方通过 NFC 拿到的 SSID 与密码免弹窗直连对方 P2P Group
     */
    @SuppressLint("MissingPermission")
    fun connectByCredentials(
        ssid: String,
        passphrase: String,
        onConnected: (WifiP2pInfo) -> Unit,
        onError: (String) -> Unit
    ) {
        val mgr = manager ?: run {
            onError("当前设备不支持 Wi-Fi Direct")
            return
        }
        val ch = channel ?: run {
            init()
            channel
        } ?: run {
            onError("Wi-Fi Direct 初始化失败")
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onError("直连凭证模式需要 Android 10 及以上系统")
            return
        }

        isGroupOwner = false
        onPeerConnectedCallback = onConnected

        val config = WifiP2pConfig.Builder()
            .setNetworkName(ssid)
            .setPassphrase(passphrase)
            .enablePersistentMode(false)
            .build()

        // 连接前先清理可能残留的旧 P2P Group，避免偶发 ERROR(0)
        mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                doConnectWithConfig(mgr, ch, config, onError)
            }

            override fun onFailure(reason: Int) {
                doConnectWithConfig(mgr, ch, config, onError)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun doConnectWithConfig(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        config: WifiP2pConfig,
        onError: (String) -> Unit
    ) {
        mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                // 等待 WIFI_P2P_CONNECTION_CHANGED_ACTION 回调确认链路就绪
            }

            override fun onFailure(reason: Int) {
                onPeerConnectedCallback = null
                val detail = when (reason) {
                    WifiP2pManager.P2P_UNSUPPORTED -> "设备不支持 P2P"
                    WifiP2pManager.BUSY -> "系统 P2P 正忙，请稍后重试"
                    else -> "错误码 $reason，请确认定位/附近设备权限与系统位置开关已开启"
                }
                onError("连接对方 P2P 热点失败 ($detail)")
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        onPeerConnectedCallback = null
        val mgr = manager ?: return
        val ch = channel ?: return
        mgr.cancelConnect(ch, null)
        mgr.removeGroup(ch, null)
        isGroupOwner = false
    }

    fun release() {
        disconnect()
        receiver?.let {
            try {
                context.unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        receiver = null
    }

    private fun registerReceiver() {
        if (receiver != null) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) return
                @Suppress("DEPRECATION")
                val networkInfo = intent.getParcelableExtra<NetworkInfo>(WifiP2pManager.EXTRA_NETWORK_INFO)
                if (networkInfo?.isConnected == true) {
                    val mgr = manager ?: return
                    val ch = channel ?: return
                    mgr.requestConnectionInfo(ch) { info ->
                        if (info != null && info.groupFormed) {
                            val cb = onPeerConnectedCallback
                            onPeerConnectedCallback = null
                            cb?.invoke(info)
                        }
                    }
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
    }
}
