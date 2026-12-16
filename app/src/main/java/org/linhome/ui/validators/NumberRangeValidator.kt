package org.linhome.ui.validators

import android.text.TextUtils
import org.linhome.customisation.Texts

class NumberRangeValidator(
    private val min: Long,
    private val max: Long,
    errorTextKey: String
) : GenericStringValidator(errorTextKey) {
    override fun validity(s: CharSequence): Pair<Boolean, String?> {
        if (TextUtils.isEmpty(s))
            return Pair(false, Texts.get("input_invalid_empty_field"))
        if (!"^[0-9]+$".toRegex().matches(s))
            return Pair(false, errorText)
        val value = s.toString().toLongOrNull()
        if (value == null || value < min || value > max)
            return Pair(false, errorText)
        return Pair(true, null)
    }
}
