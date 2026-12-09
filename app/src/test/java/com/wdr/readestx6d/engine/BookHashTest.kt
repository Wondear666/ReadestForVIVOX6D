package com.wdr.readestx6d.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest

class BookHashTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun partialMd5Ranges_emptyAndSmallFiles() {
        assertEquals(emptyList<Pair<Long, Long>>(), BookHash.partialMd5Ranges(0L))
        assertEquals(listOf(0L to 512L), BookHash.partialMd5Ranges(512L))
        assertEquals(listOf(0L to 1024L), BookHash.partialMd5Ranges(1024L))
    }

    @Test
    fun partialMd5Ranges_5kbFileMatchesJsBitShift() {
        // 5120 bytes:
        // i = -1 -> [0, 1024)
        // i =  0 -> [1024, 2048)
        // i =  1 -> [4096, 5120)
        // i =  2 -> 16384 >= 5120 -> break
        val ranges = BookHash.partialMd5Ranges(5120L)
        assertEquals(
            listOf(
                0L to 1024L,
                1024L to 2048L,
                4096L to 5120L
            ),
            ranges
        )
    }

    @Test
    fun partialMd5Ranges_200kbFile() {
        // 204800 bytes:
        // i = -1 -> [0, 1024)
        // i =  0 -> [1024, 2048)
        // i =  1 -> [4096, 5120)
        // i =  2 -> [16384, 17408)
        // i =  3 -> [65536, 66560)
        // i =  4 -> 262144 >= 204800 -> break
        val ranges = BookHash.partialMd5Ranges(204_800L)
        assertEquals(
            listOf(
                0L to 1024L,
                1024L to 2048L,
                4096L to 5120L,
                16_384L to 17_408L,
                65_536L to 66_560L
            ),
            ranges
        )
    }

    @Test
    fun partialMd5Ranges_large2GbFileCapsAt12Slices() {
        val twoGb = 2L * 1024L * 1024L * 1024L
        val ranges = BookHash.partialMd5Ranges(twoGb)
        assertEquals(12, ranges.size)
        assertEquals(0L to 1024L, ranges[0])
        assertEquals(1024L to 2048L, ranges[1])
        assertEquals(4096L to 5120L, ranges[2])
        assertEquals(1_073_741_824L to 1_073_742_848L, ranges[11])
    }

    @Test
    fun partialMd5_fileAndBytesMatchDeterministicDigest() {
        val data = ByteArray(20_000) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val file = tempFolder.newFile("sample.epub")
        file.writeBytes(data)

        val expectedMd = MessageDigest.getInstance("MD5")
        for ((s, e) in BookHash.partialMd5Ranges(data.size.toLong())) {
            expectedMd.update(data, s.toInt(), (e - s).toInt())
        }
        val expectedHex = expectedMd.digest().joinToString("") { "%02x".format(it) }

        val fromFile = BookHash.partialMd5(file)
        val fromBytes = BookHash.partialMd5Bytes(data)

        assertEquals(expectedHex, fromFile)
        assertEquals(expectedHex, fromBytes)

        // Modifying an unsampled region [2048, 4096) does not change partialMd5
        val modifiedUnsampled = data.copyOf()
        modifiedUnsampled[3000] = (modifiedUnsampled[3000].toInt() xor 0xFF).toByte()
        assertEquals(expectedHex, BookHash.partialMd5Bytes(modifiedUnsampled))

        // Modifying a sampled region [4096, 5120) changes partialMd5
        val modifiedSampled = data.copyOf()
        modifiedSampled[4500] = (modifiedSampled[4500].toInt() xor 0xFF).toByte()
        assertNotEquals(expectedHex, BookHash.partialMd5Bytes(modifiedSampled))
    }

    @Test
    fun metaHash_normalizesUnicodeNfc() {
        val precomposed = "Caf\u00E9 Stories"
        val decomposed = "Cafe\u0301 Stories"

        val h1 = BookHash.metaHash(
            title = precomposed,
            authors = listOf("Jos\u00E9"),
            identifiers = listOf("isbn:12345"),
            filename = "caf\u00E9.epub"
        )
        val h2 = BookHash.metaHash(
            title = decomposed,
            authors = listOf("Jose\u0301"),
            identifiers = listOf("isbn:12345"),
            filename = "cafe\u0301.epub"
        )
        assertEquals(h1, h2)

        val withoutFilename = BookHash.metaHash(
            title = precomposed,
            authors = listOf("Jos\u00E9"),
            identifiers = listOf("isbn:12345"),
            filename = null
        )
        assertNotEquals(h1, withoutFilename)
    }

    @Test
    fun md5Hex_standardVectors() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", BookHash.md5Hex(""))
        assertEquals("5d41402abc4b2a76b9719d911017c592", BookHash.md5Hex("hello"))
    }
}
