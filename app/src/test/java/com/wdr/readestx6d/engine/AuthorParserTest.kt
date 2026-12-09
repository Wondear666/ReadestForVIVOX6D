package com.wdr.readestx6d.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class AuthorParserTest {

    @Test
    fun extractsNationalityAndAuthorFromParentheses() {
        assertEquals("岛田庄司", AuthorParser.resolveAuthor("占星术杀人魔法 (【日】岛田庄司) .epub", "Shimada Soji"))
        assertEquals("阿加莎·克里斯蒂", AuthorParser.resolveAuthor("无人生还 (阿加莎•克里斯蒂) .epub", ""))
        assertEquals("当年明月", AuthorParser.resolveAuthor("明朝那些事儿 (当年明月) .epub", ""))
        assertEquals("裟椤双树", AuthorParser.resolveAuthor("浮生物语 (裟椤双树) .epub", ""))
        assertEquals("麻耶雄嵩", AuthorParser.resolveAuthor("独眼少女 (麻耶雄嵩) .epub", ""))
        assertEquals("东野圭吾", AuthorParser.resolveAuthor("白夜行（[日]东野圭吾 著）.epub", ""))
    }

    @Test
    fun extractsInlineNationalityAuthorWithoutParens() {
        assertEquals("西村京太郎", AuthorParser.resolveAuthor("七个证人【日】西村京太郎 .epub", ""))
    }

    @Test
    fun ignoresEditionTagsAndFallsBackToMetadata() {
        assertEquals(
            "当年明月",
            AuthorParser.resolveAuthor("《明朝那些事儿（2020版）全集[精品]》.epub", "【中】当年明月 著")
        )
        assertEquals(
            "雨森焚火",
            AuthorParser.resolveAuthor("败犬女主太多了！ 01 .epub", "雨森焚火, いみぎむる")
        )
        assertEquals(
            "岛田庄司",
            AuthorParser.resolveAuthor("斜屋犯罪 (【日】岛田庄司) (Z-Library).epub", "")
        )
    }

    @Test
    fun normalizesSameAuthorAcrossVariants() {
        val a = AuthorParser.normalizeAuthor("【日】阿加莎•克里斯蒂 著")
        val b = AuthorParser.normalizeAuthor("阿加莎 · 克里斯蒂")
        assertEquals("阿加莎·克里斯蒂", a)
        assertEquals(a, b)
    }
}
