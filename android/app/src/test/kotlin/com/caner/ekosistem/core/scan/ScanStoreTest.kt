package com.caner.ekosistem.core.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ScanStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun page(id: String, corners: FloatArray? = null) = ScanPage(id, corners, 90, ScanFilter.BLACK_WHITE)

    @Test
    fun saveListLoadRenameDelete() {
        val store = ScanStore(temp.newFolder("scans"))
        val doc = ScanDocument("doc-1", "Sözleşme", 1000L, 2000L, listOf(page("a", floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)), page("b")))
        store.save(doc)
        assertTrue(store.docFile("doc-1").isFile)

        val loaded = store.load("doc-1")!!
        assertEquals("Sözleşme", loaded.title)
        assertEquals(2, loaded.pages.size)
        assertEquals(90, loaded.pages[0].rotation)
        assertEquals(ScanFilter.BLACK_WHITE, loaded.pages[0].filter)
        assertTrue(doc.pages[0].corners!!.contentEquals(loaded.pages[0].corners!!))
        assertNull(loaded.pages[1].corners)

        val renamed = loaded.copy(title = "Fatura", updatedAt = 3000L)
        store.save(renamed)
        assertEquals("Fatura", store.load("doc-1")!!.title)

        val other = ScanDocument("doc-2", "Not", 5000L, 5000L, listOf(page("c")))
        store.save(other)
        assertEquals(listOf("doc-2", "doc-1"), store.list().map { it.id })

        assertTrue(store.delete("doc-1"))
        assertFalse(store.dir("doc-1").exists())
        assertNull(store.load("doc-1"))
        assertEquals(1, store.list().size)
    }

    @Test
    fun cleanupRemovesHalfWrittenFolders() {
        val store = ScanStore(temp.newFolder("scans"))
        store.save(ScanDocument("keep", "k", 1L, 1L, listOf(page("p"))))
        store.dir("broken").mkdirs()
        store.pageFile("broken", "x").writeText("jpeg")
        store.cleanupOrphans()
        assertTrue(store.docFile("keep").isFile)
        assertFalse(store.dir("broken").exists())
    }

    @Test
    fun corruptIndexIsIgnored() {
        val store = ScanStore(temp.newFolder("scans"))
        store.dir("bad").mkdirs()
        store.docFile("bad").writeText("{not json")
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun fileNamesAreSafe() {
        val store = ScanStore(temp.newFolder("scans"))
        assertEquals("Fatura_ 2026.pdf", store.fileNameFor("Fatura: 2026"))
        assertEquals("a_b.pdf", store.fileNameFor("a/b"))
        assertEquals("Belge.pdf", store.fileNameFor("  Belge  "))
        assertEquals("Tarama 03.12.pdf", store.fileNameFor("Tarama 03.12"))
    }

    @Test
    fun longTitlesFitTheFileNameLimit() {
        val name = ScanStore(temp.newFolder("scans")).fileNameFor("ş".repeat(400))
        assertEquals(255, name.codePointCount(0, name.length))
        assertTrue(name.endsWith("ş.pdf"))
    }

    @Test
    fun pathsLiveInsideTheDocumentFolder() {
        val store = ScanStore(temp.newFolder("scans"))
        assertEquals(File(store.dir("d"), "p1.jpg"), store.pageFile("d", "p1"))
        assertEquals(File(store.dir("d"), "document.pdf"), store.pdfFile("d"))
    }
}
