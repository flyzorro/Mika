package com.wangzan101.mika.core.cap.phone

import com.wangzan101.mika.core.screen.uistate.RawFrame
import kotlinx.serialization.json.*
import java.io.*
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** 提示看屏的逐帧记录，只存识别用像素行和认牌结果。每帧独立压缩，异常中断也能读取之前的帧。 */
internal class JjHintReplay(private val directory: () -> File?) {
    private var file: File? = null
    private var hand: Int? = null
    private var createdAt = 0L
    private var lastAt: Long? = null

    fun record(index: Int?, at: Long, frame: RawFrame, cards: List<JjCard>?, rawJson: String? = null) {
        runCatching {
            if (index != null && hand == null && file != null && lastAt == at) { hand = index; return }
            val dir = directory() ?: return
            if (!dir.isDirectory && !dir.mkdirs()) return
            if (file == null || index != null && hand != null && index != hand) {
                createdAt = maxOf(System.currentTimeMillis(), createdAt + 1)
                file = File(dir, "hint-replay-$createdAt-${UUID.randomUUID()}.gz")
                dir.listFiles()?.filter { it.name.startsWith("hint-replay-") && it.name.endsWith(".gz") }
                    ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
                    ?.drop(4)?.forEach { it.delete() }
            }
            if (index != null) hand = index
            val json = rawJson ?: cards?.let { list -> buildJsonObject {
                put("cards", buildJsonArray { list.forEach { card -> add(buildJsonObject {
                    put("rank", card.rank)
                    put("box", buildJsonArray { add(card.x0); add(card.y0); add(card.x1); add(card.y1) })
                    put("score", card.score)
                }) } })
            }.toString() } ?: "null"
            DataOutputStream(BufferedOutputStream(GZIPOutputStream(FileOutputStream(file!!, true)))).use { out ->
                out.writeLong(at); out.writeInt(frame.width); out.writeInt(frame.height)
                val rows = JjDdzScreen.ROWS.mapNotNull { y -> frame.row(y)?.let { y to it } }
                out.writeInt(rows.size)
                rows.forEach { (y, pixels) -> out.writeInt(y); pixels.forEach(out::writeInt) }
                out.writeUTF(json)
            }
            file!!.setLastModified(createdAt)
            lastAt = at
        }.onFailure { println("JJTRACE hint_replay_error ${it.message}") }
    }

    data class Sample(val at: Long, val frame: RawFrame, val cards: List<JjCard>?)

    companion object {
        /** 供回放测试直接读取，保留原始采样时间及识牌失败。 */
        fun read(file: File): List<Sample> {
            val samples = mutableListOf<Sample>()
            DataInputStream(BufferedInputStream(GZIPInputStream(file.inputStream()))).use { input ->
                while (true) {
                    try {
                        val at = input.readLong()
                        val width = input.readInt(); val height = input.readInt()
                        val rows = buildMap { repeat(input.readInt()) { val y = input.readInt(); put(y, IntArray(width) { input.readInt() }) } }
                        val json = input.readUTF()
                        samples += Sample(at, RawFrame(width, height, rows), if (json == "null") null else JjCards.parse(json))
                    } catch (_: EOFException) { break }
                }
            }
            return samples
        }
    }
}
