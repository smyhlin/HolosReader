package com.holos.reader.epub

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnotationsTest {
    @Test
    fun exportsPortableMarkdownAndVersionedJsonWithoutLeakingSecrets() {
        val spine = listOf(SpineItem(0, "c0", "Text/ch1.xhtml", "application/xhtml+xml"))
        val blocks = listOf(ReaderBlock(3, BlockType.PARAGRAPH, "Му\u0301дрий мандрівник зупинився біля річки."))
        val loc = PublicationLocatorResolver.capture("book-1", "deadbeef", spine, 0, blocks, 3, 0, 19)
        val ann = BookAnnotation(1L, "book-1", AnnotationKind.NOTE, AnnotationColor.GREEN.hex, "Важлива сцена", loc.quote, 0, 3, loc.startOffset, loc.endOffset, loc.toJson(), 1700000000000L, 1700000000000L)
        val md = AnnotationExporter.toMarkdown("Синтетична книга", "Автор", listOf(ann), mapOf(0 to "Розділ 1"))
        assertTrue(md.contains("# Синтетична книга") && md.contains("## Розділ 1 (Block 3)") && md.contains("Важлива сцена"))
        assertFalse(md.contains("Bearer") || md.contains("http://"))
        val json = AnnotationExporter.toVersionedJson("Синтетична книга", "Автор", "deadbeef", listOf(ann))
        assertTrue(json.contains("\"schemaVersion\": 1") && json.contains("\"kind\": \"NOTE\"") && json.contains("\"locator\":"))
        assertFalse(json.contains("Bearer"))
    }
}
