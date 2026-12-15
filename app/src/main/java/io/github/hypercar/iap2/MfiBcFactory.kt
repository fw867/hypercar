package io.github.hypercar.iap2

import java.security.Provider
import java.security.cert.CertificateFactory
import org.bouncycastle.jcajce.provider.asymmetric.x509.CertificateFactory as BcX509

// Direct SPI construction avoids Android's platform BC alias and global provider changes.
// Each parse has its own state. Use the same factory for CertPath and any ECDSA padding retry.
internal class MfiBcFactory : CertificateFactory(BcX509(), LocalProvider, "X.509") {
    @Suppress("DEPRECATION")
    private object LocalProvider : Provider("HyperCarX509", 1.0, "Local MFi certificate parser")
}
