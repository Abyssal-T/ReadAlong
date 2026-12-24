package com.example.readalong.ui.reading

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.style.TextDecoration

/** Paint-only emphasis: keeps the EPUB's font metrics, weight, italics and line breaks. */
internal fun readingHighlight(color: Color) = SpanStyle(
    color = color,
    textDecoration = TextDecoration.Underline,
    shadow = Shadow(color.copy(alpha = 0.32f), Offset(0f, 0.8f), 0.4f)
)
