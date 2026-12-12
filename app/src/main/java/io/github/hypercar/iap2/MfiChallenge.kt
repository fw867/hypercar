package io.github.hypercar.iap2

/** A verified leaf determines the nonce length and signature algorithm for this exchange. */
class MfiAccessoryProof internal constructor(
    internal val challengeSize: Int,
    internal val signatureSize: Int? = null,
    internal val algorithm: String? = null,
    internal val publicKey: java.security.PublicKey? = null,
    internal val verify: (ByteArray, ByteArray) -> Unit,
)
