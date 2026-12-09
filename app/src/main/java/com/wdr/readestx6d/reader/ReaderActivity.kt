package com.wdr.readestx6d.reader

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.wdr.readestx6d.R
import com.wdr.readestx6d.ReadestApp
import com.wdr.readestx6d.data.ReaderTheme
import com.wdr.readestx6d.data.ReadingMode
import com.wdr.readestx6d.data.entity.BookConfigEntity
import com.wdr.readestx6d.data.entity.BookEntity
import com.wdr.readestx6d.data.entity.BookNoteEntity
import com.wdr.readestx6d.databinding.ActivityReaderBinding
import com.wdr.readestx6d.engine.BookDocument
import com.wdr.readestx6d.engine.BookFormat
import com.wdr.readestx6d.engine.ChapterContent
import com.wdr.readestx6d.engine.ChapterInfo
import com.wdr.readestx6d.engine.ContentBlock
import com.wdr.readestx6d.engine.ContentKind
import com.wdr.readestx6d.engine.DocumentFactory
import com.wdr.readestx6d.engine.EpubCfi
import com.wdr.readestx6d.engine.HeadingBlock
import com.wdr.readestx6d.engine.ImageBlock
import com.wdr.readestx6d.engine.ParagraphBlock
import com.wdr.readestx6d.perf.BitmapPoolCache
import com.wdr.readestx6d.perf.Mt6752Executors
import com.wdr.readestx6d.ui.LocalFilePickerActivity
import com.wdr.readestx6d.ui.M3eMotion
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID

class ReaderActivity : AppCompatActivity() {

    private lateinit var binding: ActivityReaderBinding
    private val app by lazy { ReadestApp.instance }
    private val db by lazy { app.database }
    private val prefs by lazy { app.prefs }
    private val syncManager by lazy { app.syncManager }

    private var bookHash: String = ""
    private var book: BookEntity? = null
    private var bookConfig: BookConfigEntity? = null
    private var document: BookDocument? = null

    // Reading state
    private var currentChapterIndex: Int = 0
    private var currentPageIndex: Int = 0
    private var currentCharOffset: Int = 0
    private var currentChapterContent: ChapterContent? = null
    private var currentPages: List<RenderedPage> = emptyList()
    private val pageCache = object : LinkedHashMap<Int, List<RenderedPage>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<RenderedPage>>?): Boolean = size > 5
    }
    private val chapterContentCache = object : LinkedHashMap<Int, ChapterContent>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ChapterContent>?): Boolean = size > 5
    }

    private var allNotes: List<BookNoteEntity> = emptyList()
    private var hudVisible: Boolean = false
    private var isOpening: Boolean = false
    private var viewportWidth: Int = 0
    private var viewportHeight: Int = 0

    private var saveProgressJob: Job? = null
    private var preloadJob: Job? = null
    private var loadChapterJob: Job? = null
    private var currentTypeface: Typeface = Typeface.SERIF

    private lateinit var tocAdapter: TocAdapter
    private lateinit var notesAdapter: NotesAdapter
    private lateinit var scrollAdapter: ScrollBlockAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)

        bookHash = intent.getStringExtra(EXTRA_BOOK_HASH).orEmpty()
        if (bookHash.isBlank()) {
            finish()
            return
        }

        loadTypeface()
        setupViews()
        applyStatusBarInsets()
        applyReaderTheme(prefs.readerTheme)
        updateSystemBars(showBars = false)
        observeNotes()
        openBook()
    }

    private fun setupViews() {
        binding.bookPageView.motionEnabled = prefs.motionEnabled
        binding.bookPageView.onNextPageRequested = { turnNextPage(animate = true) }
        binding.bookPageView.onPrevPageRequested = { turnPrevPage(animate = true) }
        binding.bookPageView.onDragNextCompleted = { turnNextPage(animate = false) }
        binding.bookPageView.onDragPrevCompleted = { turnPrevPage(animate = false) }
        binding.bookPageView.onCenterTap = { toggleHud() }
        binding.bookPageView.onTextLongPressed = { start, end, text ->
            showHighlightDialog(start, end, text)
        }
        binding.bookPageView.onImageNeeded = { key, reqW, reqH ->
            loadInlineImageAsync(key, reqW, reqH)
        }
        binding.bookPageView.onViewportChanged = { w, h ->
            if (w != viewportWidth || h != viewportHeight) {
                viewportWidth = w
                viewportHeight = h
                pageCache.clear()
                if (document != null && document?.contentKind == ContentKind.REFLOWABLE_TEXT &&
                    prefs.readingMode == ReadingMode.PAGINATED
                ) {
                    loadAndDisplayChapter(currentChapterIndex, targetCharOffset = currentCharOffset)
                }
            }
        }

        // Scroll mode RecyclerView
        scrollAdapter = ScrollBlockAdapter(
            onTap = { toggleHud() },
            onLongPress = { start, end, text -> showHighlightDialog(start, end, text) },
            onLoadImage = { key, imageView ->
                lifecycleScope.launch {
                    val reqW = (resources.displayMetrics.widthPixels - dpToPx(prefs.marginHorizontalDp * 2)).coerceAtLeast(200)
                    val bmp = withContext(Mt6752Executors.ioDispatcher) {
                        document?.loadImage(key, reqW, reqW)
                    }
                    if (bmp != null && !bmp.isRecycled && imageView.tag == key) {
                        imageView.setImageBitmap(bmp)
                    }
                }
            }
        )
        binding.rvScrollReader.layoutManager = LinearLayoutManager(this)
        binding.rvScrollReader.adapter = scrollAdapter

        // Top HUD actions
        binding.btnBack.setOnClickListener { finish() }
        binding.btnSearch.setOnClickListener {
            setHudVisible(false)
            showSearchDialog()
        }
        binding.btnBookmark.setOnClickListener { toggleBookmark() }
        binding.btnSyncNow.setOnClickListener { triggerManualSync() }
        binding.btnDrawer.setOnClickListener {
            setHudVisible(false)
            binding.drawerLayout.openDrawer(GravityCompat.START)
        }

        // Bottom HUD actions
        binding.btnPrevChapter.setOnClickListener { jumpToChapter(currentChapterIndex - 1, 0) }
        binding.btnNextChapter.setOnClickListener { jumpToChapter(currentChapterIndex + 1, 0) }
        binding.btnQuickToc.setOnClickListener {
            setHudVisible(false)
            showDrawerTab(showToc = true)
            binding.drawerLayout.openDrawer(GravityCompat.START)
        }
        binding.btnQuickTheme.setOnClickListener {
            M3eMotion.springPop(binding.btnQuickTheme, prefs.motionEnabled)
            cycleTheme()
        }
        binding.btnSettings.setOnClickListener {
            setHudVisible(false)
            showSettingsSheet()
        }

        // Attach M3E tactile spring press feedback to HUD controls
        val motionCheck = { prefs.motionEnabled }
        listOf<View>(
            binding.btnBack,
            binding.btnSearch,
            binding.btnBookmark,
            binding.btnSyncNow,
            binding.btnDrawer,
            binding.btnPrevChapter,
            binding.btnNextChapter,
            binding.btnQuickToc,
            binding.btnQuickTheme,
            binding.btnSettings
        ).forEach { M3eMotion.attachSpringPress(it, motionCheck) }

        binding.seekProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val doc = document ?: return
                val total = doc.chapters.size.coerceAtLeast(1)
                val targetCh = progress.coerceIn(0, total - 1)
                val chTitle = doc.chapters.getOrNull(targetCh)?.title ?: "第 ${targetCh + 1} 章"
                binding.tvChapterProgress.text = "${targetCh + 1}/$total · $chTitle"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val target = seekBar?.progress ?: return
                jumpToChapter(target, 0)
            }
        })

        // Drawer tabs & lists
        tocAdapter = TocAdapter { chapter ->
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            jumpToChapter(chapter.index, 0)
        }
        binding.rvToc.layoutManager = LinearLayoutManager(this)
        binding.rvToc.adapter = tocAdapter

        notesAdapter = NotesAdapter(
            onClick = { note ->
                binding.drawerLayout.closeDrawer(GravityCompat.START)
                jumpToChapter(note.chapterIndex, note.startOffset)
            },
            onLongClick = { note ->
                confirmDeleteNote(note)
            }
        )
        binding.rvNotes.layoutManager = LinearLayoutManager(this)
        binding.rvNotes.adapter = notesAdapter

        binding.drawerLayout.setScrimColor(0x55000000)
        binding.tabToc.setOnClickListener {
            M3eMotion.springPop(it, prefs.motionEnabled, 0.94f)
            showDrawerTab(showToc = true)
        }
        binding.tabNotes.setOnClickListener {
            M3eMotion.springPop(it, prefs.motionEnabled, 0.94f)
            showDrawerTab(showToc = false)
        }
        M3eMotion.attachSpringPress(binding.tabToc, { prefs.motionEnabled }, 0.95f)
        M3eMotion.attachSpringPress(binding.tabNotes, { prefs.motionEnabled }, 0.95f)
        showDrawerTab(showToc = true)
    }

    private fun openBook() {
        if (isOpening) return
        isOpening = true
        binding.loadingOverlay.visibility = View.VISIBLE

        lifecycleScope.launch {
            val loaded = withContext(Mt6752Executors.ioDispatcher) {
                val b = db.bookDao().getByHash(bookHash) ?: return@withContext null
                val filePath = b.localFilePath ?: return@withContext null
                val file = File(filePath)
                if (!file.exists()) return@withContext null
                val fmt = BookFormat.fromExtension(b.format)
                    ?: BookFormat.fromExtension(file.extension)
                    ?: BookFormat.EPUB
                val cfg = db.bookConfigDao().getByHash(bookHash)
                val doc = DocumentFactory.openDocument(file, fmt)
                Triple(b, cfg, doc)
            }

            isOpening = false
            if (loaded == null) {
                binding.loadingOverlay.visibility = View.GONE
                Toast.makeText(this@ReaderActivity, "无法打开书籍文件，请确认文件已下载", Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }

            book = loaded.first
            bookConfig = loaded.second
            document = loaded.third

            val resolvedTitle = book?.title?.ifBlank { loaded.third.title } ?: loaded.third.title
            binding.tvBookTitle.text = resolvedTitle
            binding.tvDrawerBookTitle.text = resolvedTitle
            tocAdapter.submitList(loaded.third.chapters, 0)
            binding.seekProgress.max = (loaded.third.chapters.size - 1).coerceAtLeast(0)

            // Resolve initial position (supports both local offsets & synced Readest EPUB CFI)
            val (initChapter, initOffset) = resolveInitialPosition(loaded.second, loaded.third)
            currentChapterIndex = initChapter
            currentCharOffset = initOffset

            updateReadingModeVisibility()

            // Wait for BookPageView layout if viewport not measured yet
            binding.bookPageView.post {
                viewportWidth = binding.bookPageView.width.coerceAtLeast(resources.displayMetrics.widthPixels)
                viewportHeight = binding.bookPageView.height.coerceAtLeast(resources.displayMetrics.heightPixels)
                loadAndDisplayChapter(currentChapterIndex, targetCharOffset = currentCharOffset)
            }
        }
    }

    private fun resolveInitialPosition(cfg: BookConfigEntity?, doc: BookDocument): Pair<Int, Int> {
        if (cfg == null) return 0 to 0
        val maxIdx = (doc.chapters.size - 1).coerceAtLeast(0)

        if (doc.contentKind == ContentKind.FIXED_IMAGE_PAGES) {
            val page = if (cfg.pdfPage > 0) cfg.pdfPage else cfg.chapterIndex
            return page.coerceIn(0, maxIdx) to 0
        }

        val parsedCfi = EpubCfi.parse(cfg.location)
        val serverNewer = cfg.serverUpdatedAt != null && cfg.serverUpdatedAt >= cfg.updatedAt
        if (parsedCfi != null && (serverNewer || (cfg.chapterIndex == 0 && cfg.charOffset == 0))) {
            return parsedCfi.spineIndex.coerceIn(0, maxIdx) to parsedCfi.charOffset.coerceAtLeast(0)
        }
        return cfg.chapterIndex.coerceIn(0, maxIdx) to cfg.charOffset.coerceAtLeast(0)
    }

    private fun observeNotes() {
        lifecycleScope.launch {
            db.bookNoteDao().observeNotesForBook(bookHash).collectLatest { notes ->
                allNotes = notes
                notesAdapter.submitList(notes)
                updateBookmarkIcon()
                if (binding.rvNotes.visibility == View.VISIBLE || binding.tvNotesEmpty.visibility == View.VISIBLE) {
                    binding.rvNotes.visibility = if (notes.isEmpty()) View.GONE else View.VISIBLE
                    binding.tvNotesEmpty.visibility = if (notes.isEmpty()) View.VISIBLE else View.GONE
                }
                val chNotes = notes.filter { it.chapterIndex == currentChapterIndex }
                binding.bookPageView.updateNotes(chNotes)
                if (prefs.readingMode == ReadingMode.SCROLLED) {
                    scrollAdapter.updateNotes(chNotes)
                }
            }
        }
    }

    private fun loadAndDisplayChapter(
        chapterIndex: Int,
        targetCharOffset: Int = 0,
        goToLastPage: Boolean = false
    ) {
        val doc = document ?: return
        val totalChapters = doc.chapters.size
        if (totalChapters == 0) {
            binding.loadingOverlay.visibility = View.GONE
            return
        }
        val safeIdx = chapterIndex.coerceIn(0, totalChapters - 1)
        loadChapterJob?.cancel()
        loadChapterJob = lifecycleScope.launch {
            binding.loadingOverlay.visibility = View.VISIBLE

            if (doc.contentKind == ContentKind.FIXED_IMAGE_PAGES) {
                displayFixedPage(doc, safeIdx)
                binding.loadingOverlay.visibility = View.GONE
                return@launch
            }

            val content = getOrLoadChapterContent(doc, safeIdx)
            currentChapterIndex = safeIdx
            currentChapterContent = content
            tocAdapter.submitList(doc.chapters, safeIdx)

            if (prefs.readingMode == ReadingMode.SCROLLED) {
                currentCharOffset = targetCharOffset
                val chNotes = allNotes.filter { it.chapterIndex == safeIdx }
                scrollAdapter.submitChapter(content, buildPageMetrics(), prefs.readerTheme, chNotes)
                binding.rvScrollReader.scrollToPosition(0)
                binding.loadingOverlay.visibility = View.GONE
                updateHudProgress()
                scheduleProgressSave()
                return@launch
            }

            // Paginated mode on MT6752 layoutDispatcher
            val metrics = buildPageMetrics()
            val pages = pageCache[safeIdx] ?: withContext(Mt6752Executors.layoutDispatcher) {
                PagePaginator.paginate(content, metrics)
            }.also { pageCache[safeIdx] = it }

            currentPages = pages
            currentPageIndex = when {
                goToLastPage -> pages.lastIndex.coerceAtLeast(0)
                else -> PagePaginator.findPageForOffset(pages, targetCharOffset)
            }
            renderCurrentPaginatedPage()
            binding.loadingOverlay.visibility = View.GONE

            // Preload adjacent chapters off the UI thread so transitions feel instant
            preloadAdjacentChapters(doc, safeIdx, metrics)
        }
    }

    private suspend fun displayFixedPage(doc: BookDocument, pageIdx: Int) {
        currentChapterIndex = pageIdx
        currentPageIndex = 0
        currentCharOffset = 0
        val reqW = viewportWidth.coerceAtLeast(resources.displayMetrics.widthPixels)
        val reqH = viewportHeight.coerceAtLeast(resources.displayMetrics.heightPixels)

        val curBmp = loadFixedPageBitmap(doc, pageIdx, reqW, reqH)
        val prevBmp = if (pageIdx > 0) loadFixedPageBitmap(doc, pageIdx - 1, reqW, reqH) else null
        val nextBmp = if (pageIdx < doc.chapters.lastIndex) loadFixedPageBitmap(doc, pageIdx + 1, reqW, reqH) else null

        val title = doc.chapters.getOrNull(pageIdx)?.title ?: "第 ${pageIdx + 1} 页"
        val pct = ((pageIdx + 1).toFloat() / doc.chapters.size.coerceAtLeast(1) * 100f)
        val label = "${pageIdx + 1}/${doc.chapters.size} · ${String.format(Locale.US, "%.1f%%", pct)}"

        binding.bookPageView.setFixedPageBitmap(curBmp, prevBmp, nextBmp, title, label)
        tocAdapter.submitList(doc.chapters, pageIdx)
        updateHudProgress()
        scheduleProgressSave()
    }

    private suspend fun loadFixedPageBitmap(doc: BookDocument, pageIdx: Int, reqW: Int, reqH: Int): Bitmap? {
        return withContext(Mt6752Executors.ioDispatcher) {
            val chapter = doc.loadChapter(pageIdx)
            val imgKey = chapter.blocks.filterIsInstance<ImageBlock>().firstOrNull()?.imageKey
                ?: doc.chapters.getOrNull(pageIdx)?.href?.takeIf { it.isNotBlank() }
                ?: "page:$pageIdx"
            doc.loadImage(imgKey, reqW, reqH)
        }
    }

    private suspend fun getOrLoadChapterContent(doc: BookDocument, chapterIdx: Int): ChapterContent {
        chapterContentCache[chapterIdx]?.let { return it }
        val loaded = withContext(Mt6752Executors.ioDispatcher) {
            doc.loadChapter(chapterIdx)
        }
        if (chapterContentCache.size > 6) {
            val farthest = chapterContentCache.keys.maxByOrNull { kotlin.math.abs(it - chapterIdx) }
            if (farthest != null) chapterContentCache.remove(farthest)
        }
        chapterContentCache[chapterIdx] = loaded
        return loaded
    }

    private fun preloadAdjacentChapters(doc: BookDocument, currentIdx: Int, metrics: PageMetrics) {
        preloadJob?.cancel()
        preloadJob = lifecycleScope.launch {
            val nextIdx = currentIdx + 1
            if (nextIdx < doc.chapters.size && !pageCache.containsKey(nextIdx)) {
                val nextContent = getOrLoadChapterContent(doc, nextIdx)
                val nextPages = withContext(Mt6752Executors.layoutDispatcher) {
                    PagePaginator.paginate(nextContent, metrics)
                }
                pageCache[nextIdx] = nextPages
                // Refresh current page's nextPage reference if still on last page of current chapter
                if (currentChapterIndex == currentIdx && currentPageIndex == currentPages.lastIndex) {
                    renderCurrentPaginatedPage(saveProgress = false)
                }
            }
            val prevIdx = currentIdx - 1
            if (prevIdx >= 0 && !pageCache.containsKey(prevIdx)) {
                val prevContent = getOrLoadChapterContent(doc, prevIdx)
                val prevPages = withContext(Mt6752Executors.layoutDispatcher) {
                    PagePaginator.paginate(prevContent, metrics)
                }
                pageCache[prevIdx] = prevPages
                if (currentChapterIndex == currentIdx && currentPageIndex == 0) {
                    renderCurrentPaginatedPage(saveProgress = false)
                }
            }
        }
    }

    private fun renderCurrentPaginatedPage(saveProgress: Boolean = true) {
        val doc = document ?: return
        val pages = currentPages
        if (pages.isEmpty()) return

        val safePageIdx = currentPageIndex.coerceIn(0, pages.lastIndex)
        currentPageIndex = safePageIdx
        val cur = pages[safePageIdx]
        currentCharOffset = cur.startOffset

        val prev = when {
            safePageIdx > 0 -> pages[safePageIdx - 1]
            currentChapterIndex > 0 -> pageCache[currentChapterIndex - 1]?.lastOrNull()
            else -> null
        }
        val next = when {
            safePageIdx < pages.lastIndex -> pages[safePageIdx + 1]
            currentChapterIndex < doc.chapters.lastIndex -> pageCache[currentChapterIndex + 1]?.firstOrNull()
            else -> null
        }

        val chTitle = currentChapterContent?.title?.ifBlank {
            doc.chapters.getOrNull(currentChapterIndex)?.title.orEmpty()
        } ?: doc.chapters.getOrNull(currentChapterIndex)?.title.orEmpty()

        val overallPct = computeOverallProgressFraction() * 100f
        val progressLabel = "${safePageIdx + 1}/${pages.size} · ${String.format(Locale.US, "%.1f%%", overallPct)}"
        val chNotes = allNotes.filter { it.chapterIndex == currentChapterIndex }

        binding.bookPageView.setReflowableContent(
            page = cur,
            prev = prev,
            next = next,
            pageMetrics = buildPageMetrics(),
            title = chTitle,
            progressLabel = progressLabel,
            notes = chNotes
        )

        updateHudProgress()
        updateBookmarkIcon()
        if (saveProgress) {
            scheduleProgressSave()
        }
    }

    private fun turnNextPage(animate: Boolean = true) {
        val doc = document ?: return
        if (hudVisible) setHudVisible(false)

        if (binding.bookPageView.visibility == View.VISIBLE) {
            binding.bookPageView.commitPendingAnimation()
        }

        if (doc.contentKind == ContentKind.FIXED_IMAGE_PAGES) {
            if (currentChapterIndex < doc.chapters.lastIndex) {
                val nextIdx = currentChapterIndex + 1
                if (animate && prefs.motionEnabled && binding.bookPageView.hasNextPage()) {
                    binding.bookPageView.animateNextPage {
                        loadAndDisplayChapter(nextIdx)
                    }
                } else {
                    loadAndDisplayChapter(nextIdx)
                }
            } else {
                Toast.makeText(this, "已是最后一页", Toast.LENGTH_SHORT).show()
            }
            return
        }

        if (prefs.readingMode == ReadingMode.SCROLLED) {
            val dy = (binding.rvScrollReader.height * 0.85f).toInt()
            if (prefs.motionEnabled) {
                binding.rvScrollReader.smoothScrollBy(0, dy)
            } else {
                binding.rvScrollReader.scrollBy(0, dy)
            }
            return
        }

        if (currentPageIndex < currentPages.lastIndex) {
            val commit = {
                if (currentPageIndex < currentPages.lastIndex) {
                    currentPageIndex++
                    renderCurrentPaginatedPage()
                }
            }
            if (animate && prefs.motionEnabled && binding.bookPageView.hasNextPage()) {
                binding.bookPageView.animateNextPage(commit)
            } else {
                commit()
            }
        } else if (currentChapterIndex < doc.chapters.lastIndex) {
            val nextChapter = currentChapterIndex + 1
            if (animate && prefs.motionEnabled && binding.bookPageView.hasNextPage()) {
                binding.bookPageView.animateNextPage {
                    loadAndDisplayChapter(nextChapter, targetCharOffset = 0)
                }
            } else {
                loadAndDisplayChapter(nextChapter, targetCharOffset = 0)
            }
        } else {
            Toast.makeText(this, "已读完最后一页", Toast.LENGTH_SHORT).show()
        }
    }

    private fun turnPrevPage(animate: Boolean = true) {
        val doc = document ?: return
        if (hudVisible) setHudVisible(false)

        if (binding.bookPageView.visibility == View.VISIBLE) {
            binding.bookPageView.commitPendingAnimation()
        }

        if (doc.contentKind == ContentKind.FIXED_IMAGE_PAGES) {
            if (currentChapterIndex > 0) {
                val prevIdx = currentChapterIndex - 1
                if (animate && prefs.motionEnabled && binding.bookPageView.hasPrevPage()) {
                    binding.bookPageView.animatePrevPage {
                        loadAndDisplayChapter(prevIdx)
                    }
                } else {
                    loadAndDisplayChapter(prevIdx)
                }
            } else {
                Toast.makeText(this, "已是第一页", Toast.LENGTH_SHORT).show()
            }
            return
        }

        if (prefs.readingMode == ReadingMode.SCROLLED) {
            val dy = -(binding.rvScrollReader.height * 0.85f).toInt()
            if (prefs.motionEnabled) {
                binding.rvScrollReader.smoothScrollBy(0, dy)
            } else {
                binding.rvScrollReader.scrollBy(0, dy)
            }
            return
        }

        if (currentPageIndex > 0) {
            val commit = {
                if (currentPageIndex > 0) {
                    currentPageIndex--
                    renderCurrentPaginatedPage()
                }
            }
            if (animate && prefs.motionEnabled && binding.bookPageView.hasPrevPage()) {
                binding.bookPageView.animatePrevPage(commit)
            } else {
                commit()
            }
        } else if (currentChapterIndex > 0) {
            val prevChapter = currentChapterIndex - 1
            if (animate && prefs.motionEnabled && binding.bookPageView.hasPrevPage()) {
                binding.bookPageView.animatePrevPage {
                    loadAndDisplayChapter(prevChapter, goToLastPage = true)
                }
            } else {
                loadAndDisplayChapter(prevChapter, goToLastPage = true)
            }
        } else {
            Toast.makeText(this, "已是第一页", Toast.LENGTH_SHORT).show()
        }
    }

    private fun jumpToChapter(chapterIdx: Int, charOffset: Int) {
        val doc = document ?: return
        if (doc.chapters.isEmpty()) return
        val safe = chapterIdx.coerceIn(0, doc.chapters.lastIndex)
        loadAndDisplayChapter(safe, targetCharOffset = charOffset)
    }

    private val loadingImageKeys = HashSet<String>()

    private fun loadInlineImageAsync(imageKey: String, reqW: Int, reqH: Int) {
        val doc = document ?: return
        if (!loadingImageKeys.add(imageKey)) return
        lifecycleScope.launch {
            try {
                // Document engines (Epub/Fb2/Pdf/Cbz) already cache decoded bitmaps in BitmapPoolCache
                val bmp = withContext(Mt6752Executors.ioDispatcher) {
                    doc.loadImage(imageKey, reqW, reqH)
                }
                if (bmp != null && !bmp.isRecycled) {
                    binding.bookPageView.onImageLoaded(imageKey, bmp)
                }
            } finally {
                loadingImageKeys.remove(imageKey)
            }
        }
    }

    // Hardware volume key paging (Vivo X6D physical side keys!)
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (prefs.volumeKeyPaging && !binding.drawerLayout.isDrawerOpen(GravityCompat.START)) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN) turnNextPage()
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    if (event.action == KeyEvent.ACTION_DOWN) turnPrevPage()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun toggleHud() = setHudVisible(!hudVisible)

    private fun setHudVisible(visible: Boolean) {
        hudVisible = visible
        M3eMotion.setFloatingBarVisible(
            view = binding.topHud,
            visible = visible,
            slideFromTop = true,
            enabled = prefs.motionEnabled
        )
        M3eMotion.setFloatingBarVisible(
            view = binding.bottomHud,
            visible = visible,
            slideFromTop = false,
            enabled = prefs.motionEnabled
        )
        updateSystemBars(showBars = visible)
    }

    private fun getStatusBarHeightPx(): Int {
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) resources.getDimensionPixelSize(resId) else dpToPx(24f)
    }

    private fun applyStatusBarInsets() {
        val sbHeight = getStatusBarHeightPx()
        (binding.topHud.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
            lp.topMargin = sbHeight + dpToPx(8f)
            binding.topHud.layoutParams = lp
        }
        binding.drawerContent.setPadding(
            binding.drawerContent.paddingLeft,
            sbHeight + dpToPx(12f),
            binding.drawerContent.paddingRight,
            binding.drawerContent.paddingBottom
        )
    }

    @Suppress("DEPRECATION")
    private fun updateSystemBars(showBars: Boolean) {
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
        val isDarkTheme = prefs.readerTheme == ReaderTheme.DARK || prefs.readerTheme == ReaderTheme.AMOLED_BLACK

        if (showBars) {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.statusBarColor = if (isDarkTheme) android.graphics.Color.TRANSPARENT else 0x44000000
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        } else {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LOW_PROFILE or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    private fun updateHudProgress() {
        val doc = document ?: return
        val total = doc.chapters.size.coerceAtLeast(1)
        binding.seekProgress.max = (total - 1).coerceAtLeast(0)
        binding.seekProgress.progress = currentChapterIndex.coerceIn(0, total - 1)
        val chTitle = doc.chapters.getOrNull(currentChapterIndex)?.title ?: "第 ${currentChapterIndex + 1} 章"
        val pct = computeOverallProgressFraction() * 100f
        binding.tvChapterProgress.text =
            "${currentChapterIndex + 1}/$total · $chTitle (${String.format(Locale.US, "%.1f%%", pct)})"
    }

    private fun computeOverallProgressFraction(): Float {
        val totalChapters = document?.chapters?.size ?: return 0f
        if (totalChapters <= 0) return 0f
        val withinChapter = if (currentPages.isNotEmpty()) {
            (currentPageIndex + 1).toFloat() / currentPages.size.toFloat()
        } else {
            1f
        }
        return ((currentChapterIndex + withinChapter) / totalChapters.toFloat()).coerceIn(0f, 1f)
    }

    private fun updateReadingModeVisibility() {
        val isFixed = document?.contentKind == ContentKind.FIXED_IMAGE_PAGES
        val useScroll = !isFixed && prefs.readingMode == ReadingMode.SCROLLED
        binding.bookPageView.visibility = if (useScroll) View.GONE else View.VISIBLE
        binding.rvScrollReader.visibility = if (useScroll) View.VISIBLE else View.GONE
    }

    private var showingTocTab: Boolean = true

    private fun applyReaderTheme(theme: ReaderTheme) {
        prefs.readerTheme = theme
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(theme.bgColor))
        binding.bookPageView.applyTheme(theme)
        binding.rvScrollReader.setBackgroundColor(theme.bgColor)
        applyDrawerTheme(theme)
        updateSystemBars(showBars = hudVisible)
        if (prefs.readingMode == ReadingMode.SCROLLED && currentChapterContent != null) {
            val chNotes = allNotes.filter { it.chapterIndex == currentChapterIndex }
            scrollAdapter.submitChapter(currentChapterContent!!, buildPageMetrics(), theme, chNotes)
        }
    }

    private fun applyDrawerTheme(theme: ReaderTheme) {
        val isDark = theme == ReaderTheme.DARK || theme == ReaderTheme.AMOLED_BLACK
        val density = resources.displayMetrics.density

        val drawerBgRes = when (theme) {
            ReaderTheme.AMOLED_BLACK -> R.drawable.bg_reader_m3e_drawer_amoled
            ReaderTheme.DARK -> R.drawable.bg_reader_m3e_drawer_dark
            else -> R.drawable.bg_reader_m3e_drawer_light
        }
        binding.drawerContent.setBackgroundResource(drawerBgRes)

        val tabTrackBg = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 22f * density
            setColor(
                when (theme) {
                    ReaderTheme.AMOLED_BLACK -> 0xFF14171B.toInt()
                    ReaderTheme.DARK -> 0xFF21262D.toInt()
                    else -> 0xFFE6E0D5.toInt()
                }
            )
        }
        binding.drawerTabBar.background = tabTrackBg

        binding.tvDrawerBookTitle.setTextColor(if (isDark) 0xFFE6E9EF.toInt() else 0xFF1C1B18.toInt())
        binding.tvNotesEmpty.setTextColor(if (isDark) 0xFF949CA8.toInt() else 0xFF6B675E.toInt())

        tocAdapter.applyTheme(theme)
        notesAdapter.applyTheme(theme)
        updateDrawerTabVisuals()
    }

    private fun cycleTheme() {
        val themes = ReaderTheme.values()
        val next = themes[(themes.indexOf(prefs.readerTheme) + 1) % themes.size]
        applyReaderTheme(next)
        Toast.makeText(this, "已切换主题：${next.label}", Toast.LENGTH_SHORT).show()
    }

    private fun showDrawerTab(showToc: Boolean) {
        showingTocTab = showToc
        binding.rvToc.visibility = if (showToc) View.VISIBLE else View.GONE
        binding.rvNotes.visibility = if (!showToc && allNotes.isNotEmpty()) View.VISIBLE else View.GONE
        binding.tvNotesEmpty.visibility = if (!showToc && allNotes.isEmpty()) View.VISIBLE else View.GONE
        updateDrawerTabVisuals()
    }

    private fun updateDrawerTabVisuals() {
        val theme = prefs.readerTheme
        val isDark = theme == ReaderTheme.DARK || theme == ReaderTheme.AMOLED_BLACK
        val density = resources.displayMetrics.density

        val activeBg = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 18f * density
            setColor(if (isDark) 0xFF1D4B50.toInt() else 0xFFB6ECF0.toInt())
        }
        val activeTextColor = if (isDark) 0xFF9CEEF4.toInt() else 0xFF002023.toInt()
        val inactiveTextColor = if (isDark) 0xFFA2ABB7.toInt() else 0xFF5D5950.toInt()

        if (showingTocTab) {
            binding.tabToc.background = activeBg
            binding.tabToc.setTextColor(activeTextColor)
            binding.tabToc.setTypeface(null, Typeface.BOLD)
            binding.tabNotes.background = null
            binding.tabNotes.setTextColor(inactiveTextColor)
            binding.tabNotes.setTypeface(null, Typeface.NORMAL)
        } else {
            binding.tabNotes.background = activeBg
            binding.tabNotes.setTextColor(activeTextColor)
            binding.tabNotes.setTypeface(null, Typeface.BOLD)
            binding.tabToc.background = null
            binding.tabToc.setTextColor(inactiveTextColor)
            binding.tabToc.setTypeface(null, Typeface.NORMAL)
        }
    }

    private fun toggleBookmark() {
        M3eMotion.springPop(binding.btnBookmark, prefs.motionEnabled)
        val existing = findCurrentPageBookmark()
        lifecycleScope.launch {
            val now = System.currentTimeMillis()
            if (existing != null) {
                withContext(Mt6752Executors.ioDispatcher) {
                    db.bookNoteDao().softDelete(bookHash, existing.id, now, now)
                }
                Toast.makeText(this@ReaderActivity, R.string.reader_bookmark_removed, Toast.LENGTH_SHORT).show()
            } else {
                val page = currentPages.getOrNull(currentPageIndex)
                val snippet = page?.elements?.firstOrNull { !it.text.isNullOrBlank() }?.text
                    ?.toString()?.trim()?.take(80)
                    ?: document?.chapters?.getOrNull(currentChapterIndex)?.title
                    ?: "第 ${currentChapterIndex + 1} 章"
                val paraIdx = page?.elements?.firstOrNull()?.blockIndex ?: 0
                val cfi = EpubCfi.buildChapterCharCfi(currentChapterIndex, paraIdx, currentCharOffset)
                val note = BookNoteEntity(
                    id = UUID.randomUUID().toString(),
                    bookHash = bookHash,
                    metaHash = book?.metaHash,
                    type = "bookmark",
                    cfi = cfi,
                    page = if (document?.contentKind == ContentKind.FIXED_IMAGE_PAGES) currentChapterIndex else null,
                    chapterIndex = currentChapterIndex,
                    startOffset = currentCharOffset,
                    endOffset = currentCharOffset,
                    text = snippet,
                    style = null,
                    color = "yellow",
                    note = "",
                    createdAt = now,
                    updatedAt = now,
                    dirty = true
                )
                withContext(Mt6752Executors.ioDispatcher) {
                    db.bookNoteDao().upsert(note)
                }
                Toast.makeText(this@ReaderActivity, R.string.reader_bookmark_added, Toast.LENGTH_SHORT).show()
            }
            if (prefs.isLoggedIn) {
                syncManager.syncBookProgress(bookHash)
            }
        }
    }

    private fun findCurrentPageBookmark(): BookNoteEntity? {
        val page = currentPages.getOrNull(currentPageIndex)
        return allNotes.firstOrNull { note ->
            note.type == "bookmark" && note.chapterIndex == currentChapterIndex && (
                page == null || (note.startOffset >= page.startOffset && note.startOffset <= page.endOffset)
            )
        }
    }

    private fun updateBookmarkIcon() {
        val hasBm = findCurrentPageBookmark() != null
        binding.btnBookmark.setImageResource(
            if (hasBm) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark
        )
        val tintColor = if (hasBm) 0xFFD97736.toInt() else 0xFF1C1B18.toInt()
        ImageViewCompat.setImageTintList(binding.btnBookmark, ColorStateList.valueOf(tintColor))
    }

    private fun showHighlightDialog(startOffset: Int, endOffset: Int, selectedText: String) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = dpToPx(18f)
            setPadding(p, dpToPx(12f), p, dpToPx(8f))
        }

        val quoteTv = TextView(this).apply {
            text = "“${selectedText.take(160)}”"
            textSize = 13f
            setPadding(0, 0, 0, dpToPx(10f))
        }
        container.addView(quoteTv)

        val colors = listOf(
            "yellow" to "黄",
            "green" to "绿",
            "blue" to "蓝",
            "red" to "红",
            "violet" to "紫"
        )
        val radioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
        }
        colors.forEachIndexed { idx, (key, label) ->
            val rb = RadioButton(this).apply {
                id = View.generateViewId()
                tag = key
                text = label
                isChecked = idx == 0
            }
            radioGroup.addView(rb)
        }
        container.addView(radioGroup)

        val noteInput = EditText(this).apply {
            hint = getString(R.string.reader_note_hint)
            minLines = 2
            maxLines = 4
        }
        container.addView(noteInput)

        AlertDialog.Builder(this)
            .setTitle(R.string.reader_add_highlight)
            .setView(container)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                val checkedBtn = radioGroup.findViewById<RadioButton>(radioGroup.checkedRadioButtonId)
                val colorKey = (checkedBtn?.tag as? String) ?: "yellow"
                val noteBody = noteInput.text?.toString()?.trim().orEmpty()
                saveAnnotation(startOffset, endOffset, selectedText, colorKey, noteBody)
            }
            .show()
    }

    private fun saveAnnotation(
        startOffset: Int,
        endOffset: Int,
        selectedText: String,
        color: String,
        noteText: String
    ) {
        lifecycleScope.launch {
            val now = System.currentTimeMillis()
            val paraIdx = currentPages.getOrNull(currentPageIndex)?.elements
                ?.firstOrNull { it.startOffset <= startOffset && it.endOffset >= startOffset }
                ?.blockIndex ?: 0
            val cfi = EpubCfi.buildRangeCfi(currentChapterIndex, paraIdx, startOffset, paraIdx, endOffset)
            val entity = BookNoteEntity(
                id = UUID.randomUUID().toString(),
                bookHash = bookHash,
                metaHash = book?.metaHash,
                type = "annotation",
                cfi = cfi,
                chapterIndex = currentChapterIndex,
                startOffset = startOffset,
                endOffset = endOffset,
                text = selectedText.take(500),
                style = "highlight",
                color = color,
                note = noteText,
                createdAt = now,
                updatedAt = now,
                dirty = true
            )
            withContext(Mt6752Executors.ioDispatcher) {
                db.bookNoteDao().upsert(entity)
            }
            Toast.makeText(this@ReaderActivity, "已保存高亮与笔记", Toast.LENGTH_SHORT).show()
            if (prefs.isLoggedIn) {
                syncManager.syncBookProgress(bookHash)
            }
        }
    }

    private fun confirmDeleteNote(note: BookNoteEntity) {
        AlertDialog.Builder(this)
            .setTitle("删除记录")
            .setMessage("确定删除这条书签/笔记？删除操作将同步到云端。")
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    val now = System.currentTimeMillis()
                    withContext(Mt6752Executors.ioDispatcher) {
                        db.bookNoteDao().softDelete(bookHash, note.id, now, now)
                    }
                    if (prefs.isLoggedIn) {
                        syncManager.syncBookProgress(bookHash)
                    }
                }
            }
            .show()
    }

    private fun showSearchDialog() {
        val doc = document ?: return
        val input = EditText(this).apply {
            hint = getString(R.string.reader_search_hint)
            setSingleLine(true)
        }
        val pad = dpToPx(18f)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dpToPx(10f), pad, 0)
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle("全文搜索")
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton("搜索") { _, _ ->
                val query = input.text?.toString()?.trim().orEmpty()
                if (query.isEmpty()) return@setPositiveButton
                runInBookSearch(doc, query)
            }
            .show()
    }

    private fun runInBookSearch(doc: BookDocument, query: String) {
        binding.loadingOverlay.visibility = View.VISIBLE
        lifecycleScope.launch {
            val hits = withContext(Mt6752Executors.ioDispatcher) {
                doc.search(query, 80)
            }
            binding.loadingOverlay.visibility = View.GONE
            if (hits.isEmpty()) {
                Toast.makeText(this@ReaderActivity, R.string.reader_search_empty, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val labels = hits.map { hit ->
                val ch = hit.chapterTitle.ifBlank { "第 ${hit.chapterIndex + 1} 章" }
                "[$ch]\n${hit.snippet}"
            }.toTypedArray()

            AlertDialog.Builder(this@ReaderActivity)
                .setTitle("找到 ${hits.size} 条结果")
                .setItems(labels) { _, which ->
                    val hit = hits[which]
                    jumpToChapter(hit.chapterIndex, hit.charOffset)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun showSettingsSheet() {
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.dialog_reader_settings, null)
        dialog.setContentView(view)
        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundColor(Color.TRANSPARENT)
        }

        val tvFontVal = view.findViewById<TextView>(R.id.tvFontSizeVal)
        val tvLineVal = view.findViewById<TextView>(R.id.tvLineHeightVal)
        val tvMarginVal = view.findViewById<TextView>(R.id.tvMarginVal)
        val tvFontName = view.findViewById<TextView>(R.id.tvCustomFontName)
        val swVol = view.findViewById<Switch>(R.id.switchVolumePaging)
        val swMotion = view.findViewById<Switch>(R.id.switchReaderMotion)

        val btnFontMinus = view.findViewById<Button>(R.id.btnFontMinus)
        val btnFontPlus = view.findViewById<Button>(R.id.btnFontPlus)
        val btnLineMinus = view.findViewById<Button>(R.id.btnLineMinus)
        val btnLinePlus = view.findViewById<Button>(R.id.btnLinePlus)
        val btnMarginMinus = view.findViewById<Button>(R.id.btnMarginMinus)
        val btnMarginPlus = view.findViewById<Button>(R.id.btnMarginPlus)

        val btnThemeLight = view.findViewById<Button>(R.id.btnThemeLight)
        val btnThemeSepia = view.findViewById<Button>(R.id.btnThemeSepia)
        val btnThemeDark = view.findViewById<Button>(R.id.btnThemeDark)
        val btnThemeAmoled = view.findViewById<Button>(R.id.btnThemeAmoled)

        val btnModePaginated = view.findViewById<Button>(R.id.btnModePaginated)
        val btnModeScrolled = view.findViewById<Button>(R.id.btnModeScrolled)
        val btnPickFont = view.findViewById<Button>(R.id.btnPickFont)
        val btnResetFont = view.findViewById<Button>(R.id.btnResetFont)

        val swatchButtons = listOf(
            btnThemeLight to ReaderTheme.LIGHT,
            btnThemeSepia to ReaderTheme.SEPIA,
            btnThemeDark to ReaderTheme.DARK,
            btnThemeAmoled to ReaderTheme.AMOLED_BLACK
        )

        fun styleSwatch(btn: Button, theme: ReaderTheme, selected: Boolean) {
            val radiusPx = dpToPx(18f).toFloat()
            val strokePx = dpToPx(if (selected) 2.5f else 1.5f)
            val strokeColor = if (selected) 0xFF165B63.toInt() else 0xFFCFC8BC.toInt()
            btn.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusPx
                setColor(theme.bgColor)
                setStroke(strokePx, strokeColor)
            }
            btn.setTextColor(theme.textColor)
        }

        fun refreshVisualStates() {
            val curTheme = prefs.readerTheme
            swatchButtons.forEach { (btn, theme) ->
                styleSwatch(btn, theme, theme == curTheme)
            }
            val isPaginated = prefs.readingMode == ReadingMode.PAGINATED
            btnModePaginated.setBackgroundResource(
                if (isPaginated) R.drawable.bg_reader_m3e_tonal_pill_active else R.drawable.bg_reader_m3e_tonal_pill
            )
            btnModePaginated.setTextColor(if (isPaginated) Color.WHITE else 0xFF1C1B18.toInt())
            btnModeScrolled.setBackgroundResource(
                if (!isPaginated) R.drawable.bg_reader_m3e_tonal_pill_active else R.drawable.bg_reader_m3e_tonal_pill
            )
            btnModeScrolled.setTextColor(if (!isPaginated) Color.WHITE else 0xFF1C1B18.toInt())
        }

        fun refreshLabels() {
            tvFontVal.text = "${prefs.fontSizeSp.toInt()} sp"
            tvLineVal.text = String.format(Locale.US, "%.2fx", prefs.lineHeightMultiplier)
            tvMarginVal.text = "${prefs.marginHorizontalDp.toInt()} dp"
            val fPath = prefs.customFontPath
            tvFontName.text = if (!fPath.isNullOrBlank()) File(fPath).name else getString(R.string.reader_font_default)
            swVol.isChecked = prefs.volumeKeyPaging
            swMotion.isChecked = prefs.motionEnabled
            refreshVisualStates()
        }
        refreshLabels()

        fun repaginate() {
            pageCache.clear()
            loadAndDisplayChapter(currentChapterIndex, targetCharOffset = currentCharOffset)
        }

        val motionCheck = { prefs.motionEnabled }
        listOf<View>(
            btnFontMinus, btnFontPlus,
            btnLineMinus, btnLinePlus,
            btnMarginMinus, btnMarginPlus,
            btnThemeLight, btnThemeSepia, btnThemeDark, btnThemeAmoled,
            btnModePaginated, btnModeScrolled,
            btnPickFont, btnResetFont
        ).forEach { M3eMotion.attachSpringPress(it, motionCheck) }

        btnFontMinus.setOnClickListener {
            prefs.fontSizeSp = (prefs.fontSizeSp - 1f).coerceAtLeast(12f)
            refreshLabels()
            repaginate()
        }
        btnFontPlus.setOnClickListener {
            prefs.fontSizeSp = (prefs.fontSizeSp + 1f).coerceAtMost(36f)
            refreshLabels()
            repaginate()
        }
        btnLineMinus.setOnClickListener {
            prefs.lineHeightMultiplier = (prefs.lineHeightMultiplier - 0.1f).coerceAtLeast(1.1f)
            refreshLabels()
            repaginate()
        }
        btnLinePlus.setOnClickListener {
            prefs.lineHeightMultiplier = (prefs.lineHeightMultiplier + 0.1f).coerceAtMost(2.4f)
            refreshLabels()
            repaginate()
        }
        btnMarginMinus.setOnClickListener {
            prefs.marginHorizontalDp = (prefs.marginHorizontalDp - 4f).coerceAtLeast(8f)
            refreshLabels()
            repaginate()
        }
        btnMarginPlus.setOnClickListener {
            prefs.marginHorizontalDp = (prefs.marginHorizontalDp + 4f).coerceAtMost(48f)
            refreshLabels()
            repaginate()
        }

        swatchButtons.forEach { (btn, theme) ->
            btn.setOnClickListener {
                applyReaderTheme(theme)
                refreshVisualStates()
                M3eMotion.springPop(btn, prefs.motionEnabled)
            }
        }

        btnModePaginated.setOnClickListener {
            M3eMotion.springPop(btnModePaginated, prefs.motionEnabled)
            if (prefs.readingMode != ReadingMode.PAGINATED) {
                prefs.readingMode = ReadingMode.PAGINATED
                refreshVisualStates()
                updateReadingModeVisibility()
                repaginate()
            }
        }
        btnModeScrolled.setOnClickListener {
            M3eMotion.springPop(btnModeScrolled, prefs.motionEnabled)
            if (prefs.readingMode != ReadingMode.SCROLLED) {
                prefs.readingMode = ReadingMode.SCROLLED
                refreshVisualStates()
                updateReadingModeVisibility()
                loadAndDisplayChapter(currentChapterIndex, targetCharOffset = currentCharOffset)
            }
        }

        swVol.setOnCheckedChangeListener { _, isChecked ->
            prefs.volumeKeyPaging = isChecked
        }

        swMotion.setOnCheckedChangeListener { _, isChecked ->
            prefs.motionEnabled = isChecked
            binding.bookPageView.motionEnabled = isChecked
            if (isChecked) {
                M3eMotion.springPop(swMotion, true, fromScale = 0.96f)
            }
        }

        btnPickFont.setOnClickListener {
            dialog.dismiss()
            val pickIntent = Intent(this, LocalFilePickerActivity::class.java).apply {
                putExtra(LocalFilePickerActivity.EXTRA_MODE, LocalFilePickerActivity.MODE_FONTS)
            }
            @Suppress("DEPRECATION")
            startActivityForResult(pickIntent, REQ_PICK_FONT)
        }
        btnResetFont.setOnClickListener {
            prefs.customFontPath = null
            loadTypeface()
            refreshLabels()
            repaginate()
        }

        dialog.show()
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_FONT && resultCode == Activity.RESULT_OK) {
            val path = data?.getStringExtra(LocalFilePickerActivity.EXTRA_SELECTED_PATH)
            if (!path.isNullOrBlank() && File(path).exists()) {
                prefs.customFontPath = path
                loadTypeface()
                pageCache.clear()
                loadAndDisplayChapter(currentChapterIndex, targetCharOffset = currentCharOffset)
                Toast.makeText(this, "已应用自定义字体：${File(path).name}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun loadTypeface() {
        val path = prefs.customFontPath
        currentTypeface = if (!path.isNullOrBlank()) {
            try {
                val f = File(path)
                if (f.exists()) Typeface.createFromFile(f) else Typeface.SERIF
            } catch (_: Throwable) {
                Typeface.SERIF
            }
        } else {
            Typeface.SERIF
        }
    }

    private fun triggerManualSync() {
        if (!prefs.isLoggedIn) {
            Toast.makeText(this, "请先在书架右上角登录 Readest 账号", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            saveProgressNow(pushToCloud = false)
            val result = syncManager.syncBookProgress(bookHash)
            if (result.isSuccess) {
                Toast.makeText(this@ReaderActivity, "当前阅读进度已同步", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(
                    this@ReaderActivity,
                    "同步失败：${result.exceptionOrNull()?.message ?: "网络错误"}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun scheduleProgressSave() {
        saveProgressJob?.cancel()
        saveProgressJob = lifecycleScope.launch {
            delay(1400L)
            saveProgressNow(pushToCloud = false)
        }
    }

    private suspend fun saveProgressNow(pushToCloud: Boolean) {
        val doc = document ?: return
        val totalChapters = doc.chapters.size.coerceAtLeast(1)
        val pctInt = (computeOverallProgressFraction() * 1000f).toInt().coerceIn(0, 1000)
        val status = when {
            pctInt >= 990 -> "finished"
            pctInt > 0 -> "reading"
            else -> book?.readingStatus ?: "reading"
        }
        val paraIdx = currentPages.getOrNull(currentPageIndex)?.elements?.firstOrNull()?.blockIndex ?: 0
        val cfi = if (doc.contentKind == ContentKind.REFLOWABLE_TEXT) {
            EpubCfi.buildChapterCharCfi(currentChapterIndex, paraIdx, currentCharOffset)
        } else {
            null
        }
        val now = System.currentTimeMillis()
        val updatedConfig = BookConfigEntity(
            bookHash = bookHash,
            metaHash = book?.metaHash,
            location = cfi ?: bookConfig?.location,
            xpointer = bookConfig?.xpointer,
            progressCurrent = pctInt,
            progressTotal = 1000,
            chapterIndex = currentChapterIndex,
            charOffset = currentCharOffset,
            pdfPage = if (doc.contentKind == ContentKind.FIXED_IMAGE_PAGES) currentChapterIndex else 0,
            updatedAt = now,
            serverUpdatedAt = bookConfig?.serverUpdatedAt,
            dirty = true
        )
        bookConfig = updatedConfig

        withContext(Mt6752Executors.ioDispatcher) {
            db.bookConfigDao().upsert(updatedConfig)
            db.bookDao().updateProgress(bookHash, pctInt, 1000, status, now)
        }

        if (pushToCloud && (prefs.isLoggedIn || prefs.kosyncEnabled)) {
            syncManager.syncBookProgress(bookHash)
        }
    }

    private fun buildPageMetrics(): PageMetrics {
        val w = viewportWidth.coerceAtLeast(resources.displayMetrics.widthPixels)
        val h = viewportHeight.coerceAtLeast(resources.displayMetrics.heightPixels)
        val padH = dpToPx(prefs.marginHorizontalDp)
        val padTop = dpToPx(prefs.marginVerticalDp + 14f)
        val padBottom = dpToPx(prefs.marginVerticalDp + 12f)
        val textPx = prefs.fontSizeSp * resources.displayMetrics.scaledDensity
        val paraPx = prefs.paragraphSpacingDp * resources.displayMetrics.density
        return PageMetrics(
            widthPx = w,
            heightPx = h,
            paddingLeft = padH,
            paddingTop = padTop,
            paddingRight = padH,
            paddingBottom = padBottom,
            textSizePx = textPx,
            lineSpacingMult = prefs.lineHeightMultiplier,
            paragraphSpacingPx = paraPx,
            typeface = currentTypeface
        )
    }

    private fun dpToPx(dp: Float): Int = (dp * resources.displayMetrics.density + 0.5f).toInt()

    override fun onResume() {
        super.onResume()
        binding.bookPageView.motionEnabled = prefs.motionEnabled
        updateSystemBars(showBars = hudVisible)
    }

    override fun finish() {
        super.finish()
        if (!prefs.motionEnabled) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onPause() {
        saveProgressJob?.cancel()
        lifecycleScope.launch {
            saveProgressNow(pushToCloud = true)
        }
        super.onPause()
    }

    override fun onStop() {
        // Free 4-8MB RGB_565 offscreen swipe bitmaps when leaving foreground on Android 5.1
        binding.bookPageView.releaseOffscreenCachesForBackground()
        super.onStop()
    }

    override fun onDestroy() {
        loadChapterJob?.cancel()
        preloadJob?.cancel()
        saveProgressJob?.cancel()
        pageCache.clear()
        chapterContentCache.clear()
        // Reclaim heavy page illustration bitmaps from Dalvik heap while keeping shelf covers hot
        BitmapPoolCache.evictPrefix("epub:")
        BitmapPoolCache.evictPrefix("pdf:")
        BitmapPoolCache.evictPrefix("cbz:")
        BitmapPoolCache.evictPrefix("fb2:")
        val docToClose = document
        document = null
        if (docToClose != null) {
            try {
                docToClose.close()
            } catch (_: Throwable) {
            }
        }
        super.onDestroy()
    }

    // --- Inner Adapters ---

    private class TocAdapter(
        private val onClick: (ChapterInfo) -> Unit
    ) : RecyclerView.Adapter<TocAdapter.VH>() {
        private var items: List<ChapterInfo> = emptyList()
        private var activeIndex: Int = 0
        private var theme: ReaderTheme = ReaderTheme.SEPIA

        fun submitList(list: List<ChapterInfo>, currentIdx: Int) {
            items = list
            activeIndex = currentIdx
            notifyDataSetChanged()
        }

        fun applyTheme(readerTheme: ReaderTheme) {
            theme = readerTheme
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_toc, parent, false)
            return VH(v as TextView)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ch = items[position]
            val density = holder.tv.resources.displayMetrics.density
            val indentPx = ((ch.level.coerceIn(0, 4) * 14 + 16) * density).toInt()
            holder.tv.setPadding(indentPx, holder.tv.paddingTop, holder.tv.paddingRight, holder.tv.paddingBottom)
            holder.tv.text = ch.title.ifBlank { "第 ${ch.index + 1} 章" }
            val isCurrent = ch.index == activeIndex
            val isDark = theme == ReaderTheme.DARK || theme == ReaderTheme.AMOLED_BLACK

            if (isCurrent) {
                holder.activeBg.cornerRadius = 16f * density
                holder.activeBg.setColor(if (isDark) 0xFF1D4B50.toInt() else 0xFFB6ECF0.toInt())
                holder.tv.background = holder.activeBg
                holder.tv.setTextColor(if (isDark) 0xFF9CEEF4.toInt() else 0xFF002023.toInt())
                holder.tv.setTypeface(null, Typeface.BOLD)
            } else {
                holder.tv.background = null
                holder.tv.setTextColor(if (isDark) 0xFFDADEE6.toInt() else 0xFF282621.toInt())
                holder.tv.setTypeface(null, Typeface.NORMAL)
            }
            holder.tv.setOnClickListener { onClick(ch) }
        }

        class VH(val tv: TextView) : RecyclerView.ViewHolder(tv) {
            val activeBg = GradientDrawable().apply { shape = GradientDrawable.RECTANGLE }
        }
    }

    private class NotesAdapter(
        private val onClick: (BookNoteEntity) -> Unit,
        private val onLongClick: (BookNoteEntity) -> Unit
    ) : RecyclerView.Adapter<NotesAdapter.VH>() {
        private var items: List<BookNoteEntity> = emptyList()
        private var theme: ReaderTheme = ReaderTheme.SEPIA

        fun submitList(list: List<BookNoteEntity>) {
            items = list
            notifyDataSetChanged()
        }

        fun applyTheme(readerTheme: ReaderTheme) {
            theme = readerTheme
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_note, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val density = holder.itemView.resources.displayMetrics.density
            val isDark = theme == ReaderTheme.DARK || theme == ReaderTheme.AMOLED_BLACK

            holder.cardBg.cornerRadius = 18f * density
            holder.cardBg.setColor(
                when (theme) {
                    ReaderTheme.AMOLED_BLACK -> 0xFF121519.toInt()
                    ReaderTheme.DARK -> 0xFF1F242B.toInt()
                    else -> 0xFFEFEAE0.toInt()
                }
            )
            holder.cardBg.setStroke(
                (1f * density).toInt().coerceAtLeast(1),
                if (isDark) 0xFF2C323B.toInt() else 0xFFDDD6C9.toInt()
            )
            holder.itemView.background = holder.cardBg

            val typeLabel = if (item.type == "bookmark") "书签" else "高亮笔记"
            holder.tvHeader.text = "$typeLabel · 第 ${item.chapterIndex + 1} 章"
            holder.tvHeader.setTextColor(if (isDark) 0xFF98A1AE.toInt() else 0xFF6B665C.toInt())
            holder.tvQuote.text = item.text?.ifBlank { "(无摘录)" } ?: "(无摘录)"
            holder.tvQuote.setTextColor(if (isDark) 0xFFE5E8EE.toInt() else 0xFF1E1D19.toInt())
            if (item.note.isNotBlank()) {
                holder.tvBody.visibility = View.VISIBLE
                holder.tvBody.text = item.note
                holder.tvBody.setTextColor(if (isDark) 0xFF83DCE3.toInt() else 0xFF165B63.toInt())
            } else {
                holder.tvBody.visibility = View.GONE
            }
            val dotColor = when (item.color?.lowercase(Locale.ROOT)) {
                "green" -> 0xFF5BB974.toInt()
                "blue" -> 0xFF5B9BD5.toInt()
                "red" -> 0xFFE06C75.toInt()
                "violet", "purple" -> 0xFFA882DD.toInt()
                else -> 0xFFE8C547.toInt()
            }
            holder.dotBg.setColor(dotColor)
            holder.colorDot.background = holder.dotBg
            holder.itemView.setOnClickListener { onClick(item) }
            holder.itemView.setOnLongClickListener {
                onLongClick(item)
                true
            }
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val colorDot: View = v.findViewById(R.id.viewNoteColor)
            val tvHeader: TextView = v.findViewById(R.id.tvNoteHeader)
            val tvQuote: TextView = v.findViewById(R.id.tvNoteQuote)
            val tvBody: TextView = v.findViewById(R.id.tvNoteBody)
            val cardBg = GradientDrawable().apply { shape = GradientDrawable.RECTANGLE }
            val dotBg = GradientDrawable().apply { shape = GradientDrawable.OVAL }
        }
    }

    private class ScrollBlockAdapter(
        private val onTap: () -> Unit,
        private val onLongPress: (startOffset: Int, endOffset: Int, text: String) -> Unit,
        private val onLoadImage: (imageKey: String, imageView: ImageView) -> Unit
    ) : RecyclerView.Adapter<ScrollBlockAdapter.VH>() {

        private var blocks: List<ContentBlock> = emptyList()
        private var metrics: PageMetrics? = null
        private var theme: ReaderTheme = ReaderTheme.SEPIA
        private var notes: List<BookNoteEntity> = emptyList()

        fun submitChapter(
            content: ChapterContent,
            pageMetrics: PageMetrics,
            readerTheme: ReaderTheme,
            chapterNotes: List<BookNoteEntity>
        ) {
            blocks = content.blocks
            metrics = pageMetrics
            theme = readerTheme
            notes = chapterNotes
            notifyDataSetChanged()
        }

        fun updateNotes(chapterNotes: List<BookNoteEntity>) {
            notes = chapterNotes
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_scroll_block, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = blocks.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val block = blocks[position]
            val m = metrics ?: return
            holder.itemView.setPadding(
                m.paddingLeft,
                if (position == 0) m.paddingTop else 0,
                m.paddingRight,
                m.paragraphSpacingPx.toInt()
            )
            holder.itemView.setOnClickListener { onTap() }

            when (block) {
                is HeadingBlock -> {
                    holder.ivImage.visibility = View.GONE
                    holder.tvText.visibility = View.VISIBLE
                    holder.tvText.setTextColor(theme.textColor)
                    holder.tvText.typeface = Typeface.create(m.typeface, Typeface.BOLD)
                    holder.tvText.setTextSize(
                        android.util.TypedValue.COMPLEX_UNIT_PX,
                        m.textSizePx * PagePaginator.headingScaleForLevel(block.level)
                    )
                    holder.tvText.setLineSpacing(0f, m.lineSpacingMult)
                    holder.tvText.text = applyHighlightSpans(block.text, block.startOffset, block.endOffset)
                    holder.tvText.setOnClickListener { onTap() }
                    holder.tvText.setOnLongClickListener {
                        onLongPress(block.startOffset, block.endOffset, block.text.trim())
                        true
                    }
                }

                is ParagraphBlock -> {
                    holder.ivImage.visibility = View.GONE
                    holder.tvText.visibility = View.VISIBLE
                    holder.tvText.setTextColor(theme.textColor)
                    holder.tvText.typeface = m.typeface
                    holder.tvText.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, m.textSizePx)
                    holder.tvText.setLineSpacing(0f, m.lineSpacingMult)
                    val span = applyHighlightSpans(block.text, block.startOffset, block.endOffset)
                    if (block.isBold || block.isItalic) {
                        val style = when {
                            block.isBold && block.isItalic -> Typeface.BOLD_ITALIC
                            block.isBold -> Typeface.BOLD
                            else -> Typeface.ITALIC
                        }
                        span.setSpan(StyleSpan(style), 0, span.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    holder.tvText.text = span
                    holder.tvText.setOnClickListener { onTap() }
                    holder.tvText.setOnLongClickListener {
                        onLongPress(block.startOffset, block.endOffset, block.text.trim())
                        true
                    }
                }

                is ImageBlock -> {
                    holder.tvText.visibility = View.GONE
                    holder.ivImage.visibility = View.VISIBLE
                    holder.ivImage.setImageDrawable(null)
                    holder.ivImage.tag = block.imageKey
                    holder.ivImage.setOnClickListener { onTap() }
                    onLoadImage(block.imageKey, holder.ivImage)
                }
            }
        }

        private fun applyHighlightSpans(text: String, startOff: Int, endOff: Int): SpannableString {
            val s = SpannableString(text)
            for (note in notes) {
                if (note.type == "bookmark" || note.deletedAt != null) continue
                if (note.endOffset <= startOff || note.startOffset >= endOff) continue
                val lStart = (note.startOffset - startOff).coerceIn(0, text.length)
                val lEnd = (note.endOffset - startOff).coerceIn(lStart, text.length)
                if (lEnd > lStart) {
                    val color = when (note.color?.lowercase(Locale.ROOT)) {
                        "green" -> 0x555BB974
                        "blue" -> 0x555B9BD5
                        "red" -> 0x55E06C75
                        "violet", "purple" -> 0x55A882DD
                        else -> 0x55E8C547
                    }
                    s.setSpan(BackgroundColorSpan(color), lStart, lEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            return s
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvText: TextView = v.findViewById(R.id.tvScrollText)
            val ivImage: ImageView = v.findViewById(R.id.ivScrollImage)
        }
    }

    companion object {
        const val EXTRA_BOOK_HASH = "extra_book_hash"
        private const val REQ_PICK_FONT = 4102
    }
}
