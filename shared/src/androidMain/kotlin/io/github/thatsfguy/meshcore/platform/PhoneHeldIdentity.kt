package io.github.thatsfguy.meshcore.platform

import io.github.thatsfguy.meshcore.protocol.PhoneHeldIdentitySession

/** Start a fresh, memory-only research identity using Android's cryptographic provider. */
fun openPhoneHeldIdentity(optedIn: Boolean = false): PhoneHeldIdentitySession =
    PhoneHeldIdentitySession.createOptIn(AndroidCryptoProvider(), optedIn)
