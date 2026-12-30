package com.termux.api.apis;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.JsonWriter;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.api.util.ResultReturner.ResultJsonWriter;
import com.termux.api.util.ResultReturner.WithInput;
import com.termux.shared.logger.Logger;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.security.GeneralSecurityException;
import java.security.InvalidAlgorithmParameterException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.KeyStore.Entry;
import java.security.KeyStore.PrivateKeyEntry;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.ProviderException;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.RSAKeyGenParameterSpec;
import java.util.Enumeration;

public class KeystoreAPI {

    private static final String LOG_TAG = "KeystoreAPI";

    // this is the only provider name that is supported by Android
    private static final String PROVIDER = "AndroidKeyStore";
    private static final int MAX_SIGNATURE_BYTES = 64 * 1024;

    public static void onReceive(TermuxApiReceiver apiReceiver, Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        String command = intent.getStringExtra("command");
        switch (command) {
            case "list" -> listKeys(apiReceiver, context, intent);
            case "generate" -> generateKey(apiReceiver, context, intent);
            case "delete" -> deleteKey(apiReceiver, context, intent);
            case "sign" -> signData(apiReceiver, context, intent);
            case "verify" -> verifyData(apiReceiver, context, intent);
            case null, default -> ResultReturner.returnData(apiReceiver, context, intent, out -> out.println(
                    command == null || command.isEmpty()
                            ? "No keystore command specified" : "Unknown keystore command: " + command));
        }
    }

    /**
     * List the keys inside the keystore.<br>
     * Optional intent extras:
     * <ul>
     *     <li>detailed: if set, key parameters (modulus etc.) are included in the response</li>
     * </ul>
     */
    private static void listKeys(TermuxApiReceiver apiReceiver, Context context, final Intent intent) {
        ResultReturner.returnData(apiReceiver, context, intent, new ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws GeneralSecurityException, IOException {
                KeyStore keyStore = getKeyStore();
                Enumeration<String> aliases = keyStore.aliases();
                boolean detailed = intent.getBooleanExtra("detailed", false);

                out.beginArray();
                while (aliases.hasMoreElements()) {
                    out.beginObject();

                    String alias = aliases.nextElement();
                    out.name("alias").value(alias);

                    Entry entry = keyStore.getEntry(alias, null);
                    if (entry instanceof PrivateKeyEntry) {
                        printPrivateKey(out, (PrivateKeyEntry) entry, detailed);
                    }

                    out.endObject();
                }
                out.endArray();
            }
        });
    }

    /**
     * Helper function for printing the parameters of a given key.
     */
    private static void printPrivateKey(JsonWriter out, PrivateKeyEntry entry, boolean detailed)
            throws GeneralSecurityException, IOException {
        PrivateKey privateKey = entry.getPrivateKey();
        String algorithm = privateKey.getAlgorithm();
        KeyInfo keyInfo = KeyFactory.getInstance(algorithm).getKeySpec(privateKey, KeyInfo.class);

        PublicKey publicKey = entry.getCertificate().getPublicKey();

        out.name("algorithm").value(algorithm);
        out.name("size").value(keyInfo.getKeySize());

        if (detailed && publicKey instanceof RSAPublicKey) {
            RSAPublicKey rsa = (RSAPublicKey) publicKey;
            // convert to hex
            out.name("modulus").value(rsa.getModulus().toString(16));
            out.name("exponent").value(rsa.getPublicExponent().toString(16));
        }
        if (detailed && publicKey instanceof ECPublicKey) {
            ECPublicKey ec = (ECPublicKey) publicKey;
            // convert to hex
            out.name("x").value(ec.getW().getAffineX().toString(16));
            out.name("y").value(ec.getW().getAffineY().toString(16));
        }

        int securityLevel = keyInfo.getSecurityLevel();
        boolean insideSecureHardware = securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT
                || securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX;
        out.name("inside_secure_hardware").value(insideSecureHardware);

        out.name("user_authentication");

        out.beginObject();
        out.name("required").value(keyInfo.isUserAuthenticationRequired());

        out.name("enforced_by_secure_hardware");
        out.value(keyInfo.isUserAuthenticationRequirementEnforcedBySecureHardware());

        int validityDuration = keyInfo.getUserAuthenticationValidityDurationSeconds();
        if (validityDuration >= 0) {
            out.name("validity_duration_seconds").value(validityDuration);
        }
        out.endObject();
    }

    /**
     * Permanently delete a key from the keystore.<br>
     * Required intent extras:
     * <ul>
     *     <li>alias: key alias</li>
     * </ul>
     */
    private static void deleteKey(TermuxApiReceiver apiReceiver, Context context, final Intent intent) {
        ResultReturner.returnData(apiReceiver, context, intent, out -> {
            String alias = intent.getStringExtra("alias");
            if (alias == null || alias.isEmpty()) {
                out.println("No key alias specified");
                return;
            }
            // unfortunately this statement does not return anything
            // nor does it throw an exception if the alias does not exist
            getKeyStore().deleteEntry(alias);
        });
    }

    /**
     * Create a new key inside the keystore.<br>
     * Required intent extras:
     * <ul>
     *     <li>alias: key alias</li>
     *     <li>
     *         algorithm: key algorithm, should be one of the KeyProperties.KEY_ALGORITHM_*
     *         values, for example {@link KeyProperties#KEY_ALGORITHM_RSA} or
     *         {@link KeyProperties#KEY_ALGORITHM_EC}.
     *     </li>
     *     <li>
     *         purposes: purposes of this key, should be a combination of
     *         KeyProperties.PURPOSE_*, for example 12 for
     *         {@link KeyProperties#PURPOSE_SIGN}+{@link KeyProperties#PURPOSE_VERIFY}
     *     </li>
     *     <li>
     *         digests: set of hashes this key can be used with, should be an array of
     *         KeyProperties.DIGEST_* values, for example
     *         {@link KeyProperties#DIGEST_SHA256} and {@link KeyProperties#DIGEST_SHA512}
     *     </li>
     *     <li>size: key size, only used for RSA keys</li>
     *     <li>curve: elliptic curve name, only used for EC keys</li>
     *     <li>
     *         userValidity: number of seconds where it is allowed to use this key for signing
     *         after unlocking the device (re-locking and unlocking restarts the timer), if set to 0
     *         this feature is disabled (i.e. the key can be used anytime)
     *     </li>
     * </ul>
     */
    // CLI `purposes` bitmask and `digests` array come from termux-keystore intent extras at runtime.
    @SuppressLint("WrongConstant")
    private static void generateKey(TermuxApiReceiver apiReceiver, Context context, final Intent intent) {
        ResultReturner.returnData(apiReceiver, context, intent, out -> {
            String alias = intent.getStringExtra("alias");
            String algorithm = intent.getStringExtra("algorithm");
            if (alias == null || alias.isEmpty()) {
                out.println("No key alias specified");
                return;
            }
            if (algorithm == null || algorithm.isBlank()) {
                out.println("No key algorithm specified");
                return;
            }
            int purposes = intent.getIntExtra("purposes", 0);
            String[] digests = intent.getStringArrayExtra("digests");
            int size = intent.getIntExtra("size", 2048);
            String curve = intent.getStringExtra("curve");
            int userValidity = intent.getIntExtra("validity", 0);

            KeyGenParameterSpec.Builder builder =
                    new KeyGenParameterSpec.Builder(alias, purposes);

            builder.setDigests(digests);
            if (KeyProperties.KEY_ALGORITHM_RSA.equalsIgnoreCase(algorithm)) {
                // only the exponent 65537 is supported for now
                builder.setAlgorithmParameterSpec(
                        new RSAKeyGenParameterSpec(size, RSAKeyGenParameterSpec.F4));
                builder.setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1);
            }

            if (KeyProperties.KEY_ALGORITHM_EC.equalsIgnoreCase(algorithm)) {
                if (curve == null || curve.isBlank()) {
                    out.println("No elliptic curve specified");
                    return;
                }
                builder.setAlgorithmParameterSpec(new ECGenParameterSpec(curve));
            }

            if (userValidity > 0) {
                builder.setUserAuthenticationRequired(true);
                builder.setUserAuthenticationParameters(userValidity,
                        KeyProperties.AUTH_DEVICE_CREDENTIAL | KeyProperties.AUTH_BIOMETRIC_STRONG);
            }

            try {
                KeyPairGenerator generator = KeyPairGenerator.getInstance(algorithm, PROVIDER);
                generator.initialize(builder.build());
                generator.generateKeyPair();
            } catch (NoSuchAlgorithmException | InvalidAlgorithmParameterException e) {
                out.println("Cannot generate key: " + e.getMessage());
            }
        });
    }

    /**
     * Sign a given byte stream. The file is read from stdin and the signature is output to stdout.
     * The output is encoded using base64.<br>
     * Required intent extras:
     * <ul>
     *     <li>alias: key alias</li>
     *     <li>
     *         algorithm: key algorithm and hash combination to use, e.g. SHA512withRSA
     *         (the full list can be found at
     *         <a href="https://developer.android.com/training/articles/keystore#SupportedSignatures">
     *         the Android documentation</a>)
     *     </li>
     * </ul>
     */
    private static void signData(TermuxApiReceiver apiReceiver, Context context, final Intent intent) {
        ResultReturner.returnData(apiReceiver, context, intent, new WithInput() {
            @Override
            public void writeResult(PrintWriter out) {
                String alias = intent.getStringExtra("alias");
                String algorithm = intent.getStringExtra("algorithm");
                if (!checkSignatureArguments(out, alias, algorithm)) return;

                try {
                    if (!(getKeyStore().getEntry(alias, null) instanceof PrivateKeyEntry key)) {
                        out.println("No private key for alias: " + alias);
                        return;
                    }
                    Signature signature = Signature.getInstance(algorithm);
                    signature.initSign(key.getPrivateKey());
                    updateSignature(signature, in);
                    byte[] outputData = signature.sign();

                    out.write(Base64.encodeToString(outputData, Base64.NO_WRAP));
                } catch (GeneralSecurityException | IllegalArgumentException | IOException | ProviderException e) {
                    out.println("ERROR: Cannot sign data: " + e.getLocalizedMessage());
                }
            }
        });
    }

    /**
     * Verify a given byte stream along with a signature file.
     * The file is read from stdin, and a "true" or "false" message is printed to the stdout.<br>
     * Required intent extras:
     * <ul>
     *     <li>alias: key alias</li>
     *     <li>
     *         algorithm: key algorithm and hash combination that was used to create this signature,
     *         e.g. SHA512withRSA (the full list can be found at
     *         <a href="https://developer.android.com/training/articles/keystore#SupportedSignatures">
     *         the Android documentation</a>)
     *     </li>
     *     <li>signature: path of the signature file</li>
     * </ul>
     */
    private static void verifyData(TermuxApiReceiver apiReceiver, Context context, final Intent intent) {
        ResultReturner.returnData(apiReceiver, context, intent, new WithInput() {
            @Override
            public void writeResult(PrintWriter out) {
                String alias = intent.getStringExtra("alias");
                String algorithm = intent.getStringExtra("algorithm");
                if (!checkSignatureArguments(out, alias, algorithm)) return;
                String path = intent.getStringExtra("signature");
                if (path == null || path.isEmpty()) {
                    out.println("No signature file specified");
                    return;
                }

                File file = new File(path);
                if (!file.isFile() || !file.canRead()) {
                    out.println("ERROR: Cannot read signature file: " + path);
                    return;
                }
                byte[] signatureData;
                try (InputStream signatureFile = new FileInputStream(file)) {
                    signatureData = signatureFile.readNBytes(MAX_SIGNATURE_BYTES + 1);
                } catch (IOException e) {
                    out.println("ERROR: Cannot read signature file: " + path + ": " + e.getLocalizedMessage());
                    return;
                }
                if (signatureData.length == 0 || signatureData.length > MAX_SIGNATURE_BYTES) {
                    out.println(false);
                    return;
                }

                try {
                    Certificate certificate = getKeyStore().getCertificate(alias);
                    if (certificate == null) {
                        out.println("No certificate for alias: " + alias);
                        return;
                    }
                    Signature signature = Signature.getInstance(algorithm);
                    signature.initVerify(certificate.getPublicKey());
                    updateSignature(signature, in);
                    out.println(signature.verify(signatureData));
                } catch (GeneralSecurityException | IllegalArgumentException | IOException | ProviderException e) {
                    out.println("ERROR: Cannot verify data: " + e.getLocalizedMessage());
                }
            }
        });
    }

    private static boolean checkSignatureArguments(PrintWriter out, String alias, String algorithm) {
        if (alias == null || alias.isEmpty()) {
            out.println("No key alias specified");
            return false;
        }
        if (algorithm == null || algorithm.isBlank()) {
            out.println("No signature algorithm specified");
            return false;
        }
        return true;
    }

    /**
     * Set up and return the keystore.
     */
    private static KeyStore getKeyStore() throws GeneralSecurityException, IOException {
        KeyStore keyStore = KeyStore.getInstance(PROVIDER);
        keyStore.load(null);
        return keyStore;
    }


    private static void updateSignature(Signature signature, InputStream stream)
            throws GeneralSecurityException, IOException {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = stream.read(buffer)) != -1) {
            signature.update(buffer, 0, read);
        }
    }

}
