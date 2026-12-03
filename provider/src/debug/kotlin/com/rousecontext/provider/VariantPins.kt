package com.rousecontext.provider

/**
 * DEBUG builds of the library only: additionally trust Rouse debug builds
 * (`com.rousecontext.debug`, signed with the project debug keystore). The
 * release variant's copy of this object is empty, so the published artifact
 * cannot contain this fingerprint. CI greps the release AAR to prove it.
 */
internal object VariantPins {
    private const val ROUSE_DEBUG_CERT_SHA256 =
        "66b58631fcbbe06258e4caafca7b5251ea04eb7126901618ba586c9277dc4eb5"

    val EXTRA_SIGNING_CERT_SHA256: Set<String> = setOf(ROUSE_DEBUG_CERT_SHA256)

    /**
     * The bind permission debug Rouse defines. Release and debug Rouse are
     * signed with different keys, so they cannot both define the release name
     * (the second install fails with INSTALL_FAILED_DUPLICATE_PERMISSION).
     * Debug Rouse therefore defines `${applicationId}.permission.BIND_MCP_PROVIDER`
     * for its own applicationId, which is this name. See
     * docs/design/third-party-providers.md, "Debug builds".
     */
    val EXTRA_BIND_PERMISSIONS: Set<String> =
        setOf("com.rousecontext.debug.permission.BIND_MCP_PROVIDER")
}
