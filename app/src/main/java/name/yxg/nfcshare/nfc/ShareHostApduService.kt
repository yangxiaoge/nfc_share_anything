package name.yxg.nfcshare.nfc

import android.nfc.cardemulation.HostApduService
import android.os.Build
import android.os.Bundle

/**
 * 默认待机态 HCE 模拟卡服务：接收发送方碰一碰写过来的 P2P 握手信息
 */
class ShareHostApduService : HostApduService() {

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        if (commandApdu == null) return NfcProtocol.SW_ERROR

        if (NfcProtocol.isSelectAidApdu(commandApdu)) {
            val reply = Build.MODEL.toByteArray(Charsets.UTF_8)
            return reply + NfcProtocol.SW_OK
        }

        val data = NfcProtocol.extractHandshakeData(commandApdu)
        if (data != null) {
            val payload = NfcProtocol.decodePayload(data)
            if (payload != null) {
                NfcHandshakeBus.emitHandshake(payload)
                val ack = Build.MODEL.toByteArray(Charsets.UTF_8)
                return ack + NfcProtocol.SW_OK
            }
        }

        return NfcProtocol.SW_ERROR
    }

    override fun onDeactivated(reason: Int) {
        // 碰触结束离开读卡器，无需额外清理
    }
}
