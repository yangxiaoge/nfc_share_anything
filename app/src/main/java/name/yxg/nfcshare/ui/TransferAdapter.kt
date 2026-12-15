package name.yxg.nfcshare.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import android.util.Patterns
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import name.yxg.nfcshare.R
import name.yxg.nfcshare.databinding.ItemTransferFileBinding
import name.yxg.nfcshare.databinding.ItemTransferTextBinding
import name.yxg.nfcshare.model.TransferDirection
import name.yxg.nfcshare.model.TransferItem
import name.yxg.nfcshare.model.TransferStatus
import name.yxg.nfcshare.model.TransferType

/**
 * 收发记录列表适配器，支持文本消息与文件/APK进度卡片
 */
class TransferAdapter(
    private val onOpenOrInstall: (TransferItem) -> Unit,
    private val onDelete: (TransferItem) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = mutableListOf<TransferItem>()

    private companion object {
        const val VIEW_TEXT = 1
        const val VIEW_FILE = 2
    }

    fun upsertItem(item: TransferItem) {
        val index = items.indexOfFirst { it.id == item.id }
        if (index >= 0) {
            items[index] = item
            notifyItemChanged(index)
        } else {
            items.add(item)
            notifyItemInserted(items.size - 1)
        }
    }

    fun removeItem(id: String) {
        val index = items.indexOfFirst { it.id == id }
        if (index >= 0) {
            items.removeAt(index)
            notifyItemRemoved(index)
        }
    }

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int {
        return if (items[position].type == TransferType.TEXT) VIEW_TEXT else VIEW_FILE
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TEXT) {
            TextViewHolder(ItemTransferTextBinding.inflate(inflater, parent, false), onDelete)
        } else {
            FileViewHolder(ItemTransferFileBinding.inflate(inflater, parent, false), onOpenOrInstall, onDelete)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val item = items[position]
        when (holder) {
            is TextViewHolder -> holder.bind(item)
            is FileViewHolder -> holder.bind(item)
        }
    }

    class TextViewHolder(
        private val binding: ItemTransferTextBinding,
        private val onDelete: (TransferItem) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: TransferItem) {
            val ctx = binding.root.context
            val isOut = item.direction == TransferDirection.OUTGOING

            binding.cardBubble.setCardBackgroundColor(
                ContextCompat.getColor(ctx, if (isOut) R.color.bg_bubble_out else R.color.bg_page)
            )

            binding.tvDirectionLabel.text = when {
                isOut && item.status == TransferStatus.FAILED -> "发送失败"
                isOut -> "我发出的文字"
                else -> "收到文字"
            }
            binding.tvTextContent.text = item.textContent

            binding.btnCopyText.setOnClickListener {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("nfc_share", item.textContent))
                Toast.makeText(ctx, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
            }

            val firstUrl = extractFirstUrl(item.textContent)
            if (firstUrl != null) {
                binding.btnOpenUrl.visibility = View.VISIBLE
                binding.btnOpenUrl.setOnClickListener {
                    try {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(firstUrl)))
                    } catch (_: Exception) {
                        Toast.makeText(ctx, "没有找到可打开链接的应用", Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                binding.btnOpenUrl.visibility = View.GONE
            }

            binding.btnDeleteText.setOnClickListener {
                onDelete(item)
            }
        }

        private fun extractFirstUrl(text: String): String? {
            val matcher = Patterns.WEB_URL.matcher(text)
            if (!matcher.find()) return null
            val raw = matcher.group() ?: return null
            return if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) {
                raw
            } else {
                "https://$raw"
            }
        }
    }

    class FileViewHolder(
        private val binding: ItemTransferFileBinding,
        private val onOpenOrInstall: (TransferItem) -> Unit,
        private val onDelete: (TransferItem) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: TransferItem) {
            val ctx = binding.root.context
            val isOut = item.direction == TransferDirection.OUTGOING

            binding.cardBubble.setCardBackgroundColor(
                ContextCompat.getColor(ctx, if (isOut) R.color.bg_bubble_out else R.color.bg_page)
            )

            val typeLabel = if (item.type == TransferType.APK) "APK 安装包" else "文件"
            binding.tvDirectionLabel.text = if (isOut) "我发出的$typeLabel" else "收到的$typeLabel"
            binding.tvFileName.text = item.fileName

            val totalStr = Formatter.formatFileSize(ctx, item.totalBytes)
            val sentStr = Formatter.formatFileSize(ctx, item.transferredBytes)

            when (item.status) {
                TransferStatus.PENDING -> {
                    binding.tvFileMeta.text = "等待传输 · $totalStr"
                    binding.progressBar.visibility = View.VISIBLE
                    binding.progressBar.progress = 0
                    binding.layoutActions.visibility = View.GONE
                }
                TransferStatus.TRANSFERRING -> {
                    binding.tvFileMeta.text = "$sentStr / $totalStr (${item.progressPercent}%)"
                    binding.progressBar.visibility = View.VISIBLE
                    binding.progressBar.progress = item.progressPercent
                    binding.layoutActions.visibility = View.GONE
                }
                TransferStatus.DONE -> {
                    binding.tvFileMeta.text = if (isOut) "已发送 · $totalStr" else "已保存到 Download/NfcShare · $totalStr"
                    binding.progressBar.visibility = View.GONE
                    binding.layoutActions.visibility = View.VISIBLE
                    binding.btnDeleteFile.setOnClickListener { onDelete(item) }
                    if (!isOut) {
                        binding.btnFileAction.visibility = View.VISIBLE
                        binding.btnFileAction.text = if (item.type == TransferType.APK) "安装 APK" else "打开文件"
                        binding.btnFileAction.setOnClickListener { onOpenOrInstall(item) }
                    } else {
                        binding.btnFileAction.visibility = View.GONE
                    }
                }
                TransferStatus.FAILED -> {
                    binding.tvFileMeta.text = "传输失败：${item.errorMsg ?: "连接中断"}"
                    binding.progressBar.visibility = View.GONE
                    binding.layoutActions.visibility = View.VISIBLE
                    binding.btnFileAction.visibility = View.GONE
                    binding.btnDeleteFile.setOnClickListener { onDelete(item) }
                }
            }
        }
    }
}
