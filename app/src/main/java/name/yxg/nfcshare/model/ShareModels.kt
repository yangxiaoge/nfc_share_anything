package name.yxg.nfcshare.model

import android.net.Uri
import java.util.UUID

/**
 * NFC 碰一碰握手凭证
 */
data class HandshakePayload(
    val ssid: String,
    val passphrase: String,
    val hostIp: String,
    val port: Int,
    val token: String,
    val deviceName: String
)

enum class TransferDirection {
    OUTGOING,
    INCOMING
}

enum class TransferType {
    TEXT,
    FILE,
    APK
}

enum class TransferStatus {
    PENDING,
    TRANSFERRING,
    DONE,
    FAILED
}

/**
 * 界面展示的单条收发记录
 */
data class TransferItem(
    val id: String = UUID.randomUUID().toString(),
    val direction: TransferDirection,
    val type: TransferType,
    val textContent: String = "",
    val fileName: String = "",
    val mimeType: String = "*/*",
    val totalBytes: Long = 0L,
    val transferredBytes: Long = 0L,
    val status: TransferStatus = TransferStatus.PENDING,
    val savedUri: Uri? = null,
    val savedFilePath: String? = null,
    val errorMsg: String? = null,
    val timestamp: Long = System.currentTimeMillis()
) {
    val progressPercent: Int
        get() = if (totalBytes <= 0L) 0 else ((transferredBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
}

/**
 * 待发送内容封装（支持文字、SAF Uri 或本地文件路径）
 */
sealed class PendingSendItem {
    data class Text(val content: String) : PendingSendItem()
    data class ContentUri(
        val uri: Uri,
        val fileName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val isApk: Boolean
    ) : PendingSendItem()

    data class LocalApk(
        val filePath: String,
        val displayFileName: String,
        val sizeBytes: Long
    ) : PendingSendItem()
}
