package name.yxg.nfcshare.nfc

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import name.yxg.nfcshare.model.HandshakePayload

/**
 * 发送方读卡器控制器：在需要碰一碰连接时临时启用 ReaderMode，把 P2P 凭证写给接收方 HCE
 */
class NfcReaderController(private val activity: Activity) {

    private var nfcAdapter: NfcAdapter? = NfcAdapter.getDefaultAdapter(activity)
    private var isReading = false
    private var handshakeCompletedInSession = false
    private val mainHandler = Handler(Looper.getMainLooper())

    fun isNfcSupported(): Boolean = nfcAdapter != null

    fun isNfcEnabled(): Boolean = nfcAdapter?.isEnabled == true

    /**
     * 前台静默接管所有 NFC 分发事件，避免碰触后弹出系统「选择操作」弹窗
     */
    fun enableForegroundDispatch() {
        val adapter = nfcAdapter ?: return
        if (!adapter.isEnabled) return
        try {
            val intent = Intent(activity, activity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val pendingIntent = PendingIntent.getActivity(activity, 0, intent, flags)
            adapter.enableForegroundDispatch(activity, pendingIntent, null, null)
        } catch (_: Exception) {
        }
    }

    fun disableForegroundDispatch() {
        try {
            nfcAdapter?.disableForegroundDispatch(activity)
        } catch (_: Exception) {
        }
    }

    /**
     * 开启读卡器模式，等待碰触对方手机
     */
    fun startReading(
        payloadProvider: () -> HandshakePayload?,
        onSuccess: (peerDeviceName: String) -> Unit,
        onError: (String) -> Unit
    ) {
        val adapter = nfcAdapter ?: run {
            onError("当前设备不支持 NFC")
            return
        }
        if (!adapter.isEnabled) {
            onError("请先在系统设置中开启 NFC")
            return
        }
        if (isReading) return
        handshakeCompletedInSession = false

        val flags = NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK

        val extras = Bundle().apply {
            putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250)
        }

        adapter.enableReaderMode(activity, { tag: Tag ->
            handleTag(tag, payloadProvider, onSuccess, onError)
        }, flags, extras)
        isReading = true
    }

    fun stopReading() {
        if (!isReading) return
        try {
            nfcAdapter?.disableReaderMode(activity)
        } catch (_: Exception) {
        } finally {
            isReading = false
        }
    }

    private fun handleTag(
        tag: Tag,
        payloadProvider: () -> HandshakePayload?,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (handshakeCompletedInSession) return
        val isoDep = IsoDep.get(tag) ?: run {
            onError("对方未处于接收待机状态，请确保对方已亮屏解锁")
            return
        }
        val payload = payloadProvider() ?: run {
            onError("P2P 热点尚未就绪，请稍等 1 秒再碰")
            return
        }

        try {
            isoDep.connect()
            isoDep.timeout = 3000

            val selectResp = isoDep.transceive(NfcProtocol.buildSelectAidApdu())
            if (!isSuccessResponse(selectResp)) {
                onError("对方未安装或未启用「碰一碰传一切」HCE 服务")
                return
            }

            val handshakeResp = isoDep.transceive(NfcProtocol.buildHandshakeApdu(payload))
            if (!isSuccessResponse(handshakeResp)) {
                onError("握手数据发送失败，请重新碰一下")
                return
            }

            val peerName = if (handshakeResp.size > 2) {
                String(handshakeResp.copyOfRange(0, handshakeResp.size - 2), Charsets.UTF_8)
            } else {
                "对方设备"
            }

            handshakeCompletedInSession = true
            // 延迟关闭 ReaderMode，等用户把两台手机拿开，避免立刻切回系统轮询触发「选择操作」弹窗
            mainHandler.postDelayed({ stopReading() }, 1200)
            onSuccess(peerName)
        } catch (e: Exception) {
            onError("NFC 通信中断：${e.message ?: "请贴紧手机背部重试"}")
        } finally {
            try {
                isoDep.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun isSuccessResponse(resp: ByteArray): Boolean {
        if (resp.size < 2) return false
        return resp[resp.size - 2] == NfcProtocol.SW_OK[0] &&
            resp[resp.size - 1] == NfcProtocol.SW_OK[1]
    }
}
