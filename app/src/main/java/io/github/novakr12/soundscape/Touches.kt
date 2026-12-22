package io.github.novakr12.soundscape

import android.util.TypedValue
import android.view.View

internal fun View.showTouches() {
    val ripple = TypedValue()
    context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
    setBackgroundResource(ripple.resourceId)
}
