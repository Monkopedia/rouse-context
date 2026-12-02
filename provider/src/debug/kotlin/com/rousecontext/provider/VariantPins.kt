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
}
