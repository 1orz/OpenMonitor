package com.cloudorz.openmonitor.feature.signaling.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cloudorz.openmonitor.feature.signaling.R
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * Renders the daemon's `decodedJson` block as either:
 *
 *   - **SIP text** — plain text, already human-readable.
 *   - **Pretty-printed + syntax-highlighted JSON tree** — uses the same
 *     [CodeBlock] viewer (dark VS Code palette).
 *
 * The raw PDU hex dump is collapsed by default below.
 */
@Composable
fun IeTreeView(
    pduHex: String,
    decodedJson: String?,
    modifier: Modifier = Modifier,
    isSipText: Boolean = false,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        when {
            isSipText && !decodedJson.isNullOrBlank() -> {
                Text(
                    text = stringResource(R.string.feature_signaling_detail_sip_header),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
                // Run SIP text through the highlighter — `highlightCode`
                // sniffs the first line and routes to `highlightSip`
                // (which also handles the XML body in NOTIFY reginfo
                // bodies). Previously this branch wrapped the raw text
                // in a plain AnnotatedString, bypassing all colour.
                val highlighted = remember(decodedJson) { highlightCode(decodedJson) }
                CodeBlock(content = highlighted)
            }
            decodedJson.isNullOrBlank() -> {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.feature_signaling_detail_decoder_pending),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
            else -> {
                val highlighted = remember(decodedJson) { highlightCode(decodedJson) }
                CodeBlock(content = highlighted)
            }
        }
    }

    CollapsibleHexBlock(
        pduHex = pduHex,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp),
    )
}

/**
 * Code-editor-style read-only viewer:
 *
 *  - dark background (fixed VS Code Dark+ palette, theme-independent);
 *  - selectable + copyable text via [SelectionContainer] — long-press to
 *    start a selection, then the system action bar offers Copy;
 *  - **explicit `Aa−`/`Aa+` font-size toolbar** instead of pinch-zoom.
 *    Pinch-on-text in Compose forces a layout pass for every fingertip
 *    frame (rebuilding the AnnotatedString span tree); for the deeply
 *    nested IE trees we render that means dropped frames. Button-based
 *    sizing eliminates the lag and never conflicts with the scroll +
 *    selection gestures below;
 *  - bounded height (`heightIn(min=160dp, max=480dp)`) so the content
 *    has its own scrollable viewport rather than flowing into the
 *    outer column — gives the user dedicated up/down/left/right drag
 *    inside the box even on tall JSON;
 *  - `verticalScroll` + `horizontalScroll` so both axes drag.
 */
@Composable
private fun CodeBlock(
    content: AnnotatedString,
    modifier: Modifier = Modifier,
) {
    var fontSize by remember { mutableFloatStateOf(BASE_FONT_SP) }
    val vScroll = rememberScrollState()
    val hScroll = rememberScrollState()

    Surface(
        color = CODE_BG,
        shape = MaterialTheme.shapes.medium,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column {
            CodeBlockToolbar(
                fontSize = fontSize,
                onSmaller = {
                    fontSize = (fontSize - FONT_STEP_SP).coerceAtLeast(MIN_FONT_SP)
                },
                onLarger = {
                    fontSize = (fontSize + FONT_STEP_SP).coerceAtMost(MAX_FONT_SP)
                },
            )
            HorizontalDivider(color = TOOLBAR_DIVIDER, thickness = 1.dp)
            SelectionContainer {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = 480.dp)
                        .verticalScroll(vScroll)
                        .horizontalScroll(hScroll),
                ) {
                    Text(
                        text = content,
                        modifier = Modifier.padding(12.dp),
                        style = TextStyle(
                            fontSize = fontSize.sp,
                            fontFamily = FontFamily.Monospace,
                            color = CODE_FG,
                            lineHeight = (fontSize * 1.15f).sp,
                            platformStyle = PlatformTextStyle(includeFontPadding = false),
                            lineHeightStyle = LineHeightStyle(
                                alignment = LineHeightStyle.Alignment.Center,
                                trim = LineHeightStyle.Trim.Both,
                            ),
                        ),
                        softWrap = false,
                    )
                }
            }
        }
    }
}

/**
 * Slim header row above [CodeBlock]: shows the current font size on the
 * left and the −/+ buttons on the right. Matches a VS Code-ish chrome
 * (slightly lighter than the body, narrow grey labels).
 */
@Composable
private fun CodeBlockToolbar(
    fontSize: Float,
    onSmaller: () -> Unit,
    onLarger: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(TOOLBAR_BG)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "${fontSize.toInt()}sp",
            color = TOOLBAR_FG,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
        )
        Spacer(Modifier.weight(1f))
        IconButton(
            onClick = onSmaller,
            modifier = Modifier.size(32.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Remove,
                contentDescription = stringResource(R.string.signaling_font_smaller),
                tint = TOOLBAR_FG,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(4.dp))
        IconButton(
            onClick = onLarger,
            modifier = Modifier.size(32.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Add,
                contentDescription = stringResource(R.string.signaling_font_larger),
                tint = TOOLBAR_FG,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

private const val BASE_FONT_SP = 12f
private const val MIN_FONT_SP = 8f
private const val MAX_FONT_SP = 32f
private const val FONT_STEP_SP = 1f

// VS Code Dark+ palette — fixed regardless of system theme so the block
// always reads as "code".
private val CODE_BG = Color(0xFF1E1E1E)
private val CODE_FG = Color(0xFFD4D4D4)
private val TOOLBAR_BG = Color(0xFF252526)
private val TOOLBAR_FG = Color(0xFF858585)
private val TOOLBAR_DIVIDER = Color(0xFF333333)
private val COLOR_KEY = Color(0xFF9CDCFE)    // light blue
private val COLOR_STRING = Color(0xFFCE9178) // coral
private val COLOR_NUMBER = Color(0xFFB5CEA8) // light green
private val COLOR_LITERAL = Color(0xFF569CD6) // blue (true/false/null)
private val COLOR_PUNCT = Color(0xFF808080)  // grey

private val jsonFormatter = Json {
    prettyPrint = true
    prettyPrintIndent = "  "
}

/**
 * Tokenise pretty-printed JSON into an `AnnotatedString` with code-editor
 * syntax colours. Re-parses the input so compact JSON from the daemon
 * renders as a proper tree; falls back to raw text on malformed input.
 */
private fun highlightJson(raw: String): AnnotatedString {
    val pretty = try {
        val element: JsonElement = jsonFormatter.parseToJsonElement(raw)
        jsonFormatter.encodeToString(JsonElement.serializer(), element)
    } catch (_: Throwable) {
        return AnnotatedString(raw)
    }

    val pattern = Regex(
        "(\"(?:\\\\.|[^\"\\\\])*\")\\s*(?=:)" +
            "|(\"(?:\\\\.|[^\"\\\\])*\")" +
            "|(-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)" +
            "|(\\btrue\\b|\\bfalse\\b|\\bnull\\b)" +
            "|([\\{\\}\\[\\],:])",
    )

    return buildAnnotatedString {
        var idx = 0
        for (m in pattern.findAll(pretty)) {
            val start = m.range.first
            if (start > idx) {
                append(pretty.substring(idx, start))
            }
            val (k, s, n, lit, _) = listOf(
                m.groups[1]?.value,
                m.groups[2]?.value,
                m.groups[3]?.value,
                m.groups[4]?.value,
                m.groups[5]?.value,
            )
            val color = when {
                k != null -> COLOR_KEY
                s != null -> COLOR_STRING
                n != null -> COLOR_NUMBER
                lit != null -> COLOR_LITERAL
                else -> COLOR_PUNCT
            }
            withStyle(
                SpanStyle(
                    color = color,
                    fontWeight = if (k != null) FontWeight.SemiBold else FontWeight.Normal,
                ),
            ) {
                append(m.value)
            }
            idx = m.range.last + 1
        }
        if (idx < pretty.length) {
            append(pretty.substring(idx))
        }
    }
}

/**
 * Dispatch the right highlighter based on a cheap content sniff. SIP
 * payloads carry a `METHOD … SIP/2.0` request line or a `SIP/2.0 <code>`
 * status line; everything else (NAS / RRC / event details) is JSON.
 */
private fun highlightCode(raw: String): AnnotatedString =
    if (looksLikeSip(raw)) highlightSip(raw) else highlightJson(raw)

private val SIP_REQUEST_RE = Regex("^[A-Z]{2,12}\\s+\\S+\\s+SIP/2\\.0\\s*$")

private fun looksLikeSip(text: String): Boolean {
    // Skip leading whitespace then look at the first non-empty line — we
    // never trim inside the highlighter so the original byte offsets stay
    // valid when we tokenise later.
    val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }?.trimEnd() ?: return false
    if (firstLine.startsWith("SIP/2.0 ")) return true
    return SIP_REQUEST_RE.matches(firstLine)
}

/**
 * SIP / SDP syntax highlighter.
 *
 * Layout we honour:
 *   - request line:  METHOD URI SIP/2.0
 *   - status line:   SIP/2.0 <code> <reason>
 *   - header lines:  Name: value
 *   - blank line:    end of headers
 *   - body lines:    when the line matches `<single-char>=<value>` we
 *                    treat it as SDP and tint the key+`=` separately.
 *
 * We walk the input line-by-line and emit per-line spans. This keeps the
 * tokeniser O(n) and forgiving of malformed messages — anything that
 * doesn't match a known shape passes through as plain `CODE_FG`.
 */
private fun highlightSip(raw: String): AnnotatedString = buildAnnotatedString {
    val statusRe = Regex("^(SIP/2\\.0)\\s+(\\d{3})\\s*(.*)$")
    val requestRe = Regex("^([A-Z]{2,12})\\s+(\\S+)\\s+(SIP/2\\.0)\\s*$")
    val headerRe = Regex("^([A-Za-z][A-Za-z0-9-]*)\\s*(:)\\s*(.*)$")
    val sdpRe = Regex("^([a-z])(=)(.*)$")

    var inBody = false
    val lines = raw.split('\n')
    for ((idx, originalLine) in lines.withIndex()) {
        // Strip an optional trailing CR for the regex but emit it back so
        // selection / copy preserves the wire bytes the user saw.
        val trimmed = if (originalLine.endsWith('\r')) {
            originalLine.dropLast(1)
        } else {
            originalLine
        }
        val trailingCr = originalLine.length - trimmed.length

        when {
            // Blank line — once we see one inside headers, everything that
            // follows is the body (SDP, multipart, plain text…).
            trimmed.isEmpty() -> {
                if (!inBody) inBody = true
                // Just emit the original characters (possibly a stray \r).
                append(originalLine)
            }
            !inBody && statusRe.matches(trimmed) -> {
                val m = statusRe.matchEntire(trimmed)!!
                withStyle(SpanStyle(color = COLOR_LITERAL, fontWeight = FontWeight.SemiBold)) {
                    append(m.groupValues[1])
                }
                append(' ')
                withStyle(SpanStyle(color = COLOR_NUMBER, fontWeight = FontWeight.SemiBold)) {
                    append(m.groupValues[2])
                }
                if (m.groupValues[3].isNotEmpty()) {
                    append(' ')
                    withStyle(SpanStyle(color = COLOR_STRING)) {
                        append(m.groupValues[3])
                    }
                }
                appendCr(trailingCr)
            }
            !inBody && requestRe.matches(trimmed) -> {
                val m = requestRe.matchEntire(trimmed)!!
                withStyle(SpanStyle(color = COLOR_LITERAL, fontWeight = FontWeight.SemiBold)) {
                    append(m.groupValues[1])
                }
                append(' ')
                withStyle(SpanStyle(color = CODE_FG)) {
                    append(m.groupValues[2])
                }
                append(' ')
                withStyle(SpanStyle(color = COLOR_LITERAL, fontWeight = FontWeight.SemiBold)) {
                    append(m.groupValues[3])
                }
                appendCr(trailingCr)
            }
            !inBody && headerRe.matches(trimmed) -> {
                val m = headerRe.matchEntire(trimmed)!!
                withStyle(SpanStyle(color = COLOR_KEY, fontWeight = FontWeight.SemiBold)) {
                    append(m.groupValues[1])
                }
                withStyle(SpanStyle(color = COLOR_PUNCT)) {
                    append(m.groupValues[2])
                }
                if (m.groupValues[3].isNotEmpty()) {
                    append(' ')
                    withStyle(SpanStyle(color = CODE_FG)) {
                        append(m.groupValues[3])
                    }
                }
                appendCr(trailingCr)
            }
            inBody && sdpRe.matches(trimmed) -> {
                val m = sdpRe.matchEntire(trimmed)!!
                withStyle(SpanStyle(color = COLOR_KEY, fontWeight = FontWeight.SemiBold)) {
                    append(m.groupValues[1])
                }
                withStyle(SpanStyle(color = COLOR_PUNCT)) {
                    append(m.groupValues[2])
                }
                withStyle(SpanStyle(color = COLOR_STRING)) {
                    append(m.groupValues[3])
                }
                appendCr(trailingCr)
            }
            inBody && trimmed.contains('<') -> {
                // XML-ish body (e.g. reginfo+xml inside a SIP NOTIFY).
                // Tokenise the line via a small XML regex so tag names +
                // attributes show up distinctly. The check is permissive
                // — any '<' triggers it — because real SIP+XML bodies
                // mix tag-bearing lines with leading whitespace / closing
                // tags / text content that should still render uniformly.
                appendXmlLine(originalLine)
            }
            else -> {
                // Fallback: render plain. Covers continuation lines (LWS),
                // multipart boundaries, and oddly-formed bodies we don't
                // want to misrender as SDP.
                withStyle(SpanStyle(color = CODE_FG)) {
                    append(originalLine)
                }
            }
        }
        if (idx < lines.lastIndex) append('\n')
    }
}

private fun androidx.compose.ui.text.AnnotatedString.Builder.appendCr(count: Int) {
    repeat(count) { append('\r') }
}

private val XML_TOKEN_RE = Regex(
    // 1: XML declaration / processing instruction
    "(<\\?[a-zA-Z][^?>]*\\?>)" +
        // 2: comment
        "|(<!--[\\s\\S]*?-->)" +
        // 3: open/close tag with possible attributes
        "|<(/?)([a-zA-Z_][\\w:.-]*)([^>]*)(/?)>"
)

private val XML_ATTR_RE = Regex(
    "([a-zA-Z_][\\w:.-]*)(\\s*=\\s*)(\"[^\"]*\"|'[^']*'|[^\\s\"'>]+)"
)

/**
 * Render one XML-ish body line with tag / attribute highlighting.
 *
 * The tokeniser handles: `<?xml ?>` declarations (LITERAL blue), comments
 * (PUNCT grey), open `<tag attr="val">` and close `</tag>` tags
 * (KEY for the tag name, KEY for attribute names, STRING for quoted
 * values, PUNCT for the angle brackets / slashes). Anything between
 * tokens (text content, indentation) renders as the default CODE_FG.
 */
private fun androidx.compose.ui.text.AnnotatedString.Builder.appendXmlLine(line: String) {
    var idx = 0
    for (m in XML_TOKEN_RE.findAll(line)) {
        if (m.range.first > idx) {
            withStyle(SpanStyle(color = CODE_FG)) {
                append(line.substring(idx, m.range.first))
            }
        }
        when {
            m.groupValues[1].isNotEmpty() -> {
                // <?xml ... ?>
                withStyle(SpanStyle(color = COLOR_LITERAL)) { append(m.value) }
            }
            m.groupValues[2].isNotEmpty() -> {
                // <!-- comment -->
                withStyle(SpanStyle(color = COLOR_PUNCT)) { append(m.value) }
            }
            else -> {
                val slashOpen = m.groupValues[3]
                val tagName = m.groupValues[4]
                val attrs = m.groupValues[5]
                val slashClose = m.groupValues[6]
                withStyle(SpanStyle(color = COLOR_PUNCT)) { append('<') }
                if (slashOpen.isNotEmpty()) {
                    withStyle(SpanStyle(color = COLOR_PUNCT)) { append(slashOpen) }
                }
                withStyle(SpanStyle(color = COLOR_KEY, fontWeight = FontWeight.SemiBold)) {
                    append(tagName)
                }
                if (attrs.isNotEmpty()) {
                    var a = 0
                    for (am in XML_ATTR_RE.findAll(attrs)) {
                        if (am.range.first > a) {
                            withStyle(SpanStyle(color = CODE_FG)) {
                                append(attrs.substring(a, am.range.first))
                            }
                        }
                        withStyle(SpanStyle(color = COLOR_KEY)) {
                            append(am.groupValues[1])
                        }
                        withStyle(SpanStyle(color = COLOR_PUNCT)) {
                            append(am.groupValues[2])
                        }
                        withStyle(SpanStyle(color = COLOR_STRING)) {
                            append(am.groupValues[3])
                        }
                        a = am.range.last + 1
                    }
                    if (a < attrs.length) {
                        withStyle(SpanStyle(color = CODE_FG)) {
                            append(attrs.substring(a))
                        }
                    }
                }
                if (slashClose.isNotEmpty()) {
                    withStyle(SpanStyle(color = COLOR_PUNCT)) { append(slashClose) }
                }
                withStyle(SpanStyle(color = COLOR_PUNCT)) { append('>') }
            }
        }
        idx = m.range.last + 1
    }
    if (idx < line.length) {
        withStyle(SpanStyle(color = CODE_FG)) { append(line.substring(idx)) }
    }
}

/**
 * Hex dump folded under a header. Reuses [CodeBlock] when expanded so the
 * hex view shares the same dark / scrollable / selectable chrome.
 */
@Composable
private fun CollapsibleHexBlock(
    pduHex: String,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.feature_signaling_detail_pdu_hex_header),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(
                imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (expanded) {
            CodeBlock(content = AnnotatedString(pduHex))
        }
    }
}
