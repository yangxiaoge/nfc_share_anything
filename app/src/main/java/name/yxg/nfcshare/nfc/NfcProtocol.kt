package name.yxg.nfcshare.nfc

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import name.yxg.nfcshare.model.HandshakePayload
import org.json.JSONObject

/**
 * NFC HCE 与读卡器之间的 APDU 握手协议定义
 */
object NfcProtocol {

    // 自定义 AID: "F0NFCSHARE"
    const val AID_HEX = "F04E46435348415245"

    val SELECT_APDU_HEADER = byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00)
    const val CLA_CUSTOM: Byte = 0x80.toByte()
    const val INS_HANDSHAKE: Byte = 0x10

    val SW_OK = byteArrayOf(0x90.toByte(), 0x00)
    val SW_ERROR = byteArrayOf(0x6F.toByte(), 0x00)

    fun hexToBytes(hex: String): ByteArray {
        val len = hex.length
        val result = ByteArray(len / 2)
        var i = 0
        while (i < len) {
            result[i / 2] = ((Character.digit(hex[i], 16) shl 4) + Character.digit(hex[i + 1], 16)).toByte()
            i += 2
        }
        return result
    }

    fun buildSelectAidApdu(): ByteArray {
        val aidBytes = hexToBytes(AID_HEX)
        return SELECT_APDU_HEADER + byteArrayOf(aidBytes.size.toByte()) + aidBytes
    }

    /**
     * 构造携带 JSON 握手数据的自定义 APDU（支持扩展长度 Lc，适配 200+ 字节 JSON）
     */
    fun buildHandshakeApdu(payload: HandshakePayload): ByteArray {
        val data = encodePayload(payload)
        return if (data.size <= 255) {
            byteArrayOf(CLA_CUSTOM, INS_HANDSHAKE, 0x00, 0x00, data.size.toByte()) + data
        } else {
            val lenHi = ((data.size shr 8) and 0xFF).toByte()
            val lenLo = (data.size and 0xFF).toByte()
            byteArrayOf(CLA_CUSTOM, INS_HANDSHAKE, 0x00, 0x00, 0x00, lenHi, lenLo) + data
        }
    }

    fun isSelectAidApdu(apdu: ByteArray): Boolean {
        if (apdu.size < 6) return false
        for (i in 0..3) {
            if (apdu[i] != SELECT_APDU_HEADER[i]) return false
        }
        val lc = apdu[4].toInt() and 0xFF
        if (apdu.size < 5 + lc) return false
        val aid = apdu.copyOfRange(5, 5 + lc)
        return aid.contentEquals(hexToBytes(AID_HEX))
    }

    /**
     * 解析自定义握手 APDU 的载荷部分
     */
    fun extractHandshakeData(apdu: ByteArray): ByteArray? {
        if (apdu.size < 5) return null
        if (apdu[0] != CLA_CUSTOM || apdu[1] != INS_HANDSHAKE) return null
        val lcByte = apdu[4].toInt() and 0xFF
        return if (lcByte != 0) {
            if (apdu.size < 5 + lcByte) return null
            apdu.copyOfRange(5, 5 + lcByte)
        } else {
            if (apdu.size < 7) return null
            val extLen = ((apdu[5].toInt() and 0xFF) shl 8) or (apdu[6].toInt() and 0xFF)
            if (apdu.size < 7 + extLen) return null
            apdu.copyOfRange(7, 7 + extLen)
        }
    }

    fun encodePayload(payload: HandshakePayload): ByteArray {
        val json = JSONObject().apply {
            put("ssid", payload.ssid)
            put("pwd", payload.passphrase)
            put("ip", payload.hostIp)
            put("port", payload.port)
            put("token", payload.token)
            put("dev", payload.deviceName)
        }
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    fun decodePayload(bytes: ByteArray): HandshakePayload? {
        return try {
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            HandshakePayload(
                ssid = json.getString("ssid"),
                passphrase = json.getString("pwd"),
                hostIp = json.getString("ip"),
                port = json.getInt("port"),
                token = json.getString("token"),
                deviceName = json.optString("dev", "对方设备")
            )
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * HCE 接收到握手数据后向应用层广播的事件总线
 */
object NfcHandshakeBus {
    private val _incomingHandshakes = MutableSharedFlow<HandshakePayload>(extraBufferCapacity = 4)
    val incomingHandshakes = _incomingHandshakes.asSharedFlow()

    fun emitHandshake(payload: HandshakePayload) {
        _incomingHandshakes.tryEmit(payload)
    }
}
