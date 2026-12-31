package com.termux.api.apis;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.termux.api.util.ResultReturner;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Key;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.KeyStoreSpi;
import java.security.PrivateKey;
import java.security.Provider;
import java.security.ProviderException;
import java.security.PublicKey;
import java.security.Security;
import java.security.Signature;
import java.security.SignatureSpi;
import java.security.cert.Certificate;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, application = Application.class, shadows = KeystoreApiTest.CliResult.class)
public class KeystoreApiTest {
    private static final String ALGORITHM = "SHA256withRSA";
    private static final String FAILING_ALGORITHM = "FailingSignature";
    private static final String ALIAS = "signing-key";
    private static KeyPair keyPair;
    private final Provider provider = new TestProvider();

    @Rule public final TemporaryFolder files = new TemporaryFolder();

    @Before public void installInMemoryKeystore() throws Exception {
        if (keyPair == null) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            keyPair = generator.generateKeyPair();
        }
        assertTrue(Security.addProvider(provider) > 0);
    }

    @After public void removeInMemoryKeystore() {
        if (Security.getProvider(provider.getName()) == provider) {
            Security.removeProvider(provider.getName());
        }
        CliResult.input = InputStream.nullInputStream();
        CliResult.output = null;
    }

    @Test public void missingAndUnknownCommandReturnCliErrors() {
        assertTrue(call(new Intent()).contains("No keystore command"));
        assertTrue(call(command("signn")).contains("Unknown keystore command: signn"));
    }

    @Test public void generateAndDeleteRequireTheirArguments() {
        Intent generate = command("generate");
        assertTrue(call(generate).contains("No key alias"));
        generate.putExtra("alias", ALIAS);
        assertTrue(call(generate).contains("No key algorithm"));
        generate.putExtra("algorithm", "EC");
        assertTrue(call(generate).contains("No elliptic curve"));
        generate.putExtra("algorithm", "not-an-algorithm");
        assertTrue(call(generate).contains("Cannot generate key"));
        assertTrue(call(command("delete").putExtra("alias", "")).contains("No key alias"));
    }

    @Test public void signingRequiresAliasAlgorithmAndPrivateKey() {
        assertTrue(call(command("sign")).contains("No key alias"));
        assertTrue(call(command("sign").putExtra("alias", ALIAS)).contains("No signature algorithm"));
        assertTrue(call(signatureCommand("sign").putExtra("alias", "certificate")).contains("No private key"));
    }

    @Test public void signAndVerifyProcessAllChunksThroughEof() throws Exception {
        byte[] payload = new byte[24_000];
        new Random(123).nextBytes(payload);

        CliResult.input = chunkedInput(payload);
        byte[] signed = Base64.getDecoder().decode(call(signatureCommand("sign")));
        Signature independent = Signature.getInstance(ALGORITHM);
        independent.initVerify(keyPair.getPublic());
        independent.update(payload);
        assertTrue("The CLI signature must cover all input chunks", independent.verify(signed));

        Path signatureFile = files.newFile().toPath();
        Files.write(signatureFile, signed);
        CliResult.input = chunkedInput(payload);
        assertEquals("true", call(verify(signatureFile)));
        payload[payload.length - 1] ^= 1;
        CliResult.input = chunkedInput(payload);
        assertEquals("false", call(verify(signatureFile)));
    }

    @Test public void verifyWithoutSignaturePathReturnsCliError() {
        assertTrue(call(signatureCommand("verify")).contains("No signature file"));
    }

    @Test public void verifyReadsAtMostOneBoundedSignatureAndReturnsFalseOnce() throws Exception {
        Path signatureFile = files.newFile().toPath();
        assertEquals("false", call(verify(signatureFile)));
        Files.write(signatureFile, new byte[64 * 1024 + 1]);
        assertEquals("false", call(verify(signatureFile)));
        try (RandomAccessFile largeFile = new RandomAccessFile(signatureFile.toFile(), "rw")) {
            largeFile.setLength(1L + Integer.MAX_VALUE);
        }
        assertEquals("false", call(verify(signatureFile)));
    }

    @Test public void verifyWithoutCertificateReturnsCliError() throws Exception {
        Path signatureFile = files.newFile().toPath();
        Files.write(signatureFile, new byte[] { 1 });
        assertTrue(call(verify(signatureFile).putExtra("alias", "absent")).contains("No certificate"));
    }

    @Test public void verifyRejectsMissingAndNonFileSignaturePaths() {
        assertTrue(call(verify(files.getRoot().toPath().resolve("missing.sig"))).startsWith("ERROR: Cannot read signature file"));
        assertTrue(call(verify(files.getRoot().toPath())).startsWith("ERROR: Cannot read signature file"));
    }

    @Test public void signAndVerifyReportUnsupportedSignatureAlgorithms() throws Exception {
        String unsupported = "UnregisteredSignatureAlgorithm";
        Path signature = Files.write(files.newFile().toPath(), new byte[] { 1 });
        assertTrue(call(signatureCommand("sign").putExtra("algorithm", unsupported)).startsWith("ERROR: Cannot sign data"));
        assertTrue(call(verify(signature).putExtra("algorithm", unsupported)).startsWith("ERROR: Cannot verify data"));
    }

    @Test public void signingReturnsProviderFailureToCli() {
        assertEquals("ERROR: Cannot sign data: signing provider unavailable",
            call(signatureCommand("sign").putExtra("algorithm", FAILING_ALGORITHM)));
    }

    @Test public void verificationReturnsProviderFailureToCli() throws Exception {
        Path signature = Files.write(files.newFile().toPath(), new byte[] { 1 });
        assertEquals("ERROR: Cannot verify data: verification provider unavailable",
            call(verify(signature).putExtra("algorithm", FAILING_ALGORITHM)));
    }

    private static String call(Intent intent) {
        CliResult.output = null;
        KeystoreAPI.onReceive(null, RuntimeEnvironment.getApplication(), intent);
        assertNotNull("The CLI never received a response", CliResult.output);
        return CliResult.output.stripTrailing();
    }

    private static Intent command(String operation) {
        return new Intent().putExtra("command", operation);
    }

    private static Intent signatureCommand(String operation) {
        return command(operation).putExtra("alias", ALIAS).putExtra("algorithm", ALGORITHM);
    }

    private static Intent verify(Path signature) {
        return signatureCommand("verify").putExtra("signature", signature.toString());
    }

    private static InputStream chunkedInput(byte[] bytes) {
        return new ByteArrayInputStream(bytes) {
            private int reads;

            @Override public synchronized int read(byte[] buffer, int offset, int length) {
                assertTrue(length <= 8192);
                return ++reads == 2 ? 0 : super.read(buffer, offset, Math.min(length, 1337));
            }
        };
    }

    @Implements(value = ResultReturner.class, isInAndroidSdk = false)
    public static class CliResult {
        static InputStream input = InputStream.nullInputStream();
        static String output;

        @Implementation protected static void returnData(BroadcastReceiver receiver, Context context, Intent intent,
                ResultReturner.ResultWriter writer, Runnable onFinished)
                throws Exception {
            if (writer instanceof ResultReturner.WithInput withInput) {
                withInput.setInput(input);
            }
            StringWriter stdout = new StringWriter();
            writer.writeResult(new PrintWriter(stdout));
            output = stdout.toString();
            if (onFinished != null) onFinished.run();
        }
    }

    private static class TestProvider extends Provider {
        private static final long serialVersionUID = 1L;
        TestProvider() {
            super("AndroidKeyStore", 1.0, "In-memory keystore for CLI tests");
            put("KeyStore.AndroidKeyStore", TestKeyStore.class.getName());
            put("Signature." + FAILING_ALGORITHM, FailingSignature.class.getName());
        }
    }

    public static class FailingSignature extends SignatureSpi {
        @Override protected void engineInitVerify(PublicKey key) { }
        @Override protected void engineInitSign(PrivateKey key) { }
        @Override protected void engineUpdate(byte data) { }
        @Override protected void engineUpdate(byte[] data, int offset, int length) { }

        @Override protected byte[] engineSign() {
            throw new ProviderException("signing provider unavailable");
        }

        @Override protected boolean engineVerify(byte[] signature) {
            throw new ProviderException("verification provider unavailable");
        }

        // Required abstract overrides on java.security.SignatureSpi.
        @SuppressWarnings("deprecation")
        @Override protected void engineSetParameter(String parameter, Object value) { throw new UnsupportedOperationException(); }
        // Required abstract override on java.security.SignatureSpi.
        @SuppressWarnings("deprecation")
        @Override protected Object engineGetParameter(String parameter) { throw new UnsupportedOperationException(); }
    }

    public static class TestKeyStore extends KeyStoreSpi {
        private static final String CERTIFICATE_ALIAS = "certificate";

        @Override public KeyStore.Entry engineGetEntry(String alias, KeyStore.ProtectionParameter protection) {
            if (engineIsKeyEntry(alias)) {
                return new KeyStore.PrivateKeyEntry(keyPair.getPrivate(), engineGetCertificateChain(alias));
            }
            if (engineIsCertificateEntry(alias)) {
                return new KeyStore.TrustedCertificateEntry(engineGetCertificate(alias));
            }
            return null;
        }

        @Override public Key engineGetKey(String alias, char[] password) {
            return ALIAS.equals(alias) ? keyPair.getPrivate() : null;
        }

        @Override public Certificate engineGetCertificate(String alias) {
            if (!engineContainsAlias(alias)) return null;
            return new Certificate("test") {
                @Override public PublicKey getPublicKey() { return keyPair.getPublic(); }
                @Override public byte[] getEncoded() { throw new UnsupportedOperationException(); }
                @Override public void verify(PublicKey key) { throw new UnsupportedOperationException(); }
                @Override public void verify(PublicKey key, String provider) { throw new UnsupportedOperationException(); }
                @Override public String toString() { return alias; }
            };
        }

        @Override public Certificate[] engineGetCertificateChain(String alias) {
            return engineIsKeyEntry(alias) ? new Certificate[] { engineGetCertificate(alias) } : null;
        }

        @Override public boolean engineContainsAlias(String alias) {
            return engineIsKeyEntry(alias) || engineIsCertificateEntry(alias);
        }

        @Override public boolean engineIsKeyEntry(String alias) { return ALIAS.equals(alias); }
        @Override public boolean engineIsCertificateEntry(String alias) { return CERTIFICATE_ALIAS.equals(alias); }
        @Override public Enumeration<String> engineAliases() { return Collections.enumeration(List.of(ALIAS, CERTIFICATE_ALIAS)); }
        @Override public int engineSize() { return 2; }
        @Override public void engineLoad(InputStream stream, char[] password) { }
        @Override public void engineDeleteEntry(String alias) throws KeyStoreException { throw new KeyStoreException(); }
        @Override public Date engineGetCreationDate(String alias) { throw new UnsupportedOperationException(); }
        @Override public String engineGetCertificateAlias(Certificate certificate) { throw new UnsupportedOperationException(); }
        @Override public void engineSetCertificateEntry(String alias, Certificate certificate) { throw new UnsupportedOperationException(); }
        @Override public void engineSetKeyEntry(String alias, byte[] key, Certificate[] chain) { throw new UnsupportedOperationException(); }
        @Override public void engineSetKeyEntry(String alias, Key key, char[] password, Certificate[] chain) { throw new UnsupportedOperationException(); }
        @Override public void engineStore(OutputStream stream, char[] password) { throw new UnsupportedOperationException(); }
    }
}
