package com.wdr.readestx6d.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.wdr.readestx6d.R
import com.wdr.readestx6d.databinding.ActivityFilePickerBinding
import java.io.File
import java.util.Locale

/**
 * Lightweight, zero-dependency local directory browser tuned for Vivo X6D (Android 5.1 API 22),
 * where system SAF document pickers often lack full external storage visibility.
 */
class LocalFilePickerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFilePickerBinding
    private lateinit var adapter: FileRowAdapter
    private var currentDir: File = Environment.getExternalStorageDirectory()
    private var mode: String = MODE_BOOKS

    private val allowedExtensions: Set<String>
        get() = if (mode == MODE_FONTS) FONT_EXTENSIONS else BOOK_EXTENSIONS

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFilePickerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_BOOKS
        binding.tvPickerTitle.text = if (mode == MODE_FONTS) {
            "选择字体文件 (.ttf / .otf)"
        } else {
            getString(R.string.import_local_file)
        }

        binding.btnBack.setOnClickListener { finish() }

        adapter = FileRowAdapter { row ->
            if (row.isUp) {
                row.file.parentFile?.let { navigateTo(it) }
            } else if (row.file.isDirectory) {
                navigateTo(row.file)
            } else {
                val result = Intent().putExtra(EXTRA_SELECTED_PATH, row.file.absolutePath)
                setResult(Activity.RESULT_OK, result)
                finish()
            }
        }
        binding.rvFiles.layoutManager = LinearLayoutManager(this)
        binding.rvFiles.addItemDecoration(DividerItemDecoration(this, DividerItemDecoration.VERTICAL))
        binding.rvFiles.adapter = adapter

        buildShortcuts()

        val root = Environment.getExternalStorageDirectory()
        val initialDir = listOf(
            File(root, "Books"),
            File(root, "Download"),
            root
        ).firstOrNull { it.exists() && it.isDirectory && it.canRead() } ?: root
        navigateTo(initialDir)
    }

    private fun buildShortcuts() {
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
            val btn = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = label
                textSize = 12f
                isAllCaps = false
                setOnClickListener { navigateTo(dir) }
            }
            binding.shortcutBar.addView(btn)
        }
    }

    private fun navigateTo(dir: File) {
        if (!dir.exists() || !dir.isDirectory) return
        currentDir = dir
        binding.tvCurrentPath.text = dir.absolutePath

        val rows = ArrayList<FileRow>()
        val parent = dir.parentFile
        if (parent != null && parent.canRead()) {
            rows.add(FileRow(file = dir, displayName = "..  (${getString(R.string.picker_up_dir)})", isUp = true))
        }

        val children = dir.listFiles()?.toList().orEmpty()
        val dirs = children
            .filter { it.isDirectory && !it.name.startsWith(".") && it.canRead() }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
        val files = children
            .filter {
                it.isFile && !it.name.startsWith(".") &&
                    allowedExtensions.contains(it.extension.lowercase(Locale.ROOT))
            }
            .sortedBy { it.name.lowercase(Locale.ROOT) }

        dirs.forEach { rows.add(FileRow(it, it.name, isUp = false)) }
        files.forEach { rows.add(FileRow(it, it.name, isUp = false)) }

        adapter.submitList(rows)
        val hasContent = dirs.isNotEmpty() || files.isNotEmpty()
        binding.tvEmptyDir.visibility = if (hasContent) View.GONE else View.VISIBLE
        binding.rvFiles.scrollToPosition(0)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val root = Environment.getExternalStorageDirectory()
        val parent = currentDir.parentFile
        if (currentDir.absolutePath != root.absolutePath && parent != null && parent.canRead()) {
            navigateTo(parent)
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private data class FileRow(
        val file: File,
        val displayName: String,
        val isUp: Boolean
    )

    private class FileRowAdapter(
        private val onClick: (FileRow) -> Unit
    ) : RecyclerView.Adapter<FileRowAdapter.VH>() {

        private var items: List<FileRow> = emptyList()

        fun submitList(list: List<FileRow>) {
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
            holder.tvName.text = row.displayName
            if (row.isUp || row.file.isDirectory) {
                holder.ivIcon.setImageResource(R.drawable.ic_folder)
                holder.tvSubtitle.text = if (row.isUp) "上级目录" else "文件夹"
            } else {
                holder.ivIcon.setImageResource(R.drawable.ic_file)
                val ext = row.file.extension.uppercase(Locale.ROOT)
                holder.tvSubtitle.text = "$ext · ${formatSize(row.file.length())}"
            }
            holder.itemView.setOnClickListener { onClick(row) }
        }

        private fun formatSize(bytes: Long): String = when {
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f))
            bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024f)
            else -> "$bytes B"
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val ivIcon: ImageView = v.findViewById(R.id.ivIcon)
            val tvName: TextView = v.findViewById(R.id.tvName)
            val tvSubtitle: TextView = v.findViewById(R.id.tvSubtitle)
        }
    }

    companion object {
        const val EXTRA_SELECTED_PATH = "extra_selected_path"
        const val EXTRA_MODE = "extra_mode"
        const val MODE_BOOKS = "books"
        const val MODE_FONTS = "fonts"

        private val BOOK_EXTENSIONS = setOf("epub", "txt", "pdf", "cbz", "fb2", "fbz", "zip")
        private val FONT_EXTENSIONS = setOf("ttf", "otf", "ttc")
    }
}
