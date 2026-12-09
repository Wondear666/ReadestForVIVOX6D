package com.wdr.readestx6d.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.Charset

class TxtEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun detectCharset_utf8AndGb18030AndUtf16Le() {
        val utf8File = tempFolder.newFile("utf8.txt")
        utf8File.writeText("第一章 初遇\n春风十里不如你。\n", Charsets.UTF_8)
        assertEquals(Charsets.UTF_8, TxtEngine.detectCharset(utf8File).first)
        assertEquals(0, TxtEngine.detectCharset(utf8File).second)

        val utf8BomFile = tempFolder.newFile("utf8_bom.txt")
        utf8BomFile.writeBytes(
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                "第一章 序幕\n正文内容。\n".toByteArray(Charsets.UTF_8)
        )
        assertEquals(Charsets.UTF_8, TxtEngine.detectCharset(utf8BomFile).first)
        assertEquals(3, TxtEngine.detectCharset(utf8BomFile).second)

        val gb18030 = Charset.forName("GB18030")
        val gbFile = tempFolder.newFile("gb18030.txt")
        gbFile.writeBytes("第一章 江湖夜雨\n十年一觉扬州梦，赢得青楼薄幸名。\n".toByteArray(gb18030))
        val (detectedGb, bomLen) = TxtEngine.detectCharset(gbFile)
        assertEquals(gb18030, detectedGb)
        assertEquals(0, bomLen)

        val utf16File = tempFolder.newFile("utf16le.txt")
        utf16File.writeBytes(
            byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
                "Chapter 1 Beginning\nHello World\n".toByteArray(Charsets.UTF_16LE)
        )
        val (detected16, bom16) = TxtEngine.detectCharset(utf16File)
        assertEquals(Charsets.UTF_16LE, detected16)
        assertEquals(2, bom16)
    }

    @Test
    fun chineseChapters_gb18030SplittingAndLoading() = runBlocking {
        val gb18030 = Charset.forName("GB18030")
        val novel = """
            序章
            山雨欲来风满楼。

            第一章 风起青萍
            清晨的微风拂过山谷。
            少年推开木门，望向远方。

            第二章 剑影重重
            客栈里灯火通明。
        """.trimIndent()

        val file = tempFolder.newFile("wuxia.txt")
        file.writeBytes(novel.toByteArray(gb18030))

        TxtEngine(file).use { engine ->
            assertEquals(gb18030, engine.charset)
            assertEquals(3, engine.chapters.size)
            assertEquals("序章", engine.chapters[0].title)
            assertEquals("第一章 风起青萍", engine.chapters[1].title)
            assertEquals("第二章 剑影重重", engine.chapters[2].title)

            val ch1 = engine.loadChapter(1)
            assertTrue(ch1.blocks.first() is ContentBlock.HeadingBlock)
            assertEquals("第一章 风起青萍", (ch1.blocks.first() as ContentBlock.HeadingBlock).text)
            assertTrue(ch1.plainText.contains("少年推开木门"))

            val hits = engine.search("客栈")
            assertEquals(1, hits.size)
            assertEquals(2, hits[0].chapterIndex)
        }
    }

    @Test
    fun englishChapters_utf8Splitting() = runBlocking {
        val text = """
            Chapter 1 The Arrival
            It was a bright cold day in April.

            CHAPTER 2 The Journey
            They departed before dawn.
        """.trimIndent()

        val file = tempFolder.newFile("english.txt")
        file.writeText(text, Charsets.UTF_8)

        TxtEngine(file).use { engine ->
            assertEquals(2, engine.chapters.size)
            assertEquals("Chapter 1 The Arrival", engine.chapters[0].title)
            assertEquals("CHAPTER 2 The Journey", engine.chapters[1].title)

            val ch0 = engine.loadChapter(0)
            assertTrue(ch0.plainText.contains("bright cold day"))
        }
    }

    @Test
    fun largeHeaderlessTxt_autoSegmentsIntoChunks() = runBlocking {
        val sb = StringBuilder(90 * 1024)
        for (i in 1..900) {
            sb.append("Paragraph line ").append(i)
                .append(" - This is a long headerless text block for MT6752 segmentation testing.\n")
        }
        val file = tempFolder.newFile("headerless.txt")
        file.writeText(sb.toString(), Charsets.UTF_8)
        assertTrue("Expected file > 40 KB", file.length() > 40 * 1024)

        TxtEngine(file).use { engine ->
            assertTrue("Expected multiple ~24KB segments, got ${engine.chapters.size}", engine.chapters.size >= 3)
            for (slice in engine.slices) {
                val len = slice.endByte - slice.startByte
                assertTrue("Slice too large: $len", len <= 40 * 1024L)
            }
            val lastChapter = engine.loadChapter(engine.chapters.lastIndex)
            assertTrue(lastChapter.plainText.contains("Paragraph line 900"))
        }
    }
}
