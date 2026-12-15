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
        const val PAYLOAD_PROGRESS = "progress"
    }

    fun upsertItem(item: TransferItem) {
        val index = items.indexOfFirst { it.id == item.id }
        if (index >= 0) {
            val prev = items[index]
            items[index] = item
            if (prev.status == TransferStatus.TRANSFERRING && item.status == TransferStatus.TRANSFERRING) {
                notifyItemChanged(index, PAYLOAD_PROGRESS)
            } else {
                notifyItemChanged(index)
            }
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

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.contains(PAYLOAD_PROGRESS) && holder is FileViewHolder) {
            holder.bindProgressOnly(items[position])
            return
        }
        super.onBindViewHolder(holder, position, payloads)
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
                isOut && item.status == TransferStatus.FAILED -> ctx.getString(R.string.label_text_failed)
                isOut -> ctx.getString(R.string.label_text_out)
                else -> ctx.getString(R.string.label_text_in)
            }
            binding.tvTextContent.text = item.textContent

            binding.btnCopyText.setOnClickListener {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("nfc_share", item.textContent))
                Toast.makeText(ctx, R.string.toast_copied, Toast.LENGTH_SHORT).show()
            }

            val firstUrl = extractFirstUrl(item.textContent)
            if (firstUrl != null) {
                binding.btnOpenUrl.visibility = View.VISIBLE
                binding.btnOpenUrl.setOnClickListener {
                    try {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(firstUrl)))
                    } catch (_: Exception) {
                        Toast.makeText(ctx, R.string.toast_no_browser, Toast.LENGTH_SHORT).show()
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

        fun bindProgressOnly(item: TransferItem) {
            val ctx = binding.root.context
            val totalStr = Formatter.formatFileSize(ctx, item.totalBytes)
            val sentStr = Formatter.formatFileSize(ctx, item.transferredBytes)
            binding.tvFileMeta.text = "$sentStr / $totalStr (${item.progressPercent}%)"
            binding.progressBar.progress = item.progressPercent
        }

        fun bind(item: TransferItem) {
            val ctx = binding.root.context
            val isOut = item.direction == TransferDirection.OUTGOING

            binding.cardBubble.setCardBackgroundColor(
                ContextCompat.getColor(ctx, if (isOut) R.color.bg_bubble_out else R.color.bg_page)
            )

            binding.tvDirectionLabel.text = when {
                item.type == TransferType.APK && isOut -> ctx.getString(R.string.label_apk_out)
                item.type == TransferType.APK && !isOut -> ctx.getString(R.string.label_apk_in)
                isOut -> ctx.getString(R.string.label_file_out)
                else -> ctx.getString(R.string.label_file_in)
            }
            binding.tvFileName.text = item.fileName

            val totalStr = Formatter.formatFileSize(ctx, item.totalBytes)
            val sentStr = Formatter.formatFileSize(ctx, item.transferredBytes)

            when (item.status) {
                TransferStatus.PENDING -> {
                    binding.tvFileMeta.text = ctx.getString(R.string.meta_pending, totalStr)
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
                    binding.tvFileMeta.text = if (isOut) {
                        ctx.getString(R.string.meta_sent, totalStr)
                    } else {
                        ctx.getString(R.string.meta_saved, totalStr)
                    }
                    binding.progressBar.visibility = View.GONE
                    binding.layoutActions.visibility = View.VISIBLE
                    binding.btnDeleteFile.setOnClickListener { onDelete(item) }
                    if (!isOut) {
                        binding.btnFileAction.visibility = View.VISIBLE
                        binding.btnFileAction.setText(
                            if (item.type == TransferType.APK) R.string.btn_install_apk else R.string.btn_open_file
                        )
                        binding.btnFileAction.setOnClickListener { onOpenOrInstall(item) }
                    } else {
                        binding.btnFileAction.visibility = View.GONE
                    }
                }
                TransferStatus.FAILED -> {
                    binding.tvFileMeta.text = ctx.getString(
                        R.string.meta_failed,
                        item.errorMsg ?: ctx.getString(R.string.meta_conn_lost)
                    )
                    binding.progressBar.visibility = View.GONE
                    binding.layoutActions.visibility = View.VISIBLE
                    binding.btnFileAction.visibility = View.GONE
                    binding.btnDeleteFile.setOnClickListener { onDelete(item) }
                }
            }
        }
    }
}
