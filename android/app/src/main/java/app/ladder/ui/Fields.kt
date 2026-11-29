package app.ladder.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.round

internal val Tnum = TextStyle(fontFeatureSettings = "tnum")

/** 設定的一組：標題（primary 色小字）＋一張圓角面。 */
@Composable
fun Group(title: String, modifier: Modifier = Modifier, titleInset: Dp = 16.dp, content: @Composable ColumnScope.() -> Unit) {
  Column(modifier.padding(top = 8.dp)) {
    Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = titleInset, bottom = 8.dp))
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.large) {
      Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
    }
  }
}

@Composable
fun Note(text: String, modifier: Modifier = Modifier) {
  Text(Fmt.keep(text), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier)
}

@Composable
private fun Labels(title: String, desc: String?, modifier: Modifier = Modifier) {
  Column(modifier) {
    Text(title, style = MaterialTheme.typography.bodyLarge)
    if (!desc.isNullOrEmpty()) Note(desc)
  }
}

@Composable
fun SwitchRow(title: String, desc: String?, checked: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
  Row(
    modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).toggleable(checked, role = Role.Switch, onValueChange = onChange),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Labels(title, desc, Modifier.weight(1f).padding(end = 12.dp))
    Switch(checked = checked, onCheckedChange = null)
  }
}

/**
 * 數字：說明在左、[−] 輸入框 [+] 在右。輸入框打到一半（"0."）不會被重設：只有外部值跟框裡解析出來的值不同時才覆寫。
 * [scale] 是顯示倍率（比例存 0.1、顯示 10）。
 */
@Composable
fun NumberRow(
  title: String,
  desc: String?,
  value: Double,
  onCommit: (Double) -> Unit,
  modifier: Modifier = Modifier,
  step: Double = 1.0,
  min: Double = 0.0,
  max: Double = Double.MAX_VALUE,
  decimals: Int = 0,
  scale: Double = 1.0,
  suffix: String = "",
  tag: String? = null,
) {
  val shown = value * scale
  var text by remember { mutableStateOf(fmtNum(shown, decimals)) }
  LaunchedEffect(shown) {
    if (text.toDoubleOrNull()?.let { abs(it - shown) < 1e-9 } != true) text = fmtNum(shown, decimals)
  }
  fun commit(v: Double) {
    val c = v.coerceIn(min, max)
    onCommit(roundTo(c, decimals + 6) / scale)
  }
  val parsed = text.toDoubleOrNull()
  Column(modifier.fillMaxWidth()) {
    Labels(title, desc)
    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
      FilledTonalIconButton(onClick = { commit(roundTo(shown - step, decimals)) }) { Text("−") }
      OutlinedTextField(
        value = text,
        onValueChange = {
          text = it
          it.toDoubleOrNull()?.let { v -> if (v in min..max) commit(v) }
        },
        singleLine = true,
        isError = parsed == null || parsed !in min..max,
        textStyle = MaterialTheme.typography.bodyLarge.merge(Tnum).copy(textAlign = TextAlign.End),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        suffix = if (suffix.isNotEmpty()) ({ Text(suffix) }) else null,
        modifier = Modifier.width(140.dp).padding(horizontal = 8.dp).let { if (tag != null) it.testTag(tag) else it },
      )
      FilledTonalIconButton(onClick = { commit(roundTo(shown + step, decimals)) }) { Text("+") }
    }
  }
}

@Composable
fun <T> ChoiceGroup(title: String, desc: String?, options: List<T>, selected: T, label: (T) -> String, note: (T) -> String?, onSelect: (T) -> Unit) {
  Column(Modifier.fillMaxWidth()) {
    Labels(title, desc)
    options.forEach { o ->
      Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).selectable(o == selected, role = Role.RadioButton, onClick = { onSelect(o) }).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        RadioButton(selected = o == selected, onClick = null, modifier = Modifier.padding(end = 8.dp))
        Labels(label(o), note(o), Modifier.weight(1f))
      }
    }
  }
}

/** 文字輸入；每打一個字就交回去（設定頁），[masked] 時遮起來並附「顯示」。 */
@Composable
fun TextRow(
  title: String,
  desc: String?,
  value: String,
  onCommit: (String) -> Unit,
  modifier: Modifier = Modifier,
  masked: Boolean = false,
  placeholder: String? = null,
  supporting: String? = null,
  isError: Boolean = false,
  keyboard: KeyboardType = KeyboardType.Text,
  tag: String? = null,
  /** 密碼欄的「顯示」鈕；內建的金鑰欄是空的，沒有東西可以顯示，所以不放。 */
  allowReveal: Boolean = true,
) {
  var reveal by remember { mutableStateOf(false) }
  Column(modifier.fillMaxWidth()) {
    Labels(title, desc)
    OutlinedTextField(
      value = value,
      onValueChange = onCommit,
      singleLine = true,
      isError = isError,
      placeholder = placeholder?.let { { Text(it) } },
      supportingText = supporting?.let { { Text(it) } },
      visualTransformation = if (masked && !reveal) PasswordVisualTransformation() else VisualTransformation.None,
      keyboardOptions = KeyboardOptions(keyboardType = if (masked) KeyboardType.Password else keyboard),
      trailingIcon = if (masked && allowReveal) ({ TextButton(onClick = { reveal = !reveal }) { Text(if (reveal) "隱藏" else "顯示") } }) else null,
      modifier = Modifier.fillMaxWidth().padding(top = 4.dp).let { if (tag != null) it.testTag(tag) else it },
    )
  }
}

fun fmtNum(v: Double, decimals: Int): String =
  if (decimals == 0) String.format(Locale.US, "%.0f", v) else String.format(Locale.US, "%.${decimals}f", v).trimEnd('0').trimEnd('.')

private fun roundTo(v: Double, decimals: Int): Double {
  val p = 10.0.pow(decimals)
  return round(v * p) / p
}

fun parseDate(s: String): LocalDate? = runCatching { LocalDate.parse(s.trim()) }.getOrNull()

fun parseTime(s: String): Pair<Int, Int>? {
  val m = Regex("""^(\d{1,2}):(\d{2})$""").find(s.trim()) ?: return null
  val h = m.groupValues[1].toInt()
  val min = m.groupValues[2].toInt()
  return if (h in 0..23 && min in 0..59) h to min else null
}

/** 金額欄的千分位顯示：欄位裡存的仍是「12345.5」這種原文，只有畫面上加逗號。 */
object ThousandsTransformation : VisualTransformation {
  override fun filter(text: AnnotatedString): TransformedText {
    val raw = text.text
    val dot = raw.indexOf('.').let { if (it < 0) raw.length else it }
    val intPart = raw.substring(0, dot)
    val grouped = StringBuilder()
    for ((i, c) in intPart.withIndex()) {
      if (i > 0 && (intPart.length - i) % 3 == 0) grouped.append(',')
      grouped.append(c)
    }
    val shown = grouped.toString() + raw.substring(dot)
    val commasBefore = { offset: Int -> commasUpTo(intPart.length, minOf(offset, intPart.length)) }
    val map = object : OffsetMapping {
      override fun originalToTransformed(offset: Int): Int = offset + commasBefore(offset)
      override fun transformedToOriginal(offset: Int): Int {
        var o = 0
        while (o < raw.length && o + commasBefore(o) < offset) o++
        return o
      }
    }
    return TransformedText(AnnotatedString(shown), map)
  }

  /** 整數部分長 [len]、游標在第 [pos] 個字元前時，前面有幾個逗號。 */
  private fun commasUpTo(len: Int, pos: Int): Int = (0 until pos).count { i -> i > 0 && (len - i) % 3 == 0 }
}

/** 金額欄只留數字與一個小數點，貼上帶逗號的數字也能收。 */
fun cleanAmount(s: String): String {
  val sb = StringBuilder()
  var dot = false
  for (c in s) when {
    c.isDigit() -> sb.append(c)
    c == '.' && !dot -> {
      sb.append(c)
      dot = true
    }
  }
  return sb.toString()
}
