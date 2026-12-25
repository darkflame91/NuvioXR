package com.nuvio.tv.xr

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class XrNoticeTextTest {
    // Unit tests run in app/.
    private val notice = File("../xr-licenses/${XrLicences.ASSET}").readText()

    @Test
    fun headingsParagraphsAndListsAreKeptApart() {
        val blocks = XrNoticeText.blocks("# A\n\ntext\nwrapped\n\n- one\n- two\n<!-- hidden\n## no -->\n## B\nlast\n")

        assertEquals(
            listOf(
                XrNoticeText.Block(1, "A"),
                XrNoticeText.Block(0, "text wrapped\n\n- one\n- two"),
                XrNoticeText.Block(2, "B"),
                XrNoticeText.Block(0, "last")
            ),
            blocks
        )
    }

    @Test
    fun longTextIsCutIntoBlocksWithoutLosingWords() {
        val words = List(900) { "w$it" }

        val blocks = XrNoticeText.blocks(words.joinToString(" "))

        assertTrue(blocks.size > 1)
        assertTrue(blocks.all { XrNoticeText.lineCount(it.text) <= XrNoticeText.MAX_LINES })
        assertEquals(words, blocks.flatMap { it.text.split(' ') })
    }

    @Test
    fun linksLoseTrailingPunctuation() {
        assertEquals("https://a.org/x", XrNoticeText.firstUrl("Licence (https://a.org/x). More"))
        assertNull(XrNoticeText.firstUrl("no link"))
    }

    @Test
    fun noBlockOfTheNoticeIsTallerThanTheList() {
        val blocks = XrNoticeText.blocks(notice)

        assertTrue(blocks.all { block -> block.text.lines().sumOf { maxOf(1, XrNoticeText.lineCount(it)) } <= XrNoticeText.MAX_LINES })
        assertFalse(blocks.any { "<!--" in it.text || "ROOM ASSETS" in it.text })
    }

    @Test
    fun theNoticeNamesWhatShipsAndCarriesTheLicenceTexts() {
        listOf(
            "github.com/qualiaware/iso-player",
            "github.com/fabiotosi92/ZipDepth",
            "github.com/tB0nE/nightfall",
            "Copyright (c) 2026 The Nightfall authors",
            "github.com/KhronosGroup/OpenXR-SDK",
            "github.com/microsoft/onnxruntime",
            "Copyright (c) 2026 Fabio Tosi",
            "Copyright (c) 2007-2010 Baptiste Lepilleur",
            "Copyright (c) 2016 Mitchell Dowd",
            "Permission is hereby granted, free of charge",
            "END OF TERMS AND CONDITIONS"
        ).forEach { assertTrue(it in notice, it) }
    }
}
