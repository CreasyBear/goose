package com.noop.readmodel

/** A tap on an installed widget or a notification is scoped to the live store that published it. */
data class WidgetLink(val generation: Long, val action: String) {
    fun current(value: Long): Boolean = generation > 0 && generation == value
    fun encode(): String = "live:$generation:$action"

    companion object {
        fun decode(token: String): WidgetLink? {
            if (!token.startsWith("live:")) return null
            val body = token.removePrefix("live:")
            val generation = body.substringBefore(':').toLongOrNull() ?: return null
            val action = body.substringAfter(':', "")
            return WidgetLink(generation, action).takeIf { action.isNotBlank() && it.encode() == token }
        }
    }
}
