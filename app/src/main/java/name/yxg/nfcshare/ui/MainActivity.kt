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
import android.view.inputmethod.InputMethodManager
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
                .setTitle(R.string.perm_dialog_title)
                .setMessage(R.string.perm_dialog_msg)
                .setPositiveButton(R.string.perm_dialog_grant) { _, _ -> ensureStartupPermissions {} }
                .setNegativeButton(R.string.perm_dialog_later, null)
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
            subText = getString(R.string.sub_idle_ready),
            peerName = getString(R.string.peer_waiting),
            peerDesc = getString(R.string.peer_waiting_desc)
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
        val contentBaseBottom = binding.layoutMainContent.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            val topInset = maxOf(sysBars.top, cutout.top)
            val bottomInset = maxOf(sysBars.bottom, imeInsets.bottom)

            val spacerLp = binding.viewStatusBarSpacer.layoutParams
            if (spacerLp.height != topInset) {
                spacerLp.height = topInset
                binding.viewStatusBarSpacer.layoutParams = spacerLp
            }

            binding.layoutMainContent.setPadding(
                binding.layoutMainContent.paddingLeft,
                binding.layoutMainContent.paddingTop,
                binding.layoutMainContent.paddingRight,
                contentBaseBottom + bottomInset
            )

            if (imeInsets.bottom > 0 && binding.etMessage.hasFocus()) {
                binding.scrollMain.post {
                    binding.scrollMain.fullScroll(View.FOCUS_DOWN)
                }
            }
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
        // 关闭默认 ItemAnimator，彻底消除进度刷新时的闪烁
        binding.rvTransfers.itemAnimator = null
        binding.rvTransfers.adapter = adapter
    }

    private fun hideKeyboardAndScrollTop() {
        binding.etMessage.clearFocus()
        WindowInsetsControllerCompat(window, binding.etMessage).hide(WindowInsetsCompat.Type.ime())
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etMessage.windowToken, 0)
        binding.scrollMain.postDelayed({
            binding.scrollMain.smoothScrollTo(0, 0)
        }, 120)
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
                Toast.makeText(this, getString(R.string.toast_connected_keep, connectedPeerName), Toast.LENGTH_SHORT).show()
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
            hideKeyboardAndScrollTop()
            enqueueOrSend(PendingSendItem.Text(text))
        }

        binding.btnPasteSend.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
            if (clipText.isNullOrEmpty()) {
                Toast.makeText(this, R.string.toast_clipboard_empty, Toast.LENGTH_SHORT).show()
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
            subText = getString(R.string.sub_connecting_channel),
            peerName = payload.deviceName,
            peerDesc = getString(R.string.peer_connecting_p2p)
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
                            subText = getString(R.string.sub_error_prefix, err),
                            peerName = getString(R.string.peer_waiting),
                            peerDesc = getString(R.string.peer_retry_tap)
                        )
                        Toast.makeText(this@MainActivity, err, Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onError = { err ->
                runOnUiThread {
                    renderConnectionState(
                        state = UiConnState.IDLE,
                        subText = getString(R.string.sub_error_prefix, err),
                        peerName = getString(R.string.peer_waiting),
                        peerDesc = getString(R.string.peer_check_perm)
                    )
                    Toast.makeText(this@MainActivity, err, Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    private fun startTouchConnectFlow() {
        if (!nfcReader.isNfcSupported()) {
            Toast.makeText(this, R.string.toast_nfc_unsupported, Toast.LENGTH_SHORT).show()
            return
        }
        if (!nfcReader.isNfcEnabled()) {
            Toast.makeText(this, R.string.toast_nfc_disabled, Toast.LENGTH_SHORT).show()
            startActivity(Intent(Settings.ACTION_NFC_SETTINGS))
            return
        }

        isPreparingTouch = true
        renderConnectionState(
            state = UiConnState.CONNECTING,
            subText = getString(R.string.sub_connecting_hotspot),
            peerName = getString(R.string.peer_preparing),
            peerDesc = getString(R.string.peer_preparing_desc)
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
                        subText = getString(R.string.sub_connecting_tap),
                        peerName = getString(R.string.peer_tap_now),
                        peerDesc = getString(R.string.peer_tap_now_desc)
                    )
                    nfcReader.startReading(
                        payloadProvider = { currentHandshakePayload },
                        onSuccess = { peerName ->
                            runOnUiThread {
                                isPreparingTouch = false
                                renderConnectionState(
                                    state = UiConnState.CONNECTING,
                                    subText = getString(R.string.sub_connecting_channel),
                                    peerName = peerName,
                                    peerDesc = getString(R.string.peer_tapped_desc)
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
                        subText = getString(R.string.sub_error_prefix, err),
                        peerName = getString(R.string.peer_waiting),
                        peerDesc = getString(R.string.peer_retry_btn)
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
            subText = getString(R.string.sub_idle_ready),
            peerName = getString(R.string.peer_waiting),
            peerDesc = getString(R.string.peer_waiting_desc)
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
            subText = getString(R.string.sub_disconnected),
            peerName = getString(R.string.peer_waiting),
            peerDesc = getString(R.string.peer_waiting_desc)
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
        binding.tvPendingCount.text = getString(R.string.pending_count, pendingQueue.size)
        binding.layoutPendingList.removeAllViews()

        val inflater = LayoutInflater.from(this)
        pendingQueue.forEachIndexed { index, pending ->
            val itemBinding = ItemPendingSendBinding.inflate(inflater, binding.layoutPendingList, false)
            when (pending) {
                is PendingSendItem.Text -> {
                    itemBinding.tvPendingTitle.text = pending.content
                    itemBinding.tvPendingSub.text = getString(R.string.pending_text_sub, pending.content.length)
                }
                is PendingSendItem.ContentUri -> {
                    itemBinding.tvPendingTitle.text = pending.fileName
                    val sizeStr = Formatter.formatFileSize(this, pending.sizeBytes)
                    val kind = getString(if (pending.isApk) R.string.pending_apk_label else R.string.pending_file_label)
                    itemBinding.tvPendingSub.text = "$sizeStr · $kind"
                }
                is PendingSendItem.LocalApk -> {
                    itemBinding.tvPendingTitle.text = pending.displayFileName
                    val sizeStr = Formatter.formatFileSize(this, pending.sizeBytes)
                    itemBinding.tvPendingSub.text = "$sizeStr · ${getString(R.string.pending_local_apk_label)}"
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
            UiConnState.IDLE -> getString(R.string.state_idle)
            UiConnState.CONNECTING -> getString(R.string.state_connecting)
            UiConnState.CONNECTED -> getString(R.string.state_connected)
            UiConnState.TRANSFERRING -> getString(R.string.state_transferring)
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

        applyConnectionButtonStyle(state)
    }

    /**
     * 为“碰一碰连接 / 取消碰一碰 / 断开连接”提供鲜明的颜色与图标区分
     */
    private fun applyConnectionButtonStyle(state: UiConnState) {
        val btn = binding.btnConnectionAction
        when {
            transportManager.isConnected || state == UiConnState.CONNECTED || state == UiConnState.TRANSFERRING -> {
                // 已连接 / 传输中：浅红底 + 红字，明确表示“已连上，点此断开”
                btn.text = getString(R.string.btn_disconnect)
                btn.backgroundTintList = ColorStateList.valueOf(0xFFFEF2F2.toInt())
                btn.strokeColor = ColorStateList.valueOf(0xFFFCA5A5.toInt())
                btn.strokeWidth = (1.2f * resources.displayMetrics.density).toInt()
                btn.setTextColor(0xFFDC2626.toInt())
                btn.setIconResource(R.drawable.ic_close_small)
                btn.iconTint = ColorStateList.valueOf(0xFFDC2626.toInt())
            }
            isPreparingTouch || state == UiConnState.CONNECTING -> {
                // 准备碰一碰 / 连接中：浅橙底 + 橙字，明确表示“等待碰触中，点此取消”
                btn.text = getString(R.string.btn_cancel_touch)
                btn.backgroundTintList = ColorStateList.valueOf(0xFFFFF7ED.toInt())
                btn.strokeColor = ColorStateList.valueOf(0xFFFCD34D.toInt())
                btn.strokeWidth = (1.2f * resources.displayMetrics.density).toInt()
                btn.setTextColor(0xFFD97706.toInt())
                btn.setIconResource(R.drawable.ic_close_small)
                btn.iconTint = ColorStateList.valueOf(0xFFD97706.toInt())
            }
            else -> {
                // 待机状态：实心主题蓝 + 白字，突出主引导动作“碰一碰连接”
                btn.text = getString(R.string.btn_touch_send)
                val primaryColor = ContextCompat.getColor(this, R.color.primary)
                btn.backgroundTintList = ColorStateList.valueOf(primaryColor)
                btn.strokeColor = ColorStateList.valueOf(primaryColor)
                btn.strokeWidth = 0
                btn.setTextColor(0xFFFFFFFF.toInt())
                btn.setIconResource(R.drawable.ic_nfc_waves)
                btn.iconTint = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            }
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
            Toast.makeText(this, R.string.toast_file_missing, Toast.LENGTH_SHORT).show()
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
            Toast.makeText(this, R.string.toast_no_viewer, Toast.LENGTH_SHORT).show()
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
            .setTitle(R.string.delete_dialog_title)
            .setMessage(getString(R.string.delete_dialog_msg, item.fileName))
            .setPositiveButton(R.string.btn_delete) { _, _ ->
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
                    if (deleted) R.string.toast_deleted_both else R.string.toast_deleted_record,
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton(R.string.btn_cancel_touch, null)
            .show()
    }

    private fun removeRecordFromList(id: String) {
        adapter.removeItem(id)
        if (adapter.itemCount == 0) {
            binding.cardTransferHistory.visibility = View.GONE
        } else {
            binding.tvTransferSummary.text = getString(R.string.history_summary, adapter.itemCount)
        }
    }

    override fun onConnected(peerName: String) {
        runOnUiThread {
            isPreparingTouch = false
            connectedPeerName = peerName
            nfcReader.stopReading()
            renderConnectionState(
                state = UiConnState.CONNECTED,
                subText = getString(R.string.sub_connected_ready),
                peerName = peerName,
                peerDesc = getString(R.string.peer_connected_desc)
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
                subText = reason?.let { getString(R.string.sub_error_prefix, it) } ?: getString(R.string.sub_disconnected),
                peerName = getString(R.string.peer_waiting),
                peerDesc = getString(R.string.peer_waiting_desc)
            )
        }
    }

    override fun onTransferUpdated(item: TransferItem) {
        runOnUiThread {
            binding.cardTransferHistory.visibility = View.VISIBLE
            adapter.upsertItem(item)
            binding.tvTransferSummary.text = getString(R.string.history_summary, adapter.itemCount)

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
                    peerName = connectedPeerName.ifBlank { getString(R.string.peer_transferring) },
                    peerDesc = item.fileName.ifBlank { getString(R.string.peer_transferring_desc) }
                )
            } else if (item.status == TransferStatus.DONE && transportManager.isConnected) {
                lastSpeedTime = 0L
                lastSpeedBytes = 0L
                renderConnectionState(
                    state = UiConnState.CONNECTED,
                    subText = getString(R.string.sub_connected_done),
                    peerName = connectedPeerName.ifBlank { getString(R.string.state_connected) },
                    peerDesc = getString(R.string.peer_connected_desc)
                )
            }
        }
    }
}
