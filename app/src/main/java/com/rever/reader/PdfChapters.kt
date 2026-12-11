package com.rever.reader

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import java.io.File
import java.io.IOException

internal data class PdfChapter(val title: String, val page: Int, val depth: Int)

internal object PdfChapters {
    fun read(context: Context, pdf: File): List<PdfChapter> {
        PDFBoxResourceLoader.init(context.applicationContext)
        val memory = MemoryUsageSetting.setupTempFileOnly().setTempDir(context.cacheDir)
        return PDDocument.load(pdf, memory).use(::readOutline)
    }

    internal fun readOutline(document: PDDocument): List<PdfChapter> {
        val first = document.documentCatalog.documentOutline?.firstChild ?: return emptyList()
        val pageNumbers by lazy {
            document.pages.withIndex().associate { (index, page) -> page.cosObject to index + 1 }
        }
        val pending = ArrayDeque<Pair<PDOutlineItem, Int>>()
        val visited = mutableSetOf(first.cosObject)
        val chapters = mutableListOf<PdfChapter>()
        pending.addLast(first to 0)
        while (pending.isNotEmpty()) {
            val (item, depth) = pending.removeLast()
            val title = item.title?.trim().orEmpty()
            if (title.isNotEmpty()) {
                val destination = try {
                    item.findDestinationPage(document)
                } catch (_: IOException) {
                    null
                }
                val page = destination?.let { pageNumbers[it.cosObject] }
                if (page != null) chapters.add(PdfChapter(title, page, depth))
            }
            item.nextSibling?.let { if (visited.add(it.cosObject)) pending.addLast(it to depth) }
            item.firstChild?.let { if (visited.add(it.cosObject)) pending.addLast(it to depth + 1) }
        }
        return chapters
    }
}
