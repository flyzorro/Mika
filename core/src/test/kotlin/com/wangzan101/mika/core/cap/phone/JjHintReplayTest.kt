package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.screen.uistate.RawFrame
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class JjHintReplayTest {
    @Test fun retainsRepeatedSamplesWithoutRecordingUnusedPixels() {
        val dir = Files.createTempDirectory("jj-hint-replay").toFile()
        try {
            val writer = JjHintReplay { dir }
            val random = kotlin.random.Random(203)
            val pixels = IntArray(2408) { 0xff123456.toInt() }
            repeat(30) { index ->
                val frame = RawFrame(2408, 1080, mapOf(
                    600 to pixels,
                    495 to IntArray(2408) { x -> if (x in 690..790 || x in 1610..1710) pixels[x] else random.nextInt() },
                ))
                writer.record(1, index * 300L, frame, emptyList())
            }
            val file = dir.listFiles()!!.single()
            assertTrue("size=${file.length()}", file.length() < 10_000)
            val samples = JjHintReplay.read(file)
            assertEquals(List(30) { it * 300L }, samples.map { it.at })
            samples.forEach { sample ->
                assertArrayEquals(pixels, sample.frame.row(600))
                assertEquals(pixels[740], sample.frame.pixel(740, 495))
                assertEquals(emptyList<JjCard>(), sample.cards)
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun capsNoisyHandsAndStartsTheNextReplay() {
        val dir = Files.createTempDirectory("jj-hint-replay").toFile()
        try {
            val writer = JjHintReplay { dir }
            val random = kotlin.random.Random(203)
            val buttonRows = listOf(600, 675, 903, 925, 980, 1000)
            repeat(70) { index ->
                val frame = RawFrame(4096, 1080, buttonRows.associateWith { IntArray(4096) { random.nextInt() } })
                writer.record(1, index * 300L, frame, null)
            }
            val first = dir.listFiles()!!.single()
            assertTrue("size=${first.length()}", first.length() <= 5_000_000)
            val retained = JjHintReplay.read(first)
            assertTrue("retained=${retained.size}", retained.size in 1..69)
            assertEquals(List(retained.size) { it * 300L }, retained.map { it.at })
            writer.record(2, 30_000L, RawFrame(2, 1080, emptyMap()), null)
            val next = dir.listFiles()!!.single { it != first }
            assertEquals(30_000L, JjHintReplay.read(next).single().at)
        } finally { dir.deleteRecursively() }
    }

    @Test fun recordsFramesAndRetainsFiveHands() {
        val dir = Files.createTempDirectory("jj-hint-replay").toFile()
        try {
            val writer = JjHintReplay { dir }
            val card = JjCard("3", 1.0, 2.0, 3.0, 4.0, 0.9)
            val frame = RawFrame(2, 1080, mapOf(600 to intArrayOf(0xff123456.toInt(), 0xffabcdef.toInt())))
            writer.record(null, 10, frame, listOf(card))
            writer.record(1, 20, frame, null)
            val first = dir.listFiles()!!.single()
            val samples = JjHintReplay.read(first)
            assertEquals(listOf(10L, 20L), samples.map { it.at })
            assertEquals(card, samples[0].cards!!.single())
            assertNull(samples[1].cards)
            assertArrayEquals(frame.row(600), samples[0].frame.row(600))
            for (hand in 2..7) writer.record(hand, hand.toLong(), frame, listOf(card))
            assertEquals(5, dir.listFiles()!!.size)
            assertFalse(first.exists())
            assertEquals((3..7).map(Int::toLong).toSet(), dir.listFiles()!!.map { JjHintReplay.read(it).single().at }.toSet())
        } finally { dir.deleteRecursively() }
    }
}
