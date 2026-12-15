package name.yxg.nfcshare.ui

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import kotlinx.coroutines.launch
import name.yxg.nfcshare.R
import name.yxg.nfcshare.databinding.ActivityMainBinding
import name.yxg.nfcshare.databinding.ItemPendingSendBinding
import name.yxg.nfcshare.model.HandshakePayload
import name.yxg.nfcshare.model.PendingSendItem
import name.yxg.nfcshare.model.TransferItem
import name.yxg.nfcshare.model.TransferStatus
import name.yxg.nfcshare.model.TransferType
import name.yxg.nfcshare.nfc.NfcHandshakeBus
import name.yxg.nfcshare.nfc.NfcReaderController
import name.yxg.nfcshare.transfer.SocketTransportManager
import name.yxg.nfcshare.transfer.WifiP2pConnector
import java.io.File

/**
 * 主界面：V2.0 现代简约版，支持四种连接状态、待发队列卡片、三入口发送与双向快传
 */
class MainActivity : AppCompatActivity(), SocketTransportManager.Listener {

    private enum class UiConnState {
        IDLE,
        CONNECTING,
        CONNECTED,
        TRANSFERRING
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: TransferAdapter
    private lateinit var nfcReader: NfcReaderController
    private lateinit var p2pConnector: WifiP2pConnector
    private lateinit var transportManager: SocketTransportManager

    private val pendingQueue = mutableListOf<PendingSendItem>()
    private var currentHandshakePayload: HandshakePayload? = null
    private var isPreparingTouch = false
    private var connectedPeerName: String = ""
    private var lastSpeedBytes = 0L
    private var lastSpeedTime = 0L
    private var currentSpeedText = ""

    private var pendingActionAfterPermission: (() -> Unit)? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val p2pGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }

        if (p2pGranted && results.values.all { it }) {
            val action = pendingActionAfterPermission
            pendingActionAfterPermission = null
            action?.invoke()
        } else if (p2pGranted) {
            val action = pendingActionAfterPermission
            pendingActionAfterPermission = null
            action?.invoke()
        } else {
            pendingActionAfterPermission = null
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("需要权限才能碰一碰快传")
                .setMessage("Wi-Fi Direct 极速直连需要「附近设备」或「位置信息」权限，否则无法建立传输通道。")
                .setPositiveButton("重新授权") { _, _ -> ensureStartupPermissions {} }
                .setNegativeButton("暂不", null)
                .show()
        }
    }

    private val pickFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        uris.forEach { uri ->
            enqueueOrSend(queryUriMeta(uri))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets()

        nfcReader = NfcReaderController(this)
        p2pConnector = WifiP2pConnector(this).apply { init() }
        transportManager = SocketTransportManager(this, this)

        setupRecyclerView()
        setupListeners()
        observeIncomingNfcHandshake()
        handleShareIntent(intent)

        renderConnectionState(
            state = UiConnState.IDLE,
            subText = "|  ⚡ 待机接收中，随时可被碰",
            peerName = "等待碰一碰连接",
            peerDesc = "打开应用即可接收，或点击下方连接发送"
        )
        // 首次打开应用即申请全部必需运行时权限（附近设备/定位、低版本存储），确保立即可用
        ensureStartupPermissions {}
    }

    override fun onResume() {
        super.onResume()
        nfcReader.enableForegroundDispatch()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun setupEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
    }

    private fun applySystemBarInsets() {
        val headerBaseTop = binding.layoutBrandHeader.paddingTop
        val contentBaseBottom = binding.layoutMainContent.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.layoutBrandHeader.setPadding(
                binding.layoutBrandHeader.paddingLeft,
                headerBaseTop + sysBars.top,
                binding.layoutBrandHeader.paddingRight,
                binding.layoutBrandHeader.paddingBottom
            )
            binding.layoutMainContent.setPadding(
                binding.layoutMainContent.paddingLeft,
                binding.layoutMainContent.paddingTop,
                binding.layoutMainContent.paddingRight,
                contentBaseBottom + sysBars.bottom
            )
            insets
        }
    }

    override fun onPause() {
        super.onPause()
        nfcReader.stopReading()
        nfcReader.disableForegroundDispatch()
    }

    override fun onDestroy() {
        super.onDestroy()
        nfcReader.stopReading()
        transportManager.release()
        p2pConnector.release()
    }

    private fun setupRecyclerView() {
        adapter = TransferAdapter(
            onOpenOrInstall = { item -> openOrInstallReceivedItem(item) },
            onDelete = { item -> deleteTransferItem(item) }
        )
        binding.rvTransfers.layoutManager = LinearLayoutManager(this)
        binding.rvTransfers.adapter = adapter
    }

    private fun setupListeners() {
        binding.btnConnectionAction.setOnClickListener {
            when {
                transportManager.isConnected -> disconnectAll()
                isPreparingTouch -> cancelTouchConnectFlow()
                else -> ensureP2pPermissionsThenConnect()
            }
        }

        binding.btnRefreshConnection.setOnClickListener {
            if (transportManager.isConnected) {
                Toast.makeText(this, "当前已与 $connectedPeerName 保持直连", Toast.LENGTH_SHORT).show()
            } else {
                cancelTouchConnectFlow()
                ensureP2pPermissionsThenConnect()
            }
        }

        binding.btnAddMorePending.setOnClickListener {
            pickFilesLauncher.launch(arrayOf("*/*"))
        }

        binding.btnSendText.setOnClickListener {
            val text = binding.etMessage.text?.toString()?.trim().orEmpty()
            if (text.isEmpty()) return@setOnClickListener
            binding.etMessage.setText("")
            enqueueOrSend(PendingSendItem.Text(text))
        }

        binding.btnPasteSend.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
            if (clipText.isNullOrEmpty()) {
                Toast.makeText(this, "剪贴板为空", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            enqueueOrSend(PendingSendItem.Text(clipText))
        }

        binding.btnPickFile.setOnClickListener {
            pickFilesLauncher.launch(arrayOf("*/*"))
        }

        binding.btnPickApk.setOnClickListener {
            AppPickerDialog.show(this, lifecycleScope) { apkItem ->
                enqueueOrSend(apkItem)
            }
        }
    }

    private fun observeIncomingNfcHandshake() {
        lifecycleScope.launch {
            NfcHandshakeBus.incomingHandshakes.collect { payload ->
                nfcReader.stopReading()
                isPreparingTouch = false
                ensureP2pPermissions {
                    connectToPeerByHandshake(payload)
                }
            }
        }
    }

    private fun enqueueOrSend(item: PendingSendItem) {
        if (transportManager.isConnected) {
            transportManager.sendItem(item)
            return
        }
        pendingQueue.add(item)
        renderPendingQueue()
        if (!isPreparingTouch) {
            ensureP2pPermissionsThenConnect()
        }
    }

    private fun ensureP2pPermissionsThenConnect() {
        ensureStartupPermissions {
            startTouchConnectFlow()
        }
    }

    private fun ensureStartupPermissions(onGranted: () -> Unit) {
        ensureP2pPermissions(includeStorage = true, onGranted = onGranted)
    }

    private fun ensureP2pPermissions(includeStorage: Boolean = false, onGranted: () -> Unit) {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }

        if (includeStorage && Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }

        if (needed.isEmpty()) {
            onGranted()
        } else {
            pendingActionAfterPermission = onGranted
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun connectToPeerByHandshake(payload: HandshakePayload) {
        renderConnectionState(
            state = UiConnState.CONNECTING,
            subText = "|  ⚡ 高速通道建立中…",
            peerName = payload.deviceName,
            peerDesc = "正在直连对方 Wi-Fi P2P 通道…"
        )
        p2pConnector.connectByCredentials(
            ssid = payload.ssid,
            passphrase = payload.passphrase,
            onConnected = { info ->
                val hostIp = info.groupOwnerAddress?.hostAddress ?: payload.hostIp
                transportManager.connectToServer(
                    hostIp = hostIp,
                    port = payload.port,
                    token = payload.token,
                    localDeviceName = Build.MODEL
                ) { err ->
                    runOnUiThread {
                        renderConnectionState(
                            state = UiConnState.IDLE,
                            subText = "|  ⚡ $err",
                            peerName = "等待碰一碰连接",
                            peerDesc = "请重新碰一碰设备背部"
                        )
                        Toast.makeText(this@MainActivity, err, Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onError = { err ->
                runOnUiThread {
                    renderConnectionState(
                        state = UiConnState.IDLE,
                        subText = "|  ⚡ $err",
                        peerName = "等待碰一碰连接",
                        peerDesc = "请检查权限与位置开关后重试"
                    )
                    Toast.makeText(this@MainActivity, err, Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    private fun startTouchConnectFlow() {
        if (!nfcReader.isNfcSupported()) {
            Toast.makeText(this, "当前设备不支持 NFC", Toast.LENGTH_SHORT).show()
            return
        }
        if (!nfcReader.isNfcEnabled()) {
            Toast.makeText(this, "请先开启系统 NFC", Toast.LENGTH_SHORT).show()
            startActivity(Intent(Settings.ACTION_NFC_SETTINGS))
            return
        }

        isPreparingTouch = true
        renderConnectionState(
            state = UiConnState.CONNECTING,
            subText = "|  ⚡ 正在准备 P2P 热点…",
            peerName = "准备碰一碰连接",
            peerDesc = "请稍候 1 秒…"
        )

        val (port, token) = transportManager.startServer(Build.MODEL)
        p2pConnector.createGroup(
            onGroupReady = { ssid, passphrase ->
                currentHandshakePayload = HandshakePayload(
                    ssid = ssid,
                    passphrase = passphrase,
                    hostIp = "192.168.49.1",
                    port = port,
                    token = token,
                    deviceName = Build.MODEL
                )
                runOnUiThread {
                    if (!isPreparingTouch) return@runOnUiThread
                    renderConnectionState(
                        state = UiConnState.CONNECTING,
                        subText = "|  ⚡ 请将手机背部轻触对方手机",
                        peerName = "等待 NFC 碰一碰",
                        peerDesc = "对方只需打开本应用并亮屏解锁"
                    )
                    nfcReader.startReading(
                        payloadProvider = { currentHandshakePayload },
                        onSuccess = { peerName ->
                            runOnUiThread {
                                isPreparingTouch = false
                                renderConnectionState(
                                    state = UiConnState.CONNECTING,
                                    subText = "|  ⚡ 高速通道建立中…",
                                    peerName = peerName,
                                    peerDesc = "已碰触，等待建立高速连接…"
                                )
                            }
                        },
                        onError = { err ->
                            runOnUiThread {
                                Toast.makeText(this@MainActivity, err, Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                }
            },
            onError = { err ->
                runOnUiThread {
                    isPreparingTouch = false
                    renderConnectionState(
                        state = UiConnState.IDLE,
                        subText = "|  ⚡ $err",
                        peerName = "等待碰一碰连接",
                        peerDesc = "点击下方按钮可重试连接"
                    )
                    Toast.makeText(this@MainActivity, err, Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    private fun cancelTouchConnectFlow() {
        isPreparingTouch = false
        nfcReader.stopReading()
        p2pConnector.disconnect()
        transportManager.release()
        renderConnectionState(
            state = UiConnState.IDLE,
            subText = "|  ⚡ 待机接收中，随时可被碰",
            peerName = "等待碰一碰连接",
            peerDesc = "打开应用即可接收，或点击下方连接发送"
        )
    }

    private fun disconnectAll() {
        isPreparingTouch = false
        connectedPeerName = ""
        nfcReader.stopReading()
        transportManager.release()
        p2pConnector.disconnect()
        renderConnectionState(
            state = UiConnState.IDLE,
            subText = "|  ⚡ 已断开，恢复待机接收",
            peerName = "等待碰一碰连接",
            peerDesc = "打开应用即可接收，或点击下方连接发送"
        )
    }

    private fun flushPendingQueue() {
        if (pendingQueue.isEmpty()) return
        val copy = pendingQueue.toList()
        pendingQueue.clear()
        renderPendingQueue()
        copy.forEach { transportManager.sendItem(it) }
    }

    private fun renderPendingQueue() {
        if (pendingQueue.isEmpty()) {
            binding.cardPendingQueue.visibility = View.GONE
            return
        }
        binding.cardPendingQueue.visibility = View.VISIBLE
        binding.tvPendingCount.text = "待发送 ${pendingQueue.size} 项 >"
        binding.layoutPendingList.removeAllViews()

        val inflater = LayoutInflater.from(this)
        pendingQueue.forEachIndexed { index, pending ->
            val itemBinding = ItemPendingSendBinding.inflate(inflater, binding.layoutPendingList, false)
            when (pending) {
                is PendingSendItem.Text -> {
                    itemBinding.tvPendingTitle.text = pending.content
                    itemBinding.tvPendingSub.text = "文字/链接 · ${pending.content.length} 字符"
                }
                is PendingSendItem.ContentUri -> {
                    itemBinding.tvPendingTitle.text = pending.fileName
                    val sizeStr = Formatter.formatFileSize(this, pending.sizeBytes)
                    val kind = if (pending.isApk) "APK 安装包" else "文件"
                    itemBinding.tvPendingSub.text = "$sizeStr · $kind"
                }
                is PendingSendItem.LocalApk -> {
                    itemBinding.tvPendingTitle.text = pending.displayFileName
                    val sizeStr = Formatter.formatFileSize(this, pending.sizeBytes)
                    itemBinding.tvPendingSub.text = "$sizeStr · 本机应用 APK"
                }
            }
            itemBinding.btnRemovePending.setOnClickListener {
                if (index in pendingQueue.indices) {
                    pendingQueue.removeAt(index)
                    renderPendingQueue()
                }
            }
            binding.layoutPendingList.addView(itemBinding.root)
        }
    }

    private fun renderConnectionState(
        state: UiConnState,
        subText: String,
        peerName: String,
        peerDesc: String
    ) {
        val colorRes = when (state) {
            UiConnState.IDLE -> R.color.status_ready
            UiConnState.CONNECTING -> R.color.status_warn
            UiConnState.CONNECTED -> R.color.status_connected
            UiConnState.TRANSFERRING -> R.color.primary
        }
        val stateLabel = when (state) {
            UiConnState.IDLE -> "未发现设备"
            UiConnState.CONNECTING -> "正在连接"
            UiConnState.CONNECTED -> "已连接"
            UiConnState.TRANSFERRING -> "正在传输"
        }

        val color = ContextCompat.getColor(this, colorRes)
        binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(color)
        binding.tvStateTitle.setTextColor(color)
        binding.tvStateTitle.text = stateLabel
        binding.tvStateSub.text = subText
        binding.tvPeerName.text = peerName
        binding.tvPeerDesc.text = peerDesc

        val showProgress = state == UiConnState.CONNECTING || state == UiConnState.TRANSFERRING
        binding.pbConnecting.visibility = if (state == UiConnState.CONNECTING) View.VISIBLE else View.GONE
        binding.pbConnectLinear.visibility = if (showProgress) View.VISIBLE else View.GONE

        binding.btnConnectionAction.text = when {
            transportManager.isConnected -> getString(R.string.btn_disconnect)
            isPreparingTouch -> "取消碰一碰"
            else -> getString(R.string.btn_touch_send)
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                val sharedUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (sharedUri != null) {
                    enqueueOrSend(queryUriMeta(sharedUri))
                } else if (!sharedText.isNullOrBlank()) {
                    enqueueOrSend(PendingSendItem.Text(sharedText))
                } else {
                    // 兼容部分应用通过 ClipData 传递文件 Uri
                    val clipUri = intent.clipData?.getItemAt(0)?.uri
                    if (clipUri != null) {
                        enqueueOrSend(queryUriMeta(clipUri))
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (!uris.isNullOrEmpty()) {
                    uris.forEach { uri -> enqueueOrSend(queryUriMeta(uri)) }
                } else {
                    val clip = intent.clipData
                    if (clip != null) {
                        for (i in 0 until clip.itemCount) {
                            clip.getItemAt(i)?.uri?.let { enqueueOrSend(queryUriMeta(it)) }
                        }
                    }
                }
            }
        }
    }

    private fun queryUriMeta(uri: Uri): PendingSendItem.ContentUri {
        var name = "file_${System.currentTimeMillis()}"
        var size = 0L
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
            }
        }
        val mime = contentResolver.getType(uri) ?: "*/*"
        val isApk = name.endsWith(".apk", ignoreCase = true) ||
            mime.equals("application/vnd.android.package-archive", ignoreCase = true)
        return PendingSendItem.ContentUri(
            uri = uri,
            fileName = name,
            mimeType = mime,
            sizeBytes = size,
            isApk = isApk
        )
    }

    private fun openOrInstallReceivedItem(item: TransferItem) {
        val targetUri: Uri? = item.savedUri ?: item.savedFilePath?.let { path ->
            FileProvider.getUriForFile(this, "${packageName}.fileprovider", File(path))
        }
        if (targetUri == null) {
            Toast.makeText(this, "文件不存在或无法访问", Toast.LENGTH_SHORT).show()
            return
        }

        val mime = if (item.type == TransferType.APK) {
            "application/vnd.android.package-archive"
        } else {
            item.mimeType.ifBlank { "*/*" }
        }

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(targetUri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(viewIntent)
        } catch (_: Exception) {
            Toast.makeText(this, "没有找到可打开此类文件的应用", Toast.LENGTH_SHORT).show()
        }
    }

    private fun deleteTransferItem(item: TransferItem) {
        val hasLocalFile = item.direction == name.yxg.nfcshare.model.TransferDirection.INCOMING &&
            item.type != TransferType.TEXT &&
            (item.savedUri != null || item.savedFilePath != null)

        if (!hasLocalFile) {
            removeRecordFromList(item.id)
            return
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("删除文件")
            .setMessage("确定删除「${item.fileName}」及本地文件吗？")
            .setPositiveButton("删除") { _, _ ->
                var deleted = false
                try {
                    item.savedUri?.let { uri ->
                        deleted = contentResolver.delete(uri, null, null) > 0
                    }
                    if (!deleted && item.savedFilePath != null) {
                        deleted = File(item.savedFilePath).delete()
                    }
                } catch (_: Exception) {
                }
                removeRecordFromList(item.id)
                Toast.makeText(
                    this,
                    if (deleted) "已删除文件和记录" else "已移除记录",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun removeRecordFromList(id: String) {
        adapter.removeItem(id)
        if (adapter.itemCount == 0) {
            binding.cardTransferHistory.visibility = View.GONE
        } else {
            binding.tvTransferSummary.text = "共 ${adapter.itemCount} 条"
        }
    }

    override fun onConnected(peerName: String) {
        runOnUiThread {
            isPreparingTouch = false
            connectedPeerName = peerName
            nfcReader.stopReading()
            renderConnectionState(
                state = UiConnState.CONNECTED,
                subText = "|  ⚡ 直连已就绪 · 可双向互传",
                peerName = peerName,
                peerDesc = "选文件、应用或直接发文字即可秒传"
            )
            flushPendingQueue()
        }
    }

    override fun onDisconnected(reason: String?) {
        runOnUiThread {
            isPreparingTouch = false
            connectedPeerName = ""
            renderConnectionState(
                state = UiConnState.IDLE,
                subText = "|  ⚡ ${reason ?: "连接已断开"}",
                peerName = "等待碰一碰连接",
                peerDesc = "打开应用即可接收，或点击下方连接发送"
            )
        }
    }

    override fun onTransferUpdated(item: TransferItem) {
        runOnUiThread {
            binding.cardTransferHistory.visibility = View.VISIBLE
            adapter.upsertItem(item)
            binding.tvTransferSummary.text = "共 ${adapter.itemCount} 条"

            if (item.status == TransferStatus.TRANSFERRING && item.totalBytes > 0) {
                val now = System.currentTimeMillis()
                if (lastSpeedTime == 0L || item.transferredBytes < lastSpeedBytes) {
                    lastSpeedTime = now
                    lastSpeedBytes = item.transferredBytes
                    currentSpeedText = ""
                } else {
                    val dt = now - lastSpeedTime
                    if (dt >= 500) {
                        val bytesPerSec = ((item.transferredBytes - lastSpeedBytes) * 1000L) / dt
                        currentSpeedText = "${Formatter.formatFileSize(this, bytesPerSec)}/s · "
                        lastSpeedTime = now
                        lastSpeedBytes = item.transferredBytes
                    }
                }
                renderConnectionState(
                    state = UiConnState.TRANSFERRING,
                    subText = "|  ⚡ $currentSpeedText${item.progressPercent}%",
                    peerName = connectedPeerName.ifBlank { "高速传输中" },
                    peerDesc = item.fileName.ifBlank { "正在收发数据…" }
                )
            } else if (item.status == TransferStatus.DONE && transportManager.isConnected) {
                lastSpeedTime = 0L
                lastSpeedBytes = 0L
                renderConnectionState(
                    state = UiConnState.CONNECTED,
                    subText = "|  ⚡ 传输完成 · 保持直连中",
                    peerName = connectedPeerName.ifBlank { "已连接设备" },
                    peerDesc = "选文件、应用或直接发文字即可秒传"
                )
            }
        }
    }
}
