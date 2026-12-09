package com.wdr.readestx6d.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.wdr.readestx6d.R
import com.wdr.readestx6d.ReadestApp
import com.wdr.readestx6d.databinding.ActivityFilePickerBinding
import com.wdr.readestx6d.perf.Mt6752Executors
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.ArrayDeque
import java.util.Locale

/**
 * Local directory browser + fast full-device ebook scanner with batch multi-select import,
 * tuned for Vivo X6D (MT6752 / Android 5.1 API 22).
 */
class LocalFilePickerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFilePickerBinding
    private lateinit var adapter: FileRowAdapter
    private val prefs by lazy { ReadestApp.instance.prefs }

    private var currentDir: File = Environment.getExternalStorageDirectory()
    private var mode: String = MODE_BOOKS
    private var isScanMode: Boolean = false
    private var scanFormatFilter: String = FORMAT_ALL
    private var scannedFiles: List<File> = emptyList()
    private val selectedPaths = LinkedHashSet<String>()
    private var scanJob: Job? = null

    private val allowedExtensions: Set<String>
        get() = if (mode == MODE_FONTS) FONT_EXTENSIONS else BOOK_EXTENSIONS

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFilePickerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_BOOKS
        isScanMode = mode == MODE_BATCH_SCAN

        binding.btnBack.setOnClickListener { finish() }
        M3eMotion.attachSpringPress(binding.btnBack, { prefs.motionEnabled }, 0.92f)
        M3eMotion.attachSpringPress(binding.btnScanModeToggle, { prefs.motionEnabled }, 0.93f)
        M3eMotion.attachSpringPress(binding.btnSelectAll, { prefs.motionEnabled }, 0.94f)
        M3eMotion.attachSpringPress(binding.btnBatchImport, { prefs.motionEnabled }, 0.94f)

        if (mode == MODE_FONTS) {
            binding.tvPickerTitle.text = "选择字体文件 (.ttf / .otf)"
            binding.btnScanModeToggle.visibility = View.GONE
        } else {
            binding.btnScanModeToggle.visibility = View.VISIBLE
            binding.btnScanModeToggle.setOnClickListener {
                M3eMotion.springPop(it, prefs.motionEnabled, 0.93f)
                if (isScanMode) {
                    switchToBrowseMode()
                } else {
                    switchToScanMode()
                }
            }
        }

        binding.btnSelectAll.setOnClickListener {
            toggleSelectAllVisible()
        }
        binding.btnBatchImport.setOnClickListener {
            if (selectedPaths.isEmpty()) {
                Toast.makeText(this, "请先勾选要导入的电子书", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val result = Intent().putStringArrayListExtra(
                EXTRA_SELECTED_PATHS,
                ArrayList(selectedPaths)
            )
            setResult(Activity.RESULT_OK, result)
            finish()
        }

        adapter = FileRowAdapter(
            isSelected = { path -> selectedPaths.contains(path) },
            onClick = { row -> handleRowClick(row) },
            onLongClick = { row ->
                if (mode != MODE_FONTS && !row.isUp && !row.file.isDirectory) {
                    toggleFileSelection(row.file.absolutePath)
                    true
                } else {
                    false
                }
            }
        )
        binding.rvFiles.layoutManager = LinearLayoutManager(this)
        binding.rvFiles.addItemDecoration(DividerItemDecoration(this, DividerItemDecoration.VERTICAL))
        binding.rvFiles.adapter = adapter

        if (isScanMode) {
            switchToScanMode()
        } else {
            switchToBrowseMode()
        }
    }

    private fun handleRowClick(row: FileRow) {
        if (row.isUp) {
            row.file.parentFile?.let { navigateTo(it) }
            return
        }
        if (row.file.isDirectory) {
            navigateTo(row.file)
            return
        }
        if (mode == MODE_FONTS) {
            setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_SELECTED_PATH, row.file.absolutePath))
            finish()
            return
        }
        // In scan mode or when multi-select is active, tap toggles selection
        if (isScanMode || selectedPaths.isNotEmpty()) {
            toggleFileSelection(row.file.absolutePath)
        } else {
            setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_SELECTED_PATH, row.file.absolutePath))
            finish()
        }
    }

    private fun toggleFileSelection(path: String) {
        if (!selectedPaths.remove(path)) {
            selectedPaths.add(path)
        }
        adapter.setMultiSelectMode(isScanMode || selectedPaths.isNotEmpty())
        adapter.notifyDataSetChanged()
        updateBatchBar()
    }

    private fun toggleSelectAllVisible() {
        val visibleFilePaths = adapter.currentRows()
            .filter { !it.isUp && !it.file.isDirectory }
            .map { it.file.absolutePath }
        if (visibleFilePaths.isEmpty()) return

        val allSelected = visibleFilePaths.all { selectedPaths.contains(it) }
        if (allSelected) {
            selectedPaths.removeAll(visibleFilePaths.toSet())
        } else {
            selectedPaths.addAll(visibleFilePaths)
        }
        adapter.notifyDataSetChanged()
        updateBatchBar()
    }

    private fun updateBatchBar() {
        val show = mode != MODE_FONTS && (isScanMode || selectedPaths.isNotEmpty())
        binding.batchActionBar.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return

        val visiblePaths = adapter.currentRows()
            .filter { !it.isUp && !it.file.isDirectory }
            .map { it.file.absolutePath }
        val allSelected = visiblePaths.isNotEmpty() && visiblePaths.all { selectedPaths.contains(it) }
        binding.btnSelectAll.text = if (allSelected) "取消全选" else "全选 (${visiblePaths.size})"
        binding.btnBatchImport.text = "批量导入 (${selectedPaths.size})"
        binding.btnBatchImport.alpha = if (selectedPaths.isNotEmpty()) 1f else 0.55f
    }

    private fun switchToBrowseMode() {
        scanJob?.cancel()
        isScanMode = false
        selectedPaths.clear()
        binding.tvPickerTitle.text = if (mode == MODE_FONTS) {
            "选择字体文件 (.ttf / .otf)"
        } else {
            getString(R.string.import_local_file)
        }
        binding.btnScanModeToggle.text = "全机扫描"
        binding.scanProgressWrap.visibility = View.GONE
        adapter.setMultiSelectMode(false)
        buildDirectoryShortcuts()

        val root = Environment.getExternalStorageDirectory()
        val initialDir = listOf(
            File(root, "Books"),
            File(root, "Download"),
            root
        ).firstOrNull { it.exists() && it.isDirectory && it.canRead() } ?: root
        navigateTo(initialDir)
        updateBatchBar()
    }

    private fun switchToScanMode() {
        isScanMode = true
        selectedPaths.clear()
        scanFormatFilter = FORMAT_ALL
        binding.tvPickerTitle.text = "全机扫描电子书"
        binding.btnScanModeToggle.text = "按目录浏览"
        adapter.setMultiSelectMode(true)
        buildScanFormatPills()
        startFullDeviceScan()
    }

    private fun buildDirectoryShortcuts() {
        val root = Environment.getExternalStorageDirectory()
        val candidates = listOf(
            "内部存储" to root,
            "Download" to File(root, "Download"),
            "Documents" to File(root, "Documents"),
            "Books" to File(root, "Books"),
            "Fonts" to File(root, "Fonts")
        )
        binding.shortcutBar.removeAllViews()
        for ((label, dir) in candidates) {
            if (!dir.exists() || !dir.isDirectory) continue
            binding.shortcutBar.addView(
                makeShortcutPill(label, active = false) { navigateTo(dir) }
            )
        }
    }

    private fun buildScanFormatPills() {
        binding.shortcutBar.removeAllViews()
        val filters = listOf(
            FORMAT_ALL to "全部",
            "epub" to "EPUB",
            "txt" to "TXT",
            "pdf" to "PDF",
            "comic" to "CBZ/FB2"
        )
        for ((key, label) in filters) {
            binding.shortcutBar.addView(
                makeShortcutPill(label, active = scanFormatFilter == key) {
                    scanFormatFilter = key
                    buildScanFormatPills()
                    renderScannedFiles()
                }
            )
        }
    }

    private fun makeShortcutPill(label: String, active: Boolean, onClick: () -> Unit): TextView {
        val d = resources.displayMetrics.density
        return TextView(this).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding((12 * d).toInt(), (5 * d).toInt(), (12 * d).toInt(), (5 * d).toInt())
            setBackgroundResource(if (active) R.drawable.bg_m3e_pill_active else R.drawable.bg_m3e_pill_inactive)
            setTextColor(
                ContextCompat.getColor(
                    this@LocalFilePickerActivity,
                    if (active) R.color.m3e_on_primary_container else R.color.m3e_on_surface_variant
                )
            )
            setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = (6 * d).toInt()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun startFullDeviceScan() {
        scanJob?.cancel()
        binding.scanProgressWrap.visibility = View.VISIBLE
        binding.tvEmptyDir.visibility = View.GONE
        binding.tvCurrentPath.text = "正在扫描内部存储与常见电子书目录…"
        adapter.submit(emptyList())
        updateBatchBar()

        scanJob = lifecycleScope.launch {
            val found = withContext(Mt6752Executors.ioDispatcher) {
                scanStorageRoots()
            }
            if (!isActive) return@launch
            scannedFiles = found
            binding.scanProgressWrap.visibility = View.GONE
            renderScannedFiles()
        }
    }

    private fun scanStorageRoots(): List<File> {
        val roots = LinkedHashSet<String>()
        val primary = Environment.getExternalStorageDirectory()
        if (primary != null && primary.exists() && primary.canRead()) {
            roots.add(primary.canonicalPath)
        }
        for (extra in listOf("/storage/sdcard1", "/storage/extSdCard", "/mnt/external_sd")) {
            val f = File(extra)
            if (f.exists() && f.isDirectory && f.canRead()) {
                runCatching { roots.add(f.canonicalPath) }
            }
        }

        val results = ArrayList<File>(128)
        val visited = HashSet<String>(256)
        val queue = ArrayDeque<Pair<File, Int>>()
        for (r in roots) {
            queue.add(File(r) to 0)
        }

        while (queue.isNotEmpty() && results.size < MAX_SCAN_RESULTS) {
            val (dir, depth) = queue.removeFirst()
            if (depth > MAX_SCAN_DEPTH) continue
            val canonical = try {
                dir.canonicalPath
            } catch (_: Throwable) {
                dir.absolutePath
            }
            if (!visited.add(canonical)) continue

            val children = dir.listFiles() ?: continue
            for (child in children) {
                val name = child.name
                if (name.startsWith(".")) continue
                if (child.isDirectory) {
                    if (name.lowercase(Locale.ROOT) in SKIP_SCAN_DIRS) continue
                    queue.add(child to (depth + 1))
                } else if (child.isFile && child.canRead()) {
                    val ext = child.extension.lowercase(Locale.ROOT)
                    if (ext in BOOK_EXTENSIONS) {
                        val size = child.length()
                        // Skip tiny log/config .txt snippets (< 2 KB)
                        if (size <= 0L) continue
                        if (ext == "txt" && size < MIN_SCAN_TXT_BYTES) continue
                        results.add(child)
                        if (results.size >= MAX_SCAN_RESULTS) break
                    }
                }
            }
        }

        results.sortByDescending { it.lastModified() }
        return results
    }

    private fun renderScannedFiles() {
        val rootPath = Environment.getExternalStorageDirectory()?.absolutePath.orEmpty()
        val filtered = scannedFiles.filter { file ->
            val ext = file.extension.lowercase(Locale.ROOT)
            when (scanFormatFilter) {
                FORMAT_ALL -> true
                "comic" -> ext == "cbz" || ext == "fb2" || ext == "fbz" || ext == "zip"
                else -> ext == scanFormatFilter
            }
        }
        binding.tvCurrentPath.text = "全机扫描完成：找到 ${filtered.size} 本电子书（共 ${scannedFiles.size} 本，点击勾选后批量导入）"

        val rows = filtered.map { f ->
            val parentRel = f.parentFile?.absolutePath
                ?.removePrefix(rootPath)
                ?.trimStart('/')
                ?.ifBlank { "内部存储" } ?: ""
            FileRow(
                file = f,
                displayName = f.name,
                subtitle = "${f.extension.uppercase(Locale.ROOT)} · ${formatSize(f.length())} · $parentRel",
                isUp = false
            )
        }
        adapter.submit(rows)
        binding.tvEmptyDir.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        updateBatchBar()
    }

    private fun navigateTo(dir: File) {
        currentDir = dir
        binding.tvCurrentPath.text = dir.absolutePath

        val rows = ArrayList<FileRow>()
        val parent = dir.parentFile
        if (parent != null && parent.canRead()) {
            rows.add(FileRow(file = dir, displayName = ".. 返回上级目录", subtitle = parent.absolutePath, isUp = true))
        }

        val children = dir.listFiles()?.toList().orEmpty()
        val dirs = children
            .filter { it.isDirectory && !it.name.startsWith(".") }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
        val files = children
            .filter { f ->
                f.isFile && !f.name.startsWith(".") &&
                    allowedExtensions.contains(f.extension.lowercase(Locale.ROOT))
            }
            .sortedBy { it.name.lowercase(Locale.ROOT) }

        for (d in dirs) {
            rows.add(FileRow(file = d, displayName = d.name, subtitle = "文件夹", isUp = false))
        }
        for (f in files) {
            rows.add(
                FileRow(
                    file = f,
                    displayName = f.name,
                    subtitle = "${f.extension.uppercase(Locale.ROOT)} · ${formatSize(f.length())}",
                    isUp = false
                )
            )
        }

        adapter.submit(rows)
        val hasFilesOrDirs = dirs.isNotEmpty() || files.isNotEmpty()
        binding.tvEmptyDir.visibility = if (hasFilesOrDirs) View.GONE else View.VISIBLE
        updateBatchBar()
    }

    override fun onDestroy() {
        scanJob?.cancel()
        super.onDestroy()
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "${bytes / 1024L} KB"
        else -> String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f))
    }

    data class FileRow(
        val file: File,
        val displayName: String,
        val subtitle: String,
        val isUp: Boolean
    )

    private class FileRowAdapter(
        private val isSelected: (String) -> Boolean,
        private val onClick: (FileRow) -> Unit,
        private val onLongClick: (FileRow) -> Boolean
    ) : RecyclerView.Adapter<FileRowAdapter.VH>() {

        private var items: List<FileRow> = emptyList()
        private var multiSelect: Boolean = false

        fun setMultiSelectMode(enabled: Boolean) {
            multiSelect = enabled
        }

        fun currentRows(): List<FileRow> = items

        fun submit(list: List<FileRow>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_file_row, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = items[position]
            val isDir = row.isUp || row.file.isDirectory
            holder.tvName.text = row.displayName
            holder.tvSubtitle.text = row.subtitle
            holder.ivIcon.setImageResource(if (isDir) R.drawable.ic_folder else R.drawable.ic_file)

            if (multiSelect && !isDir) {
                holder.cbSelect.visibility = View.VISIBLE
                holder.cbSelect.isChecked = isSelected(row.file.absolutePath)
            } else {
                holder.cbSelect.visibility = View.GONE
            }

            holder.itemView.setOnClickListener { onClick(row) }
            holder.itemView.setOnLongClickListener { onLongClick(row) }
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val cbSelect: CheckBox = v.findViewById(R.id.cbSelect)
            val ivIcon: ImageView = v.findViewById(R.id.ivIcon)
            val tvName: TextView = v.findViewById(R.id.tvName)
            val tvSubtitle: TextView = v.findViewById(R.id.tvSubtitle)
        }
    }

    companion object {
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_SELECTED_PATH = "extra_selected_path"
        const val EXTRA_SELECTED_PATHS = "extra_selected_paths"
        const val MODE_BOOKS = "books"
        const val MODE_BATCH_SCAN = "batch_scan"
        const val MODE_FONTS = "fonts"

        private const val FORMAT_ALL = "all"
        private const val MAX_SCAN_DEPTH = 6
        private const val MAX_SCAN_RESULTS = 500
        private const val MIN_SCAN_TXT_BYTES = 2048L

        private val BOOK_EXTENSIONS = setOf("epub", "txt", "pdf", "cbz", "fb2", "fbz")
        private val FONT_EXTENSIONS = setOf("ttf", "otf")
        private val SKIP_SCAN_DIRS = setOf(
            "android", "dcim", "pictures", "music", "movies", "alarms",
            "notifications", "ringtones", "podcasts", "cache", "logs", "log",
            "tmp", "temp", "thumbnails", "lost.dir", "miui", "vivo"
        )
    }
}
