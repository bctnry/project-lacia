package dev.lacia.app.settings

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.widget.RadioButton
import androidx.core.content.ContextCompat
import dev.lacia.app.R

/**
 * A radio row with a title on the first line and a smaller muted explanation on the next.
 * Used by the mid-task report presets and the wake sensitivity choices so both read the same.
 */
fun RadioButton.setTwoLineOption(title: CharSequence, description: CharSequence) {
    val density = resources.displayMetrics.density
    textSize = 16f
    setLineSpacing(density * 2f, 1f)
    val builder = SpannableStringBuilder()
    builder.append(title)
    builder.append("\n")
    val start = builder.length
    builder.append(description)
    builder.setSpan(
        RelativeSizeSpan(13f / 16f),
        start,
        builder.length,
        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
    )
    builder.setSpan(
        ForegroundColorSpan(ContextCompat.getColor(context, R.color.onb_text_secondary)),
        start,
        builder.length,
        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
    )
    text = builder
}
