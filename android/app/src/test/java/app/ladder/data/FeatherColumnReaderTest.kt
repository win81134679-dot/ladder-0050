package app.ladder.data

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FeatherColumnReaderTest {
  @get:Rule val tmp = TemporaryFolder()

  private fun resource(name: String): File = File(javaClass.classLoader!!.getResource(name)!!.toURI())

  private val expected: JsonObject =
    Json.parseToJsonElement(resource("arrow_small.json").readText(Charsets.UTF_8)).jsonObject

  private fun read(name: String): Column =
    FeatherColumnReader.readColumn(FileByteSource(resource("arrow_small.feather")), name)

  private fun checkAgainstFixture(name: String) {
    val col = read(name)
    val dates: JsonArray = expected.getValue("dates").jsonArray
    val values: JsonArray = expected.getValue(name).jsonArray
    assertEquals(dates.size, col.size)
    for (i in 0 until col.size) {
      assertEquals("日期 #$i", dates[i].jsonPrimitive.content, MarketRepo.isoDate(col.dates[i]))
      val want = values[i]
      if (want is JsonNull) {
        assertFalse("$name #$i 應為 null", col.valid[i])
      } else {
        assertTrue("$name #$i 應有值", col.valid[i])
        assertEquals("$name #$i", want.jsonPrimitive.doubleOrNull!!, col.values[i], 0.0)
      }
    }
  }

  @Test fun `0050 的日期、值與中間的 null 跟夾具逐筆相同`() = checkAgainstFixture("0050")

  @Test fun `9999 前段全是 null`() {
    checkAgainstFixture("9999")
    val col = read("9999")
    assertTrue(col.valid.take(120).none { it })
    assertTrue(col.valid.drop(120).any { it })
  }

  @Test fun `不存在的欄丟 ColumnNotFoundException 並列出現有欄`() {
    val e = assertThrows(ColumnNotFoundException::class.java) { read("不存在") }
    assertEquals("不存在", e.name)
    assertTrue(e.available.containsAll(listOf("date", "0050", "9999")))
  }

  @Test fun `只讀 footer、metadata 與兩欄的 buffer，總量不到檔案一半`() {
    val src = CountingByteSource(FileByteSource(resource("arrow_small.feather")))
    FeatherColumnReader.readColumn(src, "0050")
    assertTrue("讀了 ${src.bytesRead} / ${src.size()} bytes", src.bytesRead * 2 < src.size())
  }

  @Test fun `不是 Arrow 檔就丟 FeatherFormatException`() {
    val junk = tmp.newFile("junk.feather").apply { writeBytes(ByteArray(64) { 7 }) }
    assertThrows(FeatherFormatException::class.java) { FeatherColumnReader.readColumn(FileByteSource(junk), "0050") }
  }
}
