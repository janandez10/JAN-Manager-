package com.jantech.janmanager;

import com.android.apksig.ApkSigner;

import java.io.File;
import java.io.InputStream;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Collections;

/** Signs rebuilt APKs with the key bundled in the program (v1 + v2). */
public final class DesktopSign implements Engine.Signer {
    private final PrivateKey key;
    private final X509Certificate cert;

    public DesktopSign() throws Exception {
        byte[] k;
        try (InputStream in = DesktopSign.class.getResourceAsStream("/keys/key.pk8")) { k = Engine.readAll(in); }
        key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(k));
        try (InputStream in = DesktopSign.class.getResourceAsStream("/keys/cert.der")) {
            cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    @Override public void sign(File in, File out) throws Exception {
        ApkSigner.SignerConfig cfg = new ApkSigner.SignerConfig.Builder("JAN", key, Collections.singletonList(cert)).build();
        new ApkSigner.Builder(Collections.singletonList(cfg))
                .setInputApk(in).setOutputApk(out).setMinSdkVersion(26)
                .setV1SigningEnabled(true).setV2SigningEnabled(true).setV3SigningEnabled(false)
                .build().sign();
    }
}
