package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.screen.uistate.RawFrame
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class JjHintReplayTest {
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
