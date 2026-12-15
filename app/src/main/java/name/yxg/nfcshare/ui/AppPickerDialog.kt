package name.yxg.nfcshare.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import android.text.Editable
import android.text.TextWatcher
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import name.yxg.nfcshare.databinding.DialogAppPickerBinding
import name.yxg.nfcshare.databinding.ItemInstalledAppBinding
import name.yxg.nfcshare.model.PendingSendItem
import java.io.File

/**
 * 已安装应用选择器：读取本机已安装的第三方应用并提取其 base.apk 发送
 */
object AppPickerDialog {

    private data class AppEntry(
        val label: String,
        val packageName: String,
        val versionName: String,
        val sourceDir: String,
        val sizeBytes: Long,
        val icon: Drawable
    )

    fun show(
        context: Context,
        scope: CoroutineScope,
        onSelected: (PendingSendItem.LocalApk) -> Unit
    ) {
        val dialog = BottomSheetDialog(context)
        val binding = DialogAppPickerBinding.inflate(LayoutInflater.from(context))
        dialog.setContentView(binding.root)

        val allApps = mutableListOf<AppEntry>()
        val filteredApps = mutableListOf<AppEntry>()

        val adapter = object : RecyclerView.Adapter<AppViewHolder>() {
            override fun getItemCount() = filteredApps.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
                val itemBinding = ItemInstalledAppBinding.inflate(
                    LayoutInflater.from(parent.context), parent, false
                )
                return AppViewHolder(itemBinding)
            }

            override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
                val app = filteredApps[position]
                holder.binding.ivAppIcon.setImageDrawable(app.icon)
                holder.binding.tvAppName.text = app.label
                val sizeStr = Formatter.formatFileSize(context, app.sizeBytes)
                holder.binding.tvAppDetail.text = "${app.packageName} · v${app.versionName} · $sizeStr"
                holder.binding.root.setOnClickListener {
                    val safeLabel = app.label.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_")
                    val fileName = "${safeLabel}_v${app.versionName}.apk"
                    onSelected(
                        PendingSendItem.LocalApk(
                            filePath = app.sourceDir,
                            displayFileName = fileName,
                            sizeBytes = app.sizeBytes
                        )
                    )
                    dialog.dismiss()
                }
            }
        }

        binding.rvApps.layoutManager = LinearLayoutManager(context)
        binding.rvApps.adapter = adapter

        binding.etSearchApp.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString()?.trim()?.lowercase().orEmpty()
                filteredApps.clear()
                if (query.isEmpty()) {
                    filteredApps.addAll(allApps)
                } else {
                    filteredApps.addAll(
                        allApps.filter {
                            it.label.lowercase().contains(query) || it.packageName.lowercase().contains(query)
                        }
                    )
                }
                adapter.notifyDataSetChanged()
            }
        })

        dialog.show()

        scope.launch(Dispatchers.IO) {
            val loaded = loadUserApps(context)
            withContext(Dispatchers.Main) {
                allApps.clear()
                allApps.addAll(loaded)
                filteredApps.clear()
                filteredApps.addAll(loaded)
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun loadUserApps(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val flags = PackageManager.GET_META_DATA
        val packages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(flags)
        }

        return packages.mapNotNull { pkg ->
            val appInfo = pkg.applicationInfo ?: return@mapNotNull null
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (isSystem) return@mapNotNull null
            val apkPath = appInfo.sourceDir ?: return@mapNotNull null
            val apkFile = File(apkPath)
            if (!apkFile.exists() || !apkFile.canRead()) return@mapNotNull null

            AppEntry(
                label = pm.getApplicationLabel(appInfo).toString(),
                packageName = pkg.packageName,
                versionName = pkg.versionName ?: "1.0",
                sourceDir = apkPath,
                sizeBytes = apkFile.length(),
                icon = pm.getApplicationIcon(appInfo)
            )
        }.sortedBy { it.label.lowercase() }
    }

    private class AppViewHolder(val binding: ItemInstalledAppBinding) : RecyclerView.ViewHolder(binding.root)
}
