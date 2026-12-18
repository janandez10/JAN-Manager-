package com.jantech.janmanager;

import android.content.Context;
import com.android.apksig.ApkSigner;

import java.io.*;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Collections;

/** Signs rebuilt APKs on the phone with the key shipped inside the app (v1 + v2 schemes). */
public final class ApkSign implements Engine.Signer {
    private final PrivateKey key;
    private final X509Certificate cert;

    public ApkSign(Context c) throws Exception {
        byte[] k = read(c.getAssets().open("keys/key.pk8"));
        key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(k));
        try (InputStream in = c.getAssets().open("keys/cert.der")) {
            cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    private static byte[] read(InputStream in) throws IOException {
        try (InputStream i = in) { return Engine.readAll(i); }
    }

    @Override public void sign(File in, File out) throws Exception {
        ApkSigner.SignerConfig cfg = new ApkSigner.SignerConfig.Builder("JAN", key, Collections.singletonList(cert)).build();
        new ApkSigner.Builder(Collections.singletonList(cfg))
                .setInputApk(in).setOutputApk(out)
                .setMinSdkVersion(26)
                .setV1SigningEnabled(true).setV2SigningEnabled(true).setV3SigningEnabled(false)
                .build().sign();
    }
}
