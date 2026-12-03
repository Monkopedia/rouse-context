package com.rousecontext.integrations.external

import com.rousecontext.provider.McpProviderContract

/**
 * A provider's per-tool response limits, from its `TOOL_LIMITS` meta-data
 * (`"<tool>=<bytes>"` items, `"*=<bytes>"` for the default). Every value is
 * clamped to the global ceiling ([McpProviderContract.MAX_RESPONSE_BYTES_CEILING],
 * #844): a provider may declare a lower limit, never a higher one. A tool with
 * no entry and no `*` default gets the ceiling.
 *
 * A response's size is the UTF-8 length of its JSON-encoded `CallToolResult`,
 * i.e. what would cross the wire, base64 for images included.
 */
class ToolLimits private constructor(private val perTool: Map<String, Int>, val defaultLimit: Int) {
    fun limitFor(tool: String): Int = perTool[tool] ?: defaultLimit

    /** The explicitly declared per-tool limits, after clamping (for the enable screen). */
    val declared: Map<String, Int> get() = perTool

    companion object {
        private val CEILING = McpProviderContract.MAX_RESPONSE_BYTES_CEILING

        /** Every tool at the ceiling. */
        val DEFAULT: ToolLimits = ToolLimits(emptyMap(), CEILING)

        /**
         * Parses meta-data items. Malformed items (no `=`, empty name, a value
         * that is not a positive integer) are ignored rather than failing the
         * provider: the ceiling still applies to whatever they meant to cover.
         */
        fun parse(items: List<String>): ToolLimits {
            var default = CEILING
            val perTool = mutableMapOf<String, Int>()
            for (item in items) {
                val name = item.substringBefore('=', missingDelimiterValue = "").trim()
                val bytes = item.substringAfter('=', missingDelimiterValue = "").trim()
                    .toLongOrNull()
                if (name.isEmpty() || bytes == null || bytes <= 0) continue
                val clamped = bytes.coerceAtMost(CEILING.toLong()).toInt()
                if (name == McpProviderContract.TOOL_LIMITS_DEFAULT_KEY) {
                    default = clamped
                } else {
                    perTool[name] = clamped
                }
            }
            return ToolLimits(perTool, default)
        }
    }
}
