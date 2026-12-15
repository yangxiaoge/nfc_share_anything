package name.yxg.nfcshare.transfer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import name.yxg.nfcshare.model.PendingSendItem
import name.yxg.nfcshare.model.TransferDirection
import name.yxg.nfcshare.model.TransferItem
import name.yxg.nfcshare.model.TransferStatus
import name.yxg.nfcshare.model.TransferType
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

/**
 * 基于 Socket 的双工传输管理器：建立连接后双方均可随时发送文字、任意文件或 APK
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
        const val FRAME_FILE_START: Byte = 4
        const val FRAME_FILE_CHUNK: Byte = 5
        const val FRAME_FILE_END: Byte = 6
        const val CHUNK_SIZE = 256 * 1024
        const val SOCKET_BUF_SIZE = 512 * 1024
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()

    private var serverSocket: ServerSocket? = null
    private var activeSocket: Socket? = null
    private var dataOut: DataOutputStream? = null
    private var acceptJob: Job? = null
    private var readJob: Job? = null
    private var expectedToken: String = ""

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

                val input = DataInputStream(BufferedInputStream(socket.getInputStream(), CHUNK_SIZE))
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), CHUNK_SIZE))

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
            val input = DataInputStream(BufferedInputStream(client.getInputStream(), CHUNK_SIZE))
            val output = DataOutputStream(BufferedOutputStream(client.getOutputStream(), CHUNK_SIZE))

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
        var item = TransferItem(
            direction = TransferDirection.OUTGOING,
            type = type,
            fileName = pending.fileName,
            mimeType = pending.mimeType,
            totalBytes = pending.sizeBytes,
            status = TransferStatus.TRANSFERRING
        )
        listener.onTransferUpdated(item)

        try {
            val stream = context.contentResolver.openInputStream(pending.uri)
                ?: throw IllegalStateException("无法读取文件流")

            stream.use { input ->
                streamFileOut(out, item, input) { updated ->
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
            FileInputStream(File(pending.filePath)).use { input ->
                streamFileOut(out, item, input) { updated ->
                    item = updated
                    listener.onTransferUpdated(updated)
                }
            }
        } catch (e: Exception) {
            listener.onTransferUpdated(item.copy(status = TransferStatus.FAILED, errorMsg = e.message))
        }
    }

    private suspend fun streamFileOut(
        out: DataOutputStream,
        initialItem: TransferItem,
        input: java.io.InputStream,
        onProgress: (TransferItem) -> Unit
    ) {
        writeMutex.withLock {
            out.writeByte(FRAME_FILE_START.toInt())
            out.writeUTF(initialItem.id)
            out.writeUTF(initialItem.fileName)
            out.writeUTF(initialItem.mimeType)
            out.writeLong(initialItem.totalBytes)
            out.writeBoolean(initialItem.type == TransferType.APK)
            out.flush()
        }

        val buffer = ByteArray(CHUNK_SIZE)
        var sent = 0L
        var lastNotifyTime = 0L

        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            writeMutex.withLock {
                out.writeByte(FRAME_FILE_CHUNK.toInt())
                out.writeUTF(initialItem.id)
                out.writeInt(read)
                out.write(buffer, 0, read)
            }
            sent += read
            val now = System.currentTimeMillis()
            if (now - lastNotifyTime >= 120 || sent >= initialItem.totalBytes) {
                lastNotifyTime = now
                onProgress(initialItem.copy(transferredBytes = sent))
            }
        }

        writeMutex.withLock {
            out.writeByte(FRAME_FILE_END.toInt())
            out.writeUTF(initialItem.id)
            out.flush()
        }
        onProgress(initialItem.copy(transferredBytes = sent, status = TransferStatus.DONE))
    }

    private fun startReadLoop(input: DataInputStream) {
        readJob = scope.launch {
            val incomingFiles = mutableMapOf<String, IncomingFileSession>()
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

                        FRAME_FILE_START -> {
                            val id = input.readUTF()
                            val fileName = input.readUTF()
                            val mimeType = input.readUTF()
                            val totalBytes = input.readLong()
                            val isApk = input.readBoolean()
                            val target = createSaveTarget(fileName, mimeType)
                            val item = TransferItem(
                                id = id,
                                direction = TransferDirection.INCOMING,
                                type = if (isApk) TransferType.APK else TransferType.FILE,
                                fileName = fileName,
                                mimeType = mimeType,
                                totalBytes = totalBytes,
                                status = TransferStatus.TRANSFERRING,
                                savedUri = target.uri,
                                savedFilePath = target.filePath
                            )
                            incomingFiles[id] = IncomingFileSession(item, target.outputStream)
                            listener.onTransferUpdated(item)
                        }

                        FRAME_FILE_CHUNK -> {
                            val id = input.readUTF()
                            val len = input.readInt()
                            val bytes = ByteArray(len)
                            input.readFully(bytes)
                            val session = incomingFiles[id] ?: continue
                            session.outputStream.write(bytes)
                            session.receivedBytes += len
                            val now = System.currentTimeMillis()
                            if (now - session.lastNotifyTime >= 120 || session.receivedBytes >= session.item.totalBytes) {
                                session.lastNotifyTime = now
                                session.item = session.item.copy(transferredBytes = session.receivedBytes)
                                listener.onTransferUpdated(session.item)
                            }
                        }

                        FRAME_FILE_END -> {
                            val id = input.readUTF()
                            val session = incomingFiles.remove(id) ?: continue
                            session.outputStream.flush()
                            session.outputStream.close()
                            finalizePendingMediaStore(session.item.savedUri)
                            listener.onTransferUpdated(
                                session.item.copy(
                                    transferredBytes = session.receivedBytes,
                                    status = TransferStatus.DONE
                                )
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                incomingFiles.values.forEach { session ->
                    try {
                        session.outputStream.close()
                    } catch (_: Exception) {
                    }
                    listener.onTransferUpdated(
                        session.item.copy(status = TransferStatus.FAILED, errorMsg = e.message)
                    )
                }
                listener.onDisconnected("连接已断开")
            }
        }
    }

    private data class SaveTarget(
        val uri: Uri?,
        val filePath: String?,
        val outputStream: OutputStream
    )

    private class IncomingFileSession(
        var item: TransferItem,
        val outputStream: OutputStream,
        var receivedBytes: Long = 0L,
        var lastNotifyTime: Long = 0L
    )

    private fun createSaveTarget(fileName: String, mimeType: String): SaveTarget {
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
                val out = context.contentResolver.openOutputStream(uri)
                if (out != null) {
                    return SaveTarget(uri = uri, filePath = null, outputStream = out)
                }
            }
        }

        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "NfcShare")
        if (!dir.exists()) dir.mkdirs()
        var targetFile = File(dir, safeName)
        if (targetFile.exists()) {
            targetFile = File(dir, "${System.currentTimeMillis()}_$safeName")
        }
        return SaveTarget(uri = null, filePath = targetFile.absolutePath, outputStream = FileOutputStream(targetFile))
    }

    private fun finalizePendingMediaStore(uri: Uri?) {
        if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            try {
                context.contentResolver.update(uri, values, null, null)
            } catch (_: Exception) {
            }
        }
    }

    fun closeConnectionOnly() {
        readJob?.cancel()
        readJob = null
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
