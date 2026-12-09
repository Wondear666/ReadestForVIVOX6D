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
    private var selectedCategory: String? = null
    private var activeAuthorFolder: String? = null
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
        setupAuthorFolderBar()
        rebuildCategoryStrip()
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

    private fun setupAuthorFolderBar() {
        M3eMotion.attachSpringPress(binding.btnExitAuthorFolder, { prefs.motionEnabled }, 0.93f)
        binding.btnExitAuthorFolder.setOnClickListener {
            M3eMotion.springPop(it, prefs.motionEnabled, 0.93f)
            exitAuthorFolder()
        }
    }

    private fun enterAuthorFolder(authorKey: String) {
        activeAuthorFolder = authorKey
        applyFilter(resetStagger = true)
    }

    private fun exitAuthorFolder() {
        if (activeAuthorFolder != null) {
            activeAuthorFolder = null
            applyFilter(resetStagger = true)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (activeAuthorFolder != null) {
            exitAuthorFolder()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun setupRecyclerView() {
        adapter = BookshelfAdapter(
            isGrid = { isGridMode },
            isMotionEnabled = { prefs.motionEnabled },
            onBookClick = { book -> onBookClicked(book) },
            onBookLongClick = { book -> showBookContextMenu(book) },
            onFolderClick = { folder -> enterAuthorFolder(folder.authorKey) },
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
            refreshBookshelf()
        }
    }

    private fun refreshBookshelf() {
        binding.swipeRefresh.isRefreshing = true
        lifecycleScope.launch {
            val (removedCount, remainingCount) = withContext(Mt6752Executors.ioDispatcher) {
                val active = db.bookDao().getActiveBooks()
                val storageMounted =
                    android.os.Environment.getExternalStorageState() == android.os.Environment.MEDIA_MOUNTED
                var removed = 0
                val now = System.currentTimeMillis()

                for (book in active) {
                    val localPath = book.localFilePath
                    val sourcePath = prefs.getBookSourcePath(book.bookHash)

                    val localCopyMissing = !localPath.isNullOrBlank() && !File(localPath).exists()
                    val sourceDeleted = storageMounted &&
                        !sourcePath.isNullOrBlank() &&
                        !File(sourcePath).exists()

                    val shouldRemove = when {
                        sourceDeleted -> true
                        localCopyMissing && book.uploadedAt == null -> true
                        else -> false
                    }

                    if (shouldRemove) {
                        val internalRoot = filesDir.canonicalPath
                        localPath?.let { path ->
                            runCatching {
                                val f = File(path)
                                if (f.canonicalPath.startsWith(internalRoot)) f.delete()
                            }
                        }
                        book.localCoverPath?.let { runCatching { File(it).delete() } }
                        prefs.removeBookSourcePath(book.bookHash)
                        db.bookDao().softDelete(
                            hash = book.bookHash,
                            deletedAt = now,
                            updatedAt = maxOf(now, book.updatedAt + 1L)
                        )
                        removed++
                    }
                }
                removed to (active.size - removed).coerceAtLeast(0)
            }

            if (prefs.isLoggedIn || prefs.kosyncEnabled) {
                val report = syncManager.syncAll()
                binding.swipeRefresh.isRefreshing = false
                val msg = buildString {
                    append("书架已刷新")
                    if (removedCount > 0) append("，已移除 $removedCount 本缺失资源的书籍")
                    if (report.error == null) {
                        append(" · 云同步 ↓${report.booksPulled}/↑${report.booksPushed}")
                    }
                }
                showBanner(msg)
            } else {
                binding.swipeRefresh.isRefreshing = false
                val msg = if (removedCount > 0) {
                    "书架已刷新：已移除 $removedCount 本被删除资源的书籍"
                } else {
                    "书架已刷新：共 $remainingCount 本书籍，本地资源完整"
                }
                showBanner(msg)
            }
            rebuildCategoryStrip()
            applyFilter(resetStagger = false)
        }
    }

    private fun setupImportFab() {
        M3eMotion.attachSpringPress(binding.fabImport, { prefs.motionEnabled }, pressedScale = 0.94f)
        binding.fabImport.setOnClickListener {
            val options = arrayOf(
                "全机扫描并批量导入",
                getString(R.string.import_from_local_picker),
                getString(R.string.import_from_saf)
            )
            AlertDialog.Builder(this)
                .setTitle(R.string.import_local_file)
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> {
                            val intent = Intent(this, LocalFilePickerActivity::class.java)
                                .putExtra(LocalFilePickerActivity.EXTRA_MODE, LocalFilePickerActivity.MODE_BATCH_SCAN)
                            @Suppress("DEPRECATION")
                            startActivityForResult(intent, REQ_LOCAL_PICKER)
                            if (!prefs.motionEnabled) {
                                @Suppress("DEPRECATION")
                                overridePendingTransition(0, 0)
                            }
                        }
                        1 -> {
                            val intent = Intent(this, LocalFilePickerActivity::class.java)
                            @Suppress("DEPRECATION")
                            startActivityForResult(intent, REQ_LOCAL_PICKER)
                            if (!prefs.motionEnabled) {
                                @Suppress("DEPRECATION")
                                overridePendingTransition(0, 0)
                            }
                        }
                        2 -> openSafDocumentPicker()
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
                rebuildCategoryStrip()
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

        val categoryFiltered = when (val cat = selectedCategory) {
            null -> statusFiltered
            CATEGORY_UNGROUPED -> statusFiltered.filter { it.groupName.isNullOrBlank() }
            else -> statusFiltered.filter { it.groupName?.trim() == cat }
        }

        val q = searchQuery.lowercase(Locale.ROOT)
        val filtered = if (q.isEmpty()) {
            categoryFiltered
        } else {
            categoryFiltered.filter {
                it.title.lowercase(Locale.ROOT).contains(q) ||
                    it.author.lowercase(Locale.ROOT).contains(q) ||
                    (it.groupName?.lowercase(Locale.ROOT)?.contains(q) == true) ||
                    it.format.lowercase(Locale.ROOT).contains(q)
            }
        }

        val shelfItems: List<ShelfItem>
        if (prefs.groupByAuthor) {
            val folderKey = activeAuthorFolder
            if (folderKey != null) {
                // Inside 2nd-level author folder
                val folderBooks = filtered.filter { authorKeyOf(it) == folderKey }
                if (folderBooks.isEmpty()) {
                    activeAuthorFolder = null
                    binding.authorFolderBar.visibility = View.GONE
                    shelfItems = buildAuthorFolders(filtered)
                } else {
                    val displayAuthor = if (folderKey == AUTHOR_UNKNOWN) "未知作者" else folderKey
                    binding.tvAuthorFolderTitle.text = "$displayAuthor · 共 ${folderBooks.size} 本"
                    binding.authorFolderBar.visibility = View.VISIBLE
                    shelfItems = folderBooks.map { ShelfItem.BookItem(it) }
                }
            } else {
                // Top-level bookshelf: each author occupies 1 book slot as a folder card
                binding.authorFolderBar.visibility = View.GONE
                shelfItems = buildAuthorFolders(filtered)
            }
        } else {
            activeAuthorFolder = null
            binding.authorFolderBar.visibility = View.GONE
            shelfItems = filtered.map { ShelfItem.BookItem(it) }
        }

        binding.tvBookCount.text = if (prefs.groupByAuthor && activeAuthorFolder == null) {
            "${shelfItems.size} 位作者 · 共 ${filtered.size} 本"
        } else {
            getString(R.string.library_book_count, shelfItems.size)
        }
        adapter.submitList(shelfItems, resetStagger = resetStagger)

        val isEmpty = shelfItems.isEmpty()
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

    private fun authorKeyOf(book: BookEntity): String {
        val resolved = com.wdr.readestx6d.engine.AuthorParser.resolveAuthor(
            filenameOrTitle = book.originalFilename ?: book.title,
            metadataAuthor = book.author
        )
        return resolved.ifBlank { AUTHOR_UNKNOWN }
    }

    private fun buildAuthorFolders(books: List<BookEntity>): List<ShelfItem.AuthorFolderItem> {
        return books
            .groupBy { authorKeyOf(it) }
            .entries
            .map { (key, list) ->
                val sorted = list.sortedByDescending { it.updatedAt }
                val display = if (key == AUTHOR_UNKNOWN) "未知作者" else key
                ShelfItem.AuthorFolderItem(
                    authorKey = key,
                    displayName = display,
                    books = sorted
                )
            }
            .sortedWith(
                compareByDescending<ShelfItem.AuthorFolderItem> { it.books.size }
                    .thenByDescending { it.books.firstOrNull()?.updatedAt ?: 0L }
            )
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
            "移动到分类…",
            markLabel,
            getString(R.string.book_action_upload),
            getString(R.string.book_action_delete)
        )

        AlertDialog.Builder(this)
            .setTitle(book.title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showAssignCategoryDialog(book)
                    1 -> toggleBookFinishedStatus(book)
                    2 -> uploadBookToCloud(book)
                    3 -> confirmDeleteBook(book)
                }
            }
            .show()
    }

    private fun getAllCategoryNames(): List<String> {
        val fromBooks = allBooks.mapNotNull { it.groupName?.trim()?.takeIf { g -> g.isNotEmpty() } }
        return (prefs.customCategories + fromBooks).distinct()
    }

    private fun rebuildCategoryStrip() {
        val container = binding.categoryChipContainer
        container.removeAllViews()

        val categories = getAllCategoryNames()
        // If currently selected category was removed and no books hold it, reset to All
        if (selectedCategory != null &&
            selectedCategory != CATEGORY_UNGROUPED &&
            selectedCategory !in categories
        ) {
            selectedCategory = null
        }

        val motionCheck = { prefs.motionEnabled }

        // 1. Author folder grouping toggle pill (each author occupies 1 book slot, tap -> 2nd-level shelf)
        val groupByAuthor = prefs.groupByAuthor
        container.addView(
            createCategoryPill(
                label = if (groupByAuthor) "按作者分组 ✓" else "按作者分组",
                active = groupByAuthor,
                isAction = false,
                motionCheck = motionCheck,
                onClick = { view ->
                    M3eMotion.springPop(view, prefs.motionEnabled, 0.93f)
                    prefs.groupByAuthor = !prefs.groupByAuthor
                    activeAuthorFolder = null
                    rebuildCategoryStrip()
                    applyFilter(resetStagger = true)
                }
            )
        )

        // 2. All categories pill
        container.addView(
            createCategoryPill(
                label = "全部分类",
                active = selectedCategory == null,
                isAction = false,
                motionCheck = motionCheck,
                onClick = { view ->
                    M3eMotion.springPop(view, prefs.motionEnabled, 0.93f)
                    if (selectedCategory != null || activeAuthorFolder != null) {
                        selectedCategory = null
                        activeAuthorFolder = null
                        rebuildCategoryStrip()
                        applyFilter(resetStagger = true)
                    }
                }
            )
        )

        // 3. Custom category pills (tap to filter, long-press to rename/delete)
        val countsByCat = allBooks
            .mapNotNull { it.groupName?.trim()?.takeIf { g -> g.isNotEmpty() } }
            .groupingBy { it }
            .eachCount()

        for (cat in categories) {
            val count = countsByCat[cat] ?: 0
            val label = if (count > 0) "$cat · $count" else cat
            container.addView(
                createCategoryPill(
                    label = label,
                    active = selectedCategory == cat,
                    isAction = false,
                    motionCheck = motionCheck,
                    onClick = { view ->
                        M3eMotion.springPop(view, prefs.motionEnabled, 0.93f)
                        selectedCategory = if (selectedCategory == cat) null else cat
                        rebuildCategoryStrip()
                        applyFilter(resetStagger = true)
                    },
                    onLongClick = {
                        showCategoryManageDialog(cat)
                    }
                )
            )
        }

        // 4. Ungrouped pill when custom categories exist
        if (categories.isNotEmpty()) {
            val ungroupedCount = allBooks.count { it.groupName.isNullOrBlank() }
            val ungroupedLabel = if (ungroupedCount > 0) "未分组 · $ungroupedCount" else "未分组"
            container.addView(
                createCategoryPill(
                    label = ungroupedLabel,
                    active = selectedCategory == CATEGORY_UNGROUPED,
                    isAction = false,
                    motionCheck = motionCheck,
                    onClick = { view ->
                        M3eMotion.springPop(view, prefs.motionEnabled, 0.93f)
                        selectedCategory = if (selectedCategory == CATEGORY_UNGROUPED) null else CATEGORY_UNGROUPED
                        rebuildCategoryStrip()
                        applyFilter(resetStagger = true)
                    }
                )
            )
        }

        // 5. "+ 新建分类" pill
        container.addView(
            createCategoryPill(
                label = "+ 新建分类",
                active = false,
                isAction = true,
                motionCheck = motionCheck,
                onClick = { view ->
                    M3eMotion.springPop(view, prefs.motionEnabled, 0.93f)
                    showCreateCategoryDialog(assignToBook = null)
                }
            )
        )
    }

    private fun createCategoryPill(
        label: String,
        active: Boolean,
        isAction: Boolean,
        motionCheck: () -> Boolean,
        onClick: (View) -> Unit,
        onLongClick: (() -> Unit)? = null
    ): TextView {
        val density = resources.displayMetrics.density
        return TextView(this).apply {
            text = label
            textSize = 12f
            gravity = android.view.Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding((13 * density).toInt(), 0, (13 * density).toInt(), 0)
            setBackgroundResource(
                when {
                    active -> R.drawable.bg_m3e_pill_active
                    isAction -> R.drawable.bg_m3e_pill_surface
                    else -> R.drawable.bg_m3e_pill_inactive
                }
            )
            setTextColor(
                ContextCompat.getColor(
                    this@LibraryActivity,
                    when {
                        active -> R.color.m3e_on_primary_container
                        isAction -> R.color.m3e_primary
                        else -> R.color.m3e_on_surface_variant
                    }
                )
            )
            setTypeface(null, if (active || isAction) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                (32 * density).toInt()
            ).apply {
                marginEnd = (7 * density).toInt()
            }
            M3eMotion.attachSpringPress(this, motionCheck, pressedScale = 0.93f)
            setOnClickListener { onClick(it) }
            if (onLongClick != null) {
                setOnLongClickListener {
                    onLongClick()
                    true
                }
            }
        }
    }

    private fun showCreateCategoryDialog(assignToBook: BookEntity?) {
        val density = resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val input = android.widget.EditText(this).apply {
            hint = "例如：轻小说、技术书、待读"
            setSingleLine(true)
        }
        val wrap = android.widget.FrameLayout(this).apply {
            setPadding(padH, (12 * density).toInt(), padH, (4 * density).toInt())
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle(if (assignToBook != null) "新建分类并移入" else "新建自定义分类")
            .setView(wrap)
            .setPositiveButton("确定") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    Toast.makeText(this, "分类名称不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                prefs.addCustomCategory(name)
                if (assignToBook != null) {
                    assignBookToCategory(assignToBook, name)
                } else {
                    selectedCategory = name
                    rebuildCategoryStrip()
                    applyFilter(resetStagger = true)
                    Toast.makeText(this, "已创建分类「$name」，长按书籍可移入", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAssignCategoryDialog(book: BookEntity) {
        val categories = getAllCategoryNames()
        val options = ArrayList<String>(categories.size + 2)
        options.add("未分组（清除分类）")
        for (cat in categories) {
            val mark = if (book.groupName?.trim() == cat) " ✓" else ""
            options.add("$cat$mark")
        }
        options.add("+ 新建分类并移入…")

        AlertDialog.Builder(this)
            .setTitle("移动《${book.title}》到分类")
            .setItems(options.toTypedArray()) { _, which ->
                when {
                    which == 0 -> assignBookToCategory(book, null)
                    which <= categories.size -> assignBookToCategory(book, categories[which - 1])
                    else -> showCreateCategoryDialog(assignToBook = book)
                }
            }
            .show()
    }

    private fun assignBookToCategory(book: BookEntity, categoryName: String?) {
        lifecycleScope.launch {
            val now = System.currentTimeMillis()
            val clean = categoryName?.trim()?.takeIf { it.isNotEmpty() }
            val groupId = clean?.let { "grp_${com.wdr.readestx6d.engine.BookHash.md5Hex(it).take(12)}" }
            if (clean != null) {
                prefs.addCustomCategory(clean)
            }
            withContext(Mt6752Executors.ioDispatcher) {
                db.bookDao().updateGroup(book.bookHash, groupId, clean, now)
            }
            Toast.makeText(
                this@LibraryActivity,
                if (clean != null) "已移入「$clean」" else "已移出分类",
                Toast.LENGTH_SHORT
            ).show()
            if (prefs.isLoggedIn) {
                runCloudSync(silent = true)
            }
        }
    }

    private fun showCategoryManageDialog(categoryName: String) {
        val actions = arrayOf("重命名分类", "删除分类（仅解散分组，不删书）")
        AlertDialog.Builder(this)
            .setTitle("管理分类「$categoryName」")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> showRenameCategoryDialog(categoryName)
                    1 -> confirmDeleteCategory(categoryName)
                }
            }
            .show()
    }

    private fun showRenameCategoryDialog(oldName: String) {
        val density = resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val input = android.widget.EditText(this).apply {
            setText(oldName)
            setSelection(oldName.length)
            setSingleLine(true)
        }
        val wrap = android.widget.FrameLayout(this).apply {
            setPadding(padH, (12 * density).toInt(), padH, (4 * density).toInt())
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("重命名分类")
            .setView(wrap)
            .setPositiveButton("保存") { _, _ ->
                val newName = input.text?.toString()?.trim().orEmpty()
                if (newName.isEmpty() || newName == oldName) return@setPositiveButton
                lifecycleScope.launch {
                    val now = System.currentTimeMillis()
                    prefs.renameCustomCategory(oldName, newName)
                    withContext(Mt6752Executors.ioDispatcher) {
                        db.bookDao().renameGroup(oldName, newName, now)
                    }
                    if (selectedCategory == oldName) {
                        selectedCategory = newName
                    }
                    rebuildCategoryStrip()
                    applyFilter()
                    if (prefs.isLoggedIn) runCloudSync(silent = true)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDeleteCategory(categoryName: String) {
        AlertDialog.Builder(this)
            .setTitle("删除分类「$categoryName」？")
            .setMessage("该分类下的书籍将回到「未分组」，本地与云端书籍不会被删除。")
            .setPositiveButton("删除分类") { _, _ ->
                lifecycleScope.launch {
                    val now = System.currentTimeMillis()
                    prefs.removeCustomCategory(categoryName)
                    withContext(Mt6752Executors.ioDispatcher) {
                        db.bookDao().clearGroup(categoryName, now)
                    }
                    if (selectedCategory == categoryName) {
                        selectedCategory = null
                    }
                    rebuildCategoryStrip()
                    applyFilter()
                    if (prefs.isLoggedIn) runCloudSync(silent = true)
                }
            }
            .setNegativeButton("取消", null)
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
                        val internalRoot = filesDir.canonicalPath
                        book.localFilePath?.let { path ->
                            runCatching {
                                val f = File(path)
                                if (f.canonicalPath.startsWith(internalRoot)) f.delete()
                            }
                        }
                        book.localCoverPath?.let { runCatching { File(it).delete() } }
                        prefs.removeBookSourcePath(book.bookHash)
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
                val batchPaths = data.getStringArrayListExtra(LocalFilePickerActivity.EXTRA_SELECTED_PATHS)
                if (!batchPaths.isNullOrEmpty()) {
                    importBooksBatch(batchPaths)
                    return
                }
                val path = data.getStringExtra(LocalFilePickerActivity.EXTRA_SELECTED_PATH) ?: return
                importLocalFile(File(path), openAfterImport = false)
            }
            REQ_SAF_PICKER -> {
                val uri = data.data ?: return
                importFromUri(uri, openAfterImport = false)
            }
        }
    }

    private fun importBooksBatch(paths: List<String>) {
        val total = paths.size
        val statusTv = TextView(this).apply {
            text = "准备批量导入 $total 本电子书…"
            setPadding(48, 36, 48, 28)
            textSize = 14f
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("批量导入电子书")
            .setView(statusTv)
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            var added = 0
            var skipped = 0
            var failed = 0

            withContext(Mt6752Executors.ioDispatcher) {
                paths.forEachIndexed { idx, path ->
                    val file = File(path)
                    runOnUiThread {
                        statusTv.text = "正在导入 (${idx + 1}/$total)\n${file.name}"
                    }
                    if (!file.exists() || !file.canRead()) {
                        failed++
                        return@forEachIndexed
                    }
                    val ok = runCatching {
                        val hash = com.wdr.readestx6d.engine.BookHash.partialMd5(file)
                        val existing = db.bookDao().getByHash(hash)
                        if (existing != null && existing.deletedAt == null && existing.isDownloaded) {
                            if (prefs.getBookSourcePath(hash).isNullOrBlank()) {
                                prefs.setBookSourcePath(hash, file.absolutePath)
                            }
                            skipped++
                        } else {
                            val entity = DocumentFactory.importBook(this@LibraryActivity, file, file.name)
                            prefs.setBookSourcePath(entity.bookHash, file.absolutePath)
                            db.bookDao().upsert(entity)
                            added++
                        }
                    }
                    if (ok.isFailure) {
                        failed++
                    }
                }
            }

            dlg.dismiss()
            val summary = buildString {
                append("批量导入完成：新增 $added 本")
                if (skipped > 0) append("，跳过重复 $skipped 本")
                if (failed > 0) append("，失败 $failed 本")
            }
            showBanner(summary)
            if (added > 0 && prefs.isLoggedIn) {
                runCloudSync(silent = true)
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
                    prefs.setBookSourcePath(entity.bookHash, file.absolutePath)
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

    // --- Bookshelf Adapter (supports single BookItem & 1-slot AuthorFolderItem) ---

    private sealed class ShelfItem {
        data class BookItem(val book: BookEntity) : ShelfItem()
        data class AuthorFolderItem(
            val authorKey: String,
            val displayName: String,
            val books: List<BookEntity>
        ) : ShelfItem()
    }

    private class BookshelfAdapter(
        private val isGrid: () -> Boolean,
        private val isMotionEnabled: () -> Boolean,
        private val onBookClick: (BookEntity) -> Unit,
        private val onBookLongClick: (BookEntity) -> Unit,
        private val onFolderClick: (ShelfItem.AuthorFolderItem) -> Unit,
        private val onBindCover: (BookEntity, ImageView, TextView) -> Unit
    ) : RecyclerView.Adapter<BookshelfAdapter.VH>() {

        private var items: List<ShelfItem> = emptyList()
        private val animatedPositions = HashSet<Int>()
        private var staggerBatchActive: Boolean = true

        fun resetStagger() {
            animatedPositions.clear()
            staggerBatchActive = true
        }

        fun submitList(list: List<ShelfItem>, resetStagger: Boolean = false) {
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
            when (val item = items[position]) {
                is ShelfItem.BookItem -> {
                    val book = item.book
                    holder.tvTitle.text = book.title
                    holder.tvFormatBadge.text = book.format.uppercase(Locale.ROOT)
                    holder.tvFormatBadge.setBackgroundResource(R.drawable.bg_m3e_badge_tertiary)
                    holder.tvFormatBadge.setTextColor(
                        ContextCompat.getColor(holder.itemView.context, R.color.m3e_on_tertiary_container)
                    )

                    val pct = (book.progressFraction * 100f).toInt().coerceIn(0, 100)
                    holder.pbProgress.progress = pct
                    holder.ivCloudBadge.visibility = if (book.isDownloaded) View.GONE else View.VISIBLE

                    holder.tvMeta?.text = buildString {
                        val grp = book.groupName?.trim()
                        if (!grp.isNullOrEmpty()) append("[").append(grp).append("] ")
                        if (book.author.isNotBlank()) append(book.author).append(" · ")
                        append("$pct%")
                    }
                    holder.tvAuthor?.text = buildString {
                        val grp = book.groupName?.trim()
                        if (!grp.isNullOrEmpty()) append("[").append(grp).append("] ")
                        append(book.author.ifBlank { "未知作者" })
                    }
                    holder.tvPercent?.text = "$pct%"

                    onBindCover(book, holder.ivCover, holder.tvCoverPlaceholder)

                    holder.itemView.setOnClickListener { onBookClick(book) }
                    holder.itemView.setOnLongClickListener {
                        onBookLongClick(book)
                        true
                    }
                }

                is ShelfItem.AuthorFolderItem -> {
                    val leadBook = item.books.first()
                    val count = item.books.size
                    val avgPct = (item.books.map { it.progressFraction }.average() * 100.0)
                        .toInt()
                        .coerceIn(0, 100)

                    holder.tvTitle.text = item.displayName
                    holder.tvFormatBadge.text = "作者 · ${count}本"
                    holder.tvFormatBadge.setBackgroundResource(R.drawable.bg_m3e_pill_active)
                    holder.tvFormatBadge.setTextColor(
                        ContextCompat.getColor(holder.itemView.context, R.color.m3e_on_primary_container)
                    )
                    holder.pbProgress.progress = avgPct
                    holder.ivCloudBadge.visibility = View.GONE

                    holder.tvMeta?.text = "共 $count 本 · ${leadBook.title}"
                    holder.tvAuthor?.text = "共 $count 本 · 含《${leadBook.title}》"
                    holder.tvPercent?.text = "$avgPct%"

                    onBindCover(leadBook, holder.ivCover, holder.tvCoverPlaceholder)

                    holder.itemView.setOnClickListener { onFolderClick(item) }
                    holder.itemView.setOnLongClickListener(null)
                }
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
        private const val CATEGORY_UNGROUPED = "__ungrouped__"
        private const val AUTHOR_UNKNOWN = "__unknown_author__"
    }
}
