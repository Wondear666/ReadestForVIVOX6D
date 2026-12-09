package com.wdr.readestx6d.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EpubCfiTest {

    @Test
    fun buildAndRoundTripSinglePointCfi() {
        val cfi = EpubCfi.buildChapterCharCfi(spineIndex = 6, paragraphIndex = 0, charOffset = 42)
        assertEquals("epubcfi(/6/14!/4/2/1:42)", cfi)

        val parsed = EpubCfi.parse(cfi)
        assertEquals(
            EpubCfi.ParsedCfi(
                spineIndex = 6,
                paragraphIndex = 0,
                charOffset = 42
            ),
            parsed
        )
    }

    @Test
    fun buildAndRoundTripRangeCfi() {
        val cfi = EpubCfi.buildRangeCfi(
            spineIndex = 2,
            startPara = 1,
            startChar = 5,
            endPara = 4,
            endChar = 19
        )
        assertEquals("epubcfi(/6/6!/4,/4/1:5,/10/1:19)", cfi)

        val parsed = EpubCfi.parse(cfi)
        assertEquals(
            EpubCfi.ParsedCfi(
                spineIndex = 2,
                paragraphIndex = 1,
                charOffset = 5,
                endParagraphIndex = 4,
                endCharOffset = 19
            ),
            parsed
        )
    }

    @Test
    fun parseFoliateAndReadestCfisWithIdAssertions() {
        val withIds = EpubCfi.parse("epubcfi(/6/14[chap1]!/4/2[p1]/1:0)")
        assertEquals(
            EpubCfi.ParsedCfi(spineIndex = 6, paragraphIndex = 0, charOffset = 0),
            withIds
        )

        val rangeWithIds = EpubCfi.parse("epubcfi(/6/10[ch5;s=a]!/4[body1],/6[p3]/1:12,/8[p4]/1:30)")
        assertEquals(
            EpubCfi.ParsedCfi(
                spineIndex = 4,
                paragraphIndex = 2,
                charOffset = 12,
                endParagraphIndex = 3,
                endCharOffset = 30
            ),
            rangeWithIds
        )

        val spineOnly = EpubCfi.parse("epubcfi(/6/4[intro]!)")
        assertEquals(
            EpubCfi.ParsedCfi(spineIndex = 1, paragraphIndex = 0, charOffset = 0),
            spineOnly
        )
    }

    @Test
    fun parseInvalidInputsReturnNull() {
        assertNull(EpubCfi.parse(null))
        assertNull(EpubCfi.parse(""))
        assertNull(EpubCfi.parse("   "))
        assertNull(EpubCfi.parse("not-a-cfi"))
        assertNull(EpubCfi.parse("epubcfi(/6/14!/4/2/1:0")) // missing closing paren
    }
}
