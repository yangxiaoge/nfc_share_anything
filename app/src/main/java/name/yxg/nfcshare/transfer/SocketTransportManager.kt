package name.yxg.nfcshare.transfer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import name.yxg.nfcshare.model.PendingSendItem
import name.yxg.nfcshare.model.TransferDirection
import name.yxg.nfcshare.model.TransferItem
import name.yxg.nfcshare.model.TransferStatus
import name.yxg.nfcshare.model.TransferType
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 基于 Socket 的双工高速传输管理器：支持单通道偏移量协商断点续传 + 1MB 缓冲
 */
class SocketTransportManager(
    private val context: Context,
    private val listener: Listener
) {

    interface Listener {
        fun onConnected(peerName: String)
        fun onDisconnected(reason: String?)
        fun onTransferUpdated(item: TransferItem)
    }

    private companion object {
        const val FRAME_AUTH: Byte = 1
        const val FRAME_AUTH_ACK: Byte = 2
        const val FRAME_TEXT: Byte = 3
        const val FRAME_FILE_REQ: Byte = 4
        const val FRAME_FILE_ACK: Byte = 5
        const val FRAME_FILE_DATA: Byte = 6
        const val IO_BUF_SIZE = 512 * 1024
        const val FILE_BUF_SIZE = 1024 * 1024
        const val SOCKET_BUF_SIZE = 1024 * 1024
    }

    private data class IncomingMeta(
        val id: String,
        val partFile: File,
        val fileName: String,
        val mimeType: String,
        val totalBytes: Long,
        val isApk: Boolean
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private val pendingResumeAcks = ConcurrentHashMap<String, CompletableDeferred<Long>>()
    private val incomingMetas = ConcurrentHashMap<String, IncomingMeta>()

    private var serverSocket: ServerSocket? = null
    private var activeSocket: Socket? = null
    private var dataOut: DataOutputStream? = null
    private var acceptJob: Job? = null
    private var readJob: Job? = null
    private var expectedToken: String = ""

    private val resumeDir: File by lazy {
        File(context.cacheDir, "nfc_resume").apply { if (!exists()) mkdirs() }
    }

    val isConnected: Boolean
        get() = activeSocket?.isConnected == true && activeSocket?.isClosed == false

    /**
     * 启动服务端监听，返回分配到的端口号和校验 Token
     */
    fun startServer(localDeviceName: String): Pair<Int, String> {
        closeConnectionOnly()
        serverSocket?.close()

        val server = ServerSocket(0)
        serverSocket = server
        expectedToken = UUID.randomUUID().toString().take(8)
        val port = server.localPort

        acceptJob = scope.launch {
            try {
                val client = server.accept()
                client.tcpNoDelay = true
                client.sendBufferSize = SOCKET_BUF_SIZE
                client.receiveBufferSize = SOCKET_BUF_SIZE
                handleAcceptedClient(client, localDeviceName)
            } catch (_: Exception) {
                // ServerSocket 关闭时正常退出
            }
        }
        return port to expectedToken
    }

    /**
     * 作为客户端连接到对方的 ServerSocket
     */
    fun connectToServer(
        hostIp: String,
        port: Int,
        token: String,
        localDeviceName: String,
        onError: (String) -> Unit
    ) {
        scope.launch {
            try {
                closeConnectionOnly()
                val socket = Socket()
                socket.sendBufferSize = SOCKET_BUF_SIZE
                socket.receiveBufferSize = SOCKET_BUF_SIZE
                socket.connect(InetSocketAddress(hostIp, port), 8000)
                socket.tcpNoDelay = true

                val input = DataInputStream(BufferedInputStream(socket.getInputStream(), IO_BUF_SIZE))
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), IO_BUF_SIZE))

                output.writeByte(FRAME_AUTH.toInt())
                output.writeUTF(token)
                output.writeUTF(localDeviceName)
                output.flush()

                val ackType = input.readByte()
                if (ackType != FRAME_AUTH_ACK) {
                    socket.close()
                    onError("握手 Token 校验失败")
                    return@launch
                }
                val peerName = input.readUTF()

                activeSocket = socket
                dataOut = output
                listener.onConnected(peerName)
                startReadLoop(input)
            } catch (e: Exception) {
                onError("Socket 连接失败：${e.message ?: "网络不可达"}")
            }
        }
    }

    private suspend fun handleAcceptedClient(client: Socket, localDeviceName: String) {
        try {
            val input = DataInputStream(BufferedInputStream(client.getInputStream(), IO_BUF_SIZE))
            val output = DataOutputStream(BufferedOutputStream(client.getOutputStream(), IO_BUF_SIZE))

            val type = input.readByte()
            if (type != FRAME_AUTH) {
                client.close()
                return
            }
            val token = input.readUTF()
            val peerName = input.readUTF()
            if (token != expectedToken) {
                client.close()
                return
            }

            output.writeByte(FRAME_AUTH_ACK.toInt())
            output.writeUTF(localDeviceName)
            output.flush()

            activeSocket = client
            dataOut = output
            listener.onConnected(peerName)
            startReadLoop(input)
        } catch (e: Exception) {
            listener.onDisconnected(e.message)
        }
    }

    /**
     * 发送待发队列中的项目（文字、文件 Uri 或本地 APK）
     */
    fun sendItem(pending: PendingSendItem) {
        val out = dataOut ?: return
        scope.launch {
            when (pending) {
                is PendingSendItem.Text -> sendTextInternal(out, pending.content)
                is PendingSendItem.ContentUri -> sendUriInternal(out, pending)
                is PendingSendItem.LocalApk -> sendLocalApkInternal(out, pending)
            }
        }
    }

    private suspend fun sendTextInternal(out: DataOutputStream, text: String) {
        val item = TransferItem(
            direction = TransferDirection.OUTGOING,
            type = TransferType.TEXT,
            textContent = text,
            status = TransferStatus.TRANSFERRING
        )
        listener.onTransferUpdated(item)
        try {
            writeMutex.withLock {
                out.writeByte(FRAME_TEXT.toInt())
                out.writeUTF(item.id)
                out.writeUTF(text)
                out.flush()
            }
            listener.onTransferUpdated(item.copy(status = TransferStatus.DONE))
        } catch (e: Exception) {
            listener.onTransferUpdated(item.copy(status = TransferStatus.FAILED, errorMsg = e.message))
        }
    }

    private suspend fun sendUriInternal(out: DataOutputStream, pending: PendingSendItem.ContentUri) {
        val type = if (pending.isApk) TransferType.APK else TransferType.FILE
        val exactSize = resolveExactUriSize(pending.uri, pending.sizeBytes)
        var item = TransferItem(
            direction = TransferDirection.OUTGOING,
            type = type,
            fileName = pending.fileName,
            mimeType = pending.mimeType,
            totalBytes = exactSize,
            status = TransferStatus.TRANSFERRING
        )
        listener.onTransferUpdated(item)

        try {
            val offset = negotiateResumeOffset(out, item)
            val stream = context.contentResolver.openInputStream(pending.uri)
                ?: throw IllegalStateException("无法读取文件流")

            BufferedInputStream(stream, FILE_BUF_SIZE).use { input ->
                skipInputBytes(input, offset)
                streamFileFromOffset(out, item, input, offset) { updated ->
                    item = updated
                    listener.onTransferUpdated(updated)
                }
            }
        } catch (e: Exception) {
            listener.onTransferUpdated(item.copy(status = TransferStatus.FAILED, errorMsg = e.message))
        }
    }

    private suspend fun sendLocalApkInternal(out: DataOutputStream, pending: PendingSendItem.LocalApk) {
        var item = TransferItem(
            direction = TransferDirection.OUTGOING,
            type = TransferType.APK,
            fileName = pending.displayFileName,
            mimeType = "application/vnd.android.package-archive",
            totalBytes = pending.sizeBytes,
            status = TransferStatus.TRANSFERRING
        )
        listener.onTransferUpdated(item)

        try {
            val offset = negotiateResumeOffset(out, item)
            FileInputStream(File(pending.filePath)).use { rawStream ->
                if (offset > 0L) {
                    rawStream.channel.position(offset)
                }
                BufferedInputStream(rawStream, FILE_BUF_SIZE).use { input ->
                    streamFileFromOffset(out, item, input, offset) { updated ->
                        item = updated
                        listener.onTransferUpdated(updated)
                    }
                }
            }
        } catch (e: Exception) {
            listener.onTransferUpdated(item.copy(status = TransferStatus.FAILED, errorMsg = e.message))
        }
    }

    /**
     * 向接收端询问该文件的已接收断点偏移量
     */
    private suspend fun negotiateResumeOffset(out: DataOutputStream, item: TransferItem): Long {
        val ackDeferred = CompletableDeferred<Long>()
        pendingResumeAcks[item.id] = ackDeferred
        val fileKey = buildFileKey(item.fileName, item.totalBytes)

        try {
            writeMutex.withLock {
                out.writeByte(FRAME_FILE_REQ.toInt())
                out.writeUTF(item.id)
                out.writeUTF(fileKey)
                out.writeUTF(item.fileName)
                out.writeUTF(item.mimeType)
                out.writeLong(item.totalBytes)
                out.writeBoolean(item.type == TransferType.APK)
                out.flush()
            }
            return withTimeout(10_000L) { ackDeferred.await() }
        } finally {
            pendingResumeAcks.remove(item.id)
        }
    }

    private fun skipInputBytes(input: InputStream, offset: Long) {
        var remaining = offset
        val discard = ByteArray(64 * 1024)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = input.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
                if (read <= 0) break
                remaining -= read
            }
        }
    }

    private fun resolveExactUriSize(uri: Uri, fallbackSize: Long): Long {
        if (fallbackSize > 0L) return fallbackSize
        return try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length > 0L) afd.length else fallbackSize
            } ?: fallbackSize
        } catch (_: Exception) {
            fallbackSize
        }
    }

    /**
     * 从断点偏移量开始连续流式写入剩余字节
     */
    private suspend fun streamFileFromOffset(
        out: DataOutputStream,
        initialItem: TransferItem,
        input: InputStream,
        offset: Long,
        onProgress: (TransferItem) -> Unit
    ) {
        val buffer = ByteArray(IO_BUF_SIZE)
        var sent = offset
        val remainingTotal = (initialItem.totalBytes - offset).coerceAtLeast(0L)
        var lastNotifyTime = 0L

        if (offset > 0L) {
            onProgress(initialItem.copy(transferredBytes = offset))
        }

        writeMutex.withLock {
            out.writeByte(FRAME_FILE_DATA.toInt())
            out.writeUTF(initialItem.id)
            out.writeLong(offset)
            out.writeLong(remainingTotal)

            var remaining = remainingTotal
            while (remaining > 0L) {
                val maxRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, maxRead)
                if (read <= 0) break
                out.write(buffer, 0, read)
                sent += read
                remaining -= read

                val now = System.currentTimeMillis()
                if (now - lastNotifyTime >= 150 || sent >= initialItem.totalBytes) {
                    lastNotifyTime = now
                    onProgress(initialItem.copy(transferredBytes = sent))
                }
            }
            out.flush()
        }

        onProgress(initialItem.copy(transferredBytes = sent, status = TransferStatus.DONE))
    }

    private fun startReadLoop(input: DataInputStream) {
        readJob = scope.launch {
            val buffer = ByteArray(IO_BUF_SIZE)
            var activeIncomingItem: TransferItem? = null
            var activeIncomingOut: OutputStream? = null
            try {
                while (isActive) {
                    val frameType = input.readByte()
                    when (frameType) {
                        FRAME_TEXT -> {
                            val id = input.readUTF()
                            val text = input.readUTF()
                            listener.onTransferUpdated(
                                TransferItem(
                                    id = id,
                                    direction = TransferDirection.INCOMING,
                                    type = TransferType.TEXT,
                                    textContent = text,
                                    status = TransferStatus.DONE
                                )
                            )
                        }

                        FRAME_FILE_REQ -> {
                            val id = input.readUTF()
                            val fileKey = input.readUTF()
                            val fileName = input.readUTF()
                            val mimeType = input.readUTF()
                            val totalBytes = input.readLong()
                            val isApk = input.readBoolean()

                            val partFile = File(resumeDir, "$fileKey.part")
                            val offset = if (partFile.exists() && partFile.length() in 1L until totalBytes) {
                                partFile.length()
                            } else {
                                if (partFile.exists()) partFile.delete()
                                0L
                            }

                            incomingMetas[id] = IncomingMeta(
                                id = id,
                                partFile = partFile,
                                fileName = fileName,
                                mimeType = mimeType,
                                totalBytes = totalBytes,
                                isApk = isApk
                            )

                            scope.launch {
                                val out = dataOut ?: return@launch
                                writeMutex.withLock {
                                    out.writeByte(FRAME_FILE_ACK.toInt())
                                    out.writeUTF(id)
                                    out.writeLong(offset)
                                    out.flush()
                                }
                            }
                        }

                        FRAME_FILE_ACK -> {
                            val id = input.readUTF()
                            val offset = input.readLong()
                            pendingResumeAcks[id]?.complete(offset)
                        }

                        FRAME_FILE_DATA -> {
                            val id = input.readUTF()
                            val offset = input.readLong()
                            val remaining = input.readLong()
                            val meta = incomingMetas.remove(id)
                                ?: throw IllegalStateException("未找到文件元数据")

                            val append = offset > 0L && meta.partFile.exists() && meta.partFile.length() == offset
                            val bufferedOut = BufferedOutputStream(
                                FileOutputStream(meta.partFile, append),
                                FILE_BUF_SIZE
                            )

                            var item = TransferItem(
                                id = id,
                                direction = TransferDirection.INCOMING,
                                type = if (meta.isApk) TransferType.APK else TransferType.FILE,
                                fileName = meta.fileName,
                                mimeType = meta.mimeType,
                                totalBytes = meta.totalBytes,
                                transferredBytes = offset,
                                status = TransferStatus.TRANSFERRING
                            )
                            activeIncomingItem = item
                            activeIncomingOut = bufferedOut
                            listener.onTransferUpdated(item)

                            var received = offset
                            var left = remaining
                            var lastNotifyTime = 0L
                            while (left > 0L) {
                                val toRead = minOf(buffer.size.toLong(), left).toInt()
                                val read = input.read(buffer, 0, toRead)
                                if (read < 0) throw EOFException("对端提前关闭连接")
                                bufferedOut.write(buffer, 0, read)
                                received += read
                                left -= read

                                val now = System.currentTimeMillis()
                                if (now - lastNotifyTime >= 150 || received >= meta.totalBytes) {
                                    lastNotifyTime = now
                                    item = item.copy(transferredBytes = received)
                                    activeIncomingItem = item
                                    listener.onTransferUpdated(item)
                                }
                            }

                            bufferedOut.flush()
                            bufferedOut.close()
                            activeIncomingOut = null
                            activeIncomingItem = null

                            val saved = movePartToPublicDownload(meta.partFile, meta.fileName, meta.mimeType)
                            listener.onTransferUpdated(
                                item.copy(
                                    transferredBytes = received,
                                    status = TransferStatus.DONE,
                                    savedUri = saved.first,
                                    savedFilePath = saved.second
                                )
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                try {
                    activeIncomingOut?.flush()
                    activeIncomingOut?.close()
                } catch (_: Exception) {
                }
                pendingResumeAcks.values.forEach { it.cancel() }
                pendingResumeAcks.clear()
                activeIncomingItem?.let {
                    listener.onTransferUpdated(
                        it.copy(status = TransferStatus.FAILED, errorMsg = e.message)
                    )
                }
                closeConnectionOnly()
                listener.onDisconnected("连接已断开")
            }
        }
    }

    private fun buildFileKey(fileName: String, totalBytes: Long): String {
        val raw = "${fileName}_$totalBytes"
        val digest = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun movePartToPublicDownload(
        partFile: File,
        fileName: String,
        mimeType: String
    ): Pair<Uri?, String?> {
        val safeName = fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/NfcShare")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { rawOut ->
                    BufferedOutputStream(rawOut, FILE_BUF_SIZE).use { out ->
                        BufferedInputStream(FileInputStream(partFile), FILE_BUF_SIZE).use { input ->
                            input.copyTo(out, IO_BUF_SIZE)
                        }
                    }
                }
                val doneValues = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                try {
                    context.contentResolver.update(uri, doneValues, null, null)
                } catch (_: Exception) {
                }
                partFile.delete()
                return uri to null
            }
        }

        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "NfcShare")
        if (!dir.exists()) dir.mkdirs()
        var targetFile = File(dir, safeName)
        if (targetFile.exists()) {
            targetFile = File(dir, "${System.currentTimeMillis()}_$safeName")
        }
        if (!partFile.renameTo(targetFile)) {
            partFile.copyTo(targetFile, overwrite = true)
            partFile.delete()
        }
        return null to targetFile.absolutePath
    }

    fun closeConnectionOnly() {
        readJob?.cancel()
        readJob = null
        pendingResumeAcks.values.forEach { it.cancel() }
        pendingResumeAcks.clear()
        incomingMetas.clear()
        try {
            dataOut?.close()
        } catch (_: Exception) {
        }
        dataOut = null
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }
        activeSocket = null
    }

    fun release() {
        acceptJob?.cancel()
        acceptJob = null
        closeConnectionOnly()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }
}
