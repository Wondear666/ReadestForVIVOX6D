package com.wdr.readestx6d.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.wdr.readestx6d.R
import com.wdr.readestx6d.ReadestApp
import com.wdr.readestx6d.data.entity.BookEntity
import com.wdr.readestx6d.databinding.ActivityLibraryBinding
import com.wdr.readestx6d.engine.DocumentFactory
import com.wdr.readestx6d.perf.BitmapPoolCache
import com.wdr.readestx6d.perf.Mt6752Executors
import com.wdr.readestx6d.reader.ReaderActivity
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class LibraryActivity : AppCompatActivity() {

    private enum class ShelfFilter { ALL, READING, UNREAD, FINISHED }

    private lateinit var binding: ActivityLibraryBinding
    private val app by lazy { ReadestApp.instance }
    private val db by lazy { app.database }
    private val prefs by lazy { app.prefs }
    private val syncManager by lazy { app.syncManager }

    private var allBooks: List<BookEntity> = emptyList()
    private var activeFilter: ShelfFilter = ShelfFilter.ALL
    private var searchQuery: String = ""
    private var isSearchOpen: Boolean = false
    private var isGridMode: Boolean = true
    private var didAutoSync: Boolean = false
    private val pendingCoverDownloads = ConcurrentHashMap.newKeySet<String>()

    private lateinit var adapter: BookshelfAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLibraryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        isGridMode = prefs.libraryGridMode
        setupToolbar()
        setupRecyclerView()
        setupFilterAndMotionStrip()
        setupSwipeRefresh()
        setupImportFab()
        observeBooks()
        ensureStoragePermissionIfNeeded()

        handleIncomingViewIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingViewIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        updateMotionToggleUi(pop = false)
        if (!didAutoSync && prefs.isLoggedIn && prefs.autoSyncOnOpen) {
            didAutoSync = true
            runCloudSync(silent = true)
        }
    }

    private fun setupToolbar() {
        val motionCheck = { prefs.motionEnabled }
        M3eMotion.attachSpringPress(binding.btnSearchToggle, motionCheck, pressedScale = 0.90f)
        M3eMotion.attachSpringPress(binding.btnLayoutToggle, motionCheck, pressedScale = 0.90f)
        M3eMotion.attachSpringPress(binding.btnSync, motionCheck, pressedScale = 0.90f)

        binding.btnSearchToggle.setOnClickListener {
            isSearchOpen = !isSearchOpen
            if (isSearchOpen) {
                binding.titleContainer.visibility = View.GONE
                binding.etSearch.visibility = View.VISIBLE
                binding.etSearch.requestFocus()
                binding.btnSearchToggle.setImageResource(R.drawable.ic_close)
            } else {
                searchQuery = ""
                binding.etSearch.setText("")
                binding.etSearch.visibility = View.GONE
                binding.titleContainer.visibility = View.VISIBLE
                binding.btnSearchToggle.setImageResource(R.drawable.ic_search)
                applyFilter(resetStagger = true)
            }
            M3eMotion.springPop(binding.btnSearchToggle, prefs.motionEnabled)
        }

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                applyFilter(resetStagger = false)
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        updateLayoutToggleIcon()
        binding.btnLayoutToggle.setOnClickListener {
            isGridMode = !isGridMode
            prefs.libraryGridMode = isGridMode
            updateLayoutToggleIcon()
            M3eMotion.springPop(binding.btnLayoutToggle, prefs.motionEnabled)
            adapter.resetStagger()
            applyLayoutManager()
        }

        binding.btnSync.setOnClickListener {
            openAuthSync()
        }
        binding.btnSync.setOnLongClickListener {
            if (prefs.isLoggedIn) {
                runCloudSync(silent = false)
            } else {
                openAuthSync()
            }
            true
        }
    }

    private fun setupFilterAndMotionStrip() {
        val motionCheck = { prefs.motionEnabled }
        val chipPairs = listOf(
            ShelfFilter.ALL to binding.chipFilterAll,
            ShelfFilter.READING to binding.chipFilterReading,
            ShelfFilter.UNREAD to binding.chipFilterUnread,
            ShelfFilter.FINISHED to binding.chipFilterFinished
        )

        for ((filter, chip) in chipPairs) {
            M3eMotion.attachSpringPress(chip, motionCheck, pressedScale = 0.93f)
            chip.setOnClickListener {
                if (activeFilter != filter) {
                    activeFilter = filter
                    updateFilterChipsUi()
                    M3eMotion.springPop(chip, prefs.motionEnabled)
                    applyFilter(resetStagger = true)
                }
            }
        }
        updateFilterChipsUi()

        M3eMotion.attachSpringPress(binding.btnMotionToggle, motionCheck, pressedScale = 0.92f)
        binding.btnMotionToggle.setOnClickListener {
            val next = !prefs.motionEnabled
            prefs.motionEnabled = next
            updateMotionToggleUi(pop = true)
            Toast.makeText(
                this,
                if (next) R.string.library_motion_enabled_toast else R.string.library_motion_disabled_toast,
                Toast.LENGTH_SHORT
            ).show()
        }
        updateMotionToggleUi(pop = false)
    }

    private fun updateFilterChipsUi() {
        val activeTextColor = ContextCompat.getColor(this, R.color.m3e_on_primary_container)
        val inactiveTextColor = ContextCompat.getColor(this, R.color.m3e_on_surface_variant)

        val chipPairs = listOf(
            ShelfFilter.ALL to binding.chipFilterAll,
            ShelfFilter.READING to binding.chipFilterReading,
            ShelfFilter.UNREAD to binding.chipFilterUnread,
            ShelfFilter.FINISHED to binding.chipFilterFinished
        )
        for ((filter, chip) in chipPairs) {
            val selected = filter == activeFilter
            chip.setBackgroundResource(
                if (selected) R.drawable.bg_m3e_pill_active else R.drawable.bg_m3e_pill_inactive
            )
            chip.setTextColor(if (selected) activeTextColor else inactiveTextColor)
        }
    }

    private fun updateMotionToggleUi(pop: Boolean) {
        val enabled = prefs.motionEnabled
        val tintColor = ContextCompat.getColor(
            this,
            if (enabled) R.color.m3e_on_primary_container else R.color.m3e_on_surface_variant
        )

        binding.btnMotionToggle.setBackgroundResource(
            if (enabled) R.drawable.bg_m3e_pill_active else R.drawable.bg_m3e_pill_inactive
        )
        binding.tvMotionLabel.setText(
            if (enabled) R.string.library_motion_on else R.string.library_motion_off
        )
        binding.tvMotionLabel.setTextColor(tintColor)
        ImageViewCompat.setImageTintList(binding.ivMotionIcon, ColorStateList.valueOf(tintColor))

        binding.rvBooks.itemAnimator = if (enabled) DefaultItemAnimator() else null

        if (pop && enabled) {
            M3eMotion.springPop(binding.btnMotionToggle, true)
        } else if (!enabled) {
            binding.btnMotionToggle.scaleX = 1f
            binding.btnMotionToggle.scaleY = 1f
        }
    }

    private fun updateLayoutToggleIcon() {
        binding.btnLayoutToggle.setImageResource(
            if (isGridMode) R.drawable.ic_list else R.drawable.ic_grid
        )
    }

    private fun setupRecyclerView() {
        adapter = BookshelfAdapter(
            isGrid = { isGridMode },
            isMotionEnabled = { prefs.motionEnabled },
            onClick = { book -> onBookClicked(book) },
            onLongClick = { book -> showBookContextMenu(book) },
            onBindCover = { book, imageView, placeholderTv ->
                bindBookCover(book, imageView, placeholderTv)
            }
        )
        applyLayoutManager()
        binding.rvBooks.adapter = adapter
    }

    private fun applyLayoutManager() {
        binding.rvBooks.layoutManager = if (isGridMode) {
            GridLayoutManager(this, 3)
        } else {
            LinearLayoutManager(this)
        }
        binding.rvBooks.adapter = adapter
    }

    private fun setupSwipeRefresh() {
        binding.swipeRefresh.setColorSchemeResources(R.color.m3e_primary, R.color.m3e_tertiary)
        binding.swipeRefresh.setProgressBackgroundColorSchemeResource(R.color.m3e_surface_container_low)
        binding.swipeRefresh.setOnRefreshListener {
            if (!prefs.isLoggedIn && !prefs.kosyncEnabled) {
                binding.swipeRefresh.isRefreshing = false
                Toast.makeText(this, "请先点击右上角同步图标登录 Readest 账号", Toast.LENGTH_SHORT).show()
                openAuthSync()
            } else {
                runCloudSync(silent = false)
            }
        }
    }

    private fun setupImportFab() {
        M3eMotion.attachSpringPress(binding.fabImport, { prefs.motionEnabled }, pressedScale = 0.94f)
        binding.fabImport.setOnClickListener {
            val options = arrayOf(
                getString(R.string.import_from_local_picker),
                getString(R.string.import_from_saf)
            )
            AlertDialog.Builder(this)
                .setTitle(R.string.import_local_file)
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> {
                            val intent = Intent(this, LocalFilePickerActivity::class.java)
                            @Suppress("DEPRECATION")
                            startActivityForResult(intent, REQ_LOCAL_PICKER)
                            if (!prefs.motionEnabled) {
                                @Suppress("DEPRECATION")
                                overridePendingTransition(0, 0)
                            }
                        }
                        1 -> openSafDocumentPicker()
                    }
                }
                .show()
        }
    }

    private fun openAuthSync() {
        startActivity(Intent(this, AuthSyncActivity::class.java))
        if (!prefs.motionEnabled) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun openSafDocumentPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "application/epub+zip",
                    "application/pdf",
                    "text/plain",
                    "application/x-cbz",
                    "application/zip",
                    "application/x-fictionbook+xml",
                    "application/octet-stream"
                )
            )
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_SAF_PICKER)
        } catch (_: Throwable) {
            Toast.makeText(this, "系统文件选择器不可用，请使用本机目录导入", Toast.LENGTH_SHORT).show()
        }
    }

    private fun observeBooks() {
        lifecycleScope.launch {
            db.bookDao().observeActiveBooks().collectLatest { books ->
                val wasEmpty = allBooks.isEmpty()
                allBooks = books
                applyFilter(resetStagger = wasEmpty && books.isNotEmpty())
            }
        }
    }

    private fun applyFilter(resetStagger: Boolean = false) {
        val statusFiltered = when (activeFilter) {
            ShelfFilter.ALL -> allBooks
            ShelfFilter.READING -> allBooks.filter {
                it.readingStatus == "reading" ||
                    (it.readingStatus != "finished" && it.progressFraction > 0.005f)
            }
            ShelfFilter.UNREAD -> allBooks.filter {
                it.readingStatus == "unread" && it.progressFraction <= 0.005f
            }
            ShelfFilter.FINISHED -> allBooks.filter { it.readingStatus == "finished" }
        }

        val q = searchQuery.lowercase(Locale.ROOT)
        val filtered = if (q.isEmpty()) {
            statusFiltered
        } else {
            statusFiltered.filter {
                it.title.lowercase(Locale.ROOT).contains(q) ||
                    it.author.lowercase(Locale.ROOT).contains(q) ||
                    it.format.lowercase(Locale.ROOT).contains(q)
            }
        }

        binding.tvBookCount.text = getString(R.string.library_book_count, filtered.size)
        adapter.submitList(filtered, resetStagger = resetStagger)

        val isEmpty = filtered.isEmpty()
        binding.emptyState.visibility = if (isEmpty) View.VISIBLE else View.GONE
        if (isEmpty) {
            val hasLibraryBooks = allBooks.isNotEmpty()
            binding.tvEmptyTitle.setText(
                if (hasLibraryBooks) R.string.library_empty_filter_title else R.string.library_empty_title
            )
            binding.tvEmptySubtitle.setText(
                if (hasLibraryBooks) R.string.library_empty_filter_subtitle else R.string.library_empty_subtitle
            )
        }
    }

    private fun bindBookCover(book: BookEntity, ivCover: ImageView, tvPlaceholder: TextView) {
        val coverPath = book.localCoverPath
        ivCover.tag = book.bookHash
        ivCover.setImageDrawable(null)
        tvPlaceholder.text = book.title
        tvPlaceholder.visibility = View.VISIBLE

        if (!coverPath.isNullOrBlank()) {
            val cacheKey = "cover_${book.bookHash}"
            val cached = BitmapPoolCache.get(cacheKey)
            if (cached != null) {
                ivCover.setImageBitmap(cached)
                tvPlaceholder.visibility = View.GONE
                return
            }

            lifecycleScope.launch {
                val bmp = withContext(Mt6752Executors.ioDispatcher) {
                    BitmapPoolCache.decodeSampledFile(File(coverPath), 240, 360, preferRgb565 = true)
                        ?.also { BitmapPoolCache.put(cacheKey, it) }
                }
                if (bmp != null && !bmp.isRecycled && ivCover.tag == book.bookHash) {
                    ivCover.setImageBitmap(bmp)
                    tvPlaceholder.visibility = View.GONE
                }
            }
        } else if (prefs.isLoggedIn && !book.coverHash.isNullOrBlank() && pendingCoverDownloads.add(book.bookHash)) {
            // Lazily pull cover thumbnail from Readest cloud storage
            lifecycleScope.launch {
                try {
                    val file = syncManager.downloadBookCover(book).getOrNull()
                    if (file != null && file.exists()) {
                        val bmp = withContext(Mt6752Executors.ioDispatcher) {
                            BitmapPoolCache.decodeSampledFile(file, 240, 360, preferRgb565 = true)
                                ?.also { BitmapPoolCache.put("cover_${book.bookHash}", it) }
                        }
                        if (bmp != null && !bmp.isRecycled && ivCover.tag == book.bookHash) {
                            ivCover.setImageBitmap(bmp)
                            tvPlaceholder.visibility = View.GONE
                        }
                    }
                } finally {
                    pendingCoverDownloads.remove(book.bookHash)
                }
            }
        }
    }

    private fun onBookClicked(book: BookEntity) {
        if (book.isDownloaded) {
            openReader(book.bookHash)
            return
        }

        // Cloud-only book: download with progress dialog then open immediately
        val progressView = LayoutInflater.from(this).inflate(android.R.layout.simple_list_item_1, null)
        val statusTv = progressView.findViewById<TextView>(android.R.id.text1).apply {
            text = "${getString(R.string.downloading_book)}\n《${book.title}》"
            textSize = 14f
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("云端下载")
            .setView(progressView)
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            val res = syncManager.downloadBookFile(book) { done, total ->
                runOnUiThread {
                    val pctText = if (total > 0L) {
                        val pct = ((done * 100L) / total).coerceIn(0L, 100L)
                        "$pct% (${formatMb(done)} / ${formatMb(total)})"
                    } else {
                        formatMb(done)
                    }
                    statusTv.text = "正在下载《${book.title}》\n$pctText"
                }
            }
            dlg.dismiss()
            if (res.isSuccess) {
                openReader(book.bookHash)
            } else {
                Toast.makeText(
                    this@LibraryActivity,
                    "下载失败：${res.exceptionOrNull()?.message ?: "请检查网络或重新同步"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showBookContextMenu(book: BookEntity) {
        val markLabel = if (book.readingStatus == "finished") {
            getString(R.string.book_action_mark_reading)
        } else {
            getString(R.string.book_action_mark_finished)
        }
        val items = arrayOf(
            markLabel,
            getString(R.string.book_action_upload),
            getString(R.string.book_action_delete)
        )

        AlertDialog.Builder(this)
            .setTitle(book.title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> toggleBookFinishedStatus(book)
                    1 -> uploadBookToCloud(book)
                    2 -> confirmDeleteBook(book)
                }
            }
            .show()
    }

    private fun toggleBookFinishedStatus(book: BookEntity) {
        lifecycleScope.launch {
            val now = System.currentTimeMillis()
            val newStatus = if (book.readingStatus == "finished") "reading" else "finished"
            val cur = if (newStatus == "finished") book.progressTotal.coerceAtLeast(1000) else book.progressCurrent
            val total = book.progressTotal.coerceAtLeast(1000)
            withContext(Mt6752Executors.ioDispatcher) {
                db.bookDao().updateProgress(book.bookHash, cur, total, newStatus, now)
            }
            if (prefs.isLoggedIn) {
                runCloudSync(silent = true)
            }
        }
    }

    private fun uploadBookToCloud(book: BookEntity) {
        if (!prefs.isLoggedIn) {
            Toast.makeText(this, "请先登录 Readest 云端账号", Toast.LENGTH_SHORT).show()
            return
        }
        if (!book.isDownloaded) {
            Toast.makeText(this, "书籍文件仅在云端，无需上传", Toast.LENGTH_SHORT).show()
            return
        }
        showBanner(getString(R.string.uploading_book))
        lifecycleScope.launch {
            val res = syncManager.uploadBookFile(book)
            if (res.isSuccess) {
                showBanner("已上传《${book.title}》到 Readest 云端")
                syncManager.syncAll()
            } else {
                showBanner("上传失败：${res.exceptionOrNull()?.message ?: "网络错误"}")
            }
        }
    }

    private fun confirmDeleteBook(book: BookEntity) {
        AlertDialog.Builder(this)
            .setTitle(R.string.book_action_delete)
            .setMessage(getString(R.string.delete_book_confirm, book.title))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    val now = System.currentTimeMillis()
                    withContext(Mt6752Executors.ioDispatcher) {
                        db.bookDao().softDelete(book.bookHash, now, now)
                        book.localFilePath?.let { path ->
                            runCatching { File(path).delete() }
                        }
                    }
                    if (prefs.isLoggedIn) {
                        syncManager.syncAll()
                    }
                }
            }
            .show()
    }

    private fun runCloudSync(silent: Boolean) {
        if (!silent) {
            binding.swipeRefresh.isRefreshing = true
            showBanner("正在与 Readest 云端同步书库与进度…")
        }
        lifecycleScope.launch {
            val report = syncManager.syncAll()
            binding.swipeRefresh.isRefreshing = false
            if (report.error != null) {
                if (!silent) {
                    showBanner("同步失败：${report.error}")
                }
            } else {
                val summary = "同步完成：书籍 ↓${report.booksPulled}/↑${report.booksPushed} · " +
                    "进度 ↓${report.configsPulled}/↑${report.configsPushed}"
                showBanner(summary)
            }
        }
    }

    private fun showBanner(text: String) {
        binding.tvSyncBanner.text = text
        M3eMotion.setFloatingBarVisible(
            binding.tvSyncBanner,
            visible = true,
            slideFromTop = true,
            enabled = prefs.motionEnabled
        )
        binding.tvSyncBanner.removeCallbacks(hideBannerRunnable)
        binding.tvSyncBanner.postDelayed(hideBannerRunnable, 4500L)
    }

    private val hideBannerRunnable = Runnable {
        M3eMotion.setFloatingBarVisible(
            binding.tvSyncBanner,
            visible = false,
            slideFromTop = true,
            enabled = prefs.motionEnabled
        )
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK || data == null) return

        when (requestCode) {
            REQ_LOCAL_PICKER -> {
                val path = data.getStringExtra(LocalFilePickerActivity.EXTRA_SELECTED_PATH) ?: return
                importLocalFile(File(path), openAfterImport = false)
            }
            REQ_SAF_PICKER -> {
                val uri = data.data ?: return
                importFromUri(uri, openAfterImport = false)
            }
        }
    }

    private fun handleIncomingViewIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
            importLocalFile(File(uri.path!!), openAfterImport = true)
        } else {
            importFromUri(uri, openAfterImport = true)
        }
    }

    private fun importLocalFile(file: File, openAfterImport: Boolean) {
        if (!file.exists()) {
            Toast.makeText(this, "文件不存在：${file.name}", Toast.LENGTH_SHORT).show()
            return
        }
        showBanner("${getString(R.string.importing_book)} ${file.name}")
        lifecycleScope.launch {
            val result = withContext(Mt6752Executors.ioDispatcher) {
                runCatching {
                    val entity = DocumentFactory.importBook(this@LibraryActivity, file, file.name)
                    db.bookDao().upsert(entity)
                    entity
                }
            }
            val imported = result.getOrNull()
            if (imported != null) {
                showBanner("已导入《${imported.title}》")
                if (prefs.isLoggedIn && prefs.uploadBooksToCloud) {
                    launch {
                        syncManager.uploadBookFile(imported)
                        syncManager.syncAll()
                    }
                }
                if (openAfterImport) {
                    openReader(imported.bookHash)
                }
            } else {
                Toast.makeText(
                    this@LibraryActivity,
                    "导入失败：${result.exceptionOrNull()?.message ?: "不支持的文件格式"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun importFromUri(uri: Uri, openAfterImport: Boolean) {
        val displayName = queryDisplayName(uri)
        showBanner("${getString(R.string.importing_book)} ${displayName.orEmpty()}")
        lifecycleScope.launch {
            val result = withContext(Mt6752Executors.ioDispatcher) {
                runCatching {
                    val entity = DocumentFactory.importFromUri(this@LibraryActivity, uri, displayName)
                    db.bookDao().upsert(entity)
                    entity
                }
            }
            val imported = result.getOrNull()
            if (imported != null) {
                showBanner("已导入《${imported.title}》")
                if (prefs.isLoggedIn && prefs.uploadBooksToCloud) {
                    launch {
                        syncManager.uploadBookFile(imported)
                        syncManager.syncAll()
                    }
                }
                if (openAfterImport) {
                    openReader(imported.bookHash)
                }
            } else {
                Toast.makeText(
                    this@LibraryActivity,
                    "导入失败：${result.exceptionOrNull()?.message ?: "无法读取所选文件"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Throwable) {
            uri.lastPathSegment
        }
    }

    private fun openReader(bookHash: String) {
        startActivity(
            Intent(this, ReaderActivity::class.java).apply {
                putExtra(ReaderActivity.EXTRA_BOOK_HASH, bookHash)
            }
        )
        if (!prefs.motionEnabled) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun ensureStoragePermissionIfNeeded() {
        // Android 5.1 (API 22) grants storage permission at install time; API 23..32 needs runtime check
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.M..Build.VERSION_CODES.S_V2) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),
                    REQ_STORAGE_PERM
                )
            }
        }
    }

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f))

    // --- Bookshelf Adapter ---

    private class BookshelfAdapter(
        private val isGrid: () -> Boolean,
        private val isMotionEnabled: () -> Boolean,
        private val onClick: (BookEntity) -> Unit,
        private val onLongClick: (BookEntity) -> Unit,
        private val onBindCover: (BookEntity, ImageView, TextView) -> Unit
    ) : RecyclerView.Adapter<BookshelfAdapter.VH>() {

        private var items: List<BookEntity> = emptyList()
        private val animatedPositions = HashSet<Int>()
        private var staggerBatchActive: Boolean = true

        fun resetStagger() {
            animatedPositions.clear()
            staggerBatchActive = true
        }

        fun submitList(list: List<BookEntity>, resetStagger: Boolean = false) {
            if (resetStagger || (items.isEmpty() && list.isNotEmpty())) {
                animatedPositions.clear()
                staggerBatchActive = true
            } else {
                staggerBatchActive = false
            }
            items = list
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int = if (isGrid()) VIEW_GRID else VIEW_LIST

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val layoutId = if (viewType == VIEW_GRID) R.layout.item_book_grid else R.layout.item_book_list
            val v = LayoutInflater.from(parent.context).inflate(layoutId, parent, false)
            M3eMotion.attachSpringPress(v, isMotionEnabled, pressedScale = 0.96f)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val book = items[position]
            holder.tvTitle.text = book.title
            holder.tvFormatBadge.text = book.format.uppercase(Locale.ROOT)

            val pct = (book.progressFraction * 100f).toInt().coerceIn(0, 100)
            holder.pbProgress.progress = pct
            holder.ivCloudBadge.visibility = if (book.isDownloaded) View.GONE else View.VISIBLE

            holder.tvMeta?.text = buildString {
                if (book.author.isNotBlank()) append(book.author).append(" · ")
                append("$pct%")
            }
            holder.tvAuthor?.text = book.author.ifBlank { "未知作者" }
            holder.tvPercent?.text = "$pct%"

            onBindCover(book, holder.ivCover, holder.tvCoverPlaceholder)

            holder.itemView.setOnClickListener { onClick(book) }
            holder.itemView.setOnLongClickListener {
                onLongClick(book)
                true
            }

            if (staggerBatchActive && isMotionEnabled() && position < 10 && animatedPositions.add(position)) {
                M3eMotion.staggerEnter(holder.itemView, position, true)
            } else {
                holder.itemView.animate().cancel()
                holder.itemView.alpha = 1f
                holder.itemView.translationY = 0f
                holder.itemView.scaleX = 1f
                holder.itemView.scaleY = 1f
            }
        }

        override fun onViewDetachedFromWindow(holder: VH) {
            super.onViewDetachedFromWindow(holder)
            holder.itemView.animate().cancel()
            holder.itemView.alpha = 1f
            holder.itemView.translationY = 0f
            holder.itemView.scaleX = 1f
            holder.itemView.scaleY = 1f
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val ivCover: ImageView = v.findViewById(R.id.ivCover)
            val tvCoverPlaceholder: TextView = v.findViewById(R.id.tvCoverPlaceholder)
            val tvTitle: TextView = v.findViewById(R.id.tvTitle)
            val tvFormatBadge: TextView = v.findViewById(R.id.tvFormatBadge)
            val ivCloudBadge: ImageView = v.findViewById(R.id.ivCloudBadge)
            val pbProgress: ProgressBar = v.findViewById(R.id.pbProgress)
            val tvMeta: TextView? = v.findViewById(R.id.tvMeta)
            val tvAuthor: TextView? = v.findViewById(R.id.tvAuthor)
            val tvPercent: TextView? = v.findViewById(R.id.tvPercent)
        }

        companion object {
            private const val VIEW_GRID = 1
            private const val VIEW_LIST = 2
        }
    }

    companion object {
        private const val REQ_LOCAL_PICKER = 3001
        private const val REQ_SAF_PICKER = 3002
        private const val REQ_STORAGE_PERM = 3003
    }
}
