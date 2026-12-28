package com.ai.assistance.operit.util

/** Limit a preview by code points without splitting a UTF-16 surrogate pair. */
internal fun String.takeCodePoints(limit: Int): String {
    require(limit >= 0)
    if (length <= limit) return this
    return substring(0, offsetByCodePoints(0, minOf(limit, codePointCount(0, length))))
}
