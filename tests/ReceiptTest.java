package org.moi.googlebilling;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;

// Offline fixture. Exercise the wire format with a disposable key.
public final class ReceiptTest {
    public static void main(String[] args) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        String key = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        String json = "{\"productId\":\"sample\"}";
        Signature signer = Signature.getInstance("SHA1withRSA");
        signer.initSign(pair.getPrivate());
        signer.update(json.getBytes(StandardCharsets.UTF_8));
        String signature = Base64.getEncoder().encodeToString(signer.sign());
        if (!GoogleBilling.verify(key, json, signature)
                || GoogleBilling.verify(key, json + " ", signature)
                || GoogleBilling.verify("", json, signature)
                || GoogleBilling.verify(key, json, null)
                || GoogleBilling.verify(key, json, "!")) {
            throw new AssertionError("Unexpected receipt result");
        }
        System.out.println("PASS verified and altered receipts");
    }
}
