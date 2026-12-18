import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.URI;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import javax.net.ssl.HttpsURLConnection;

/** Installs and checks the CI image certificates; also runs on Java 7. */
public class Certificates {
  private static final Path CERTIFICATES = Paths.get("/usr/local/share/ca-certificates/datadog");
  private static final char[] PASSWORD = "changeit".toCharArray();

  public static void main(String[] args) throws Exception {
    if (args[0].equals("https")) {
      checkCertificates(
          truststore(Paths.get(System.getProperty("java.home"))), certificates(CERTIFICATES));
      HttpsURLConnection connection =
          (HttpsURLConnection) URI.create(args[1]).toURL().openConnection();
      connection.setConnectTimeout(10000);
      connection.setReadTimeout(10000);
      connection.setRequestMethod("HEAD");
      try {
        if (connection.getResponseCode() < 0) {
          throw new IllegalStateException("No HTTP response from " + args[1]);
        }
      } finally {
        connection.disconnect();
      }
      return;
    }

    List<Path> jdks = directories(Paths.get("/usr/lib/jvm"));
    if (args[0].equals("install")) {
      install(jdks, certificates(CERTIFICATES));
    } else if (args[0].equals("check")) {
      for (Path jdk : jdks) {
        System.out.println("Checking certificates and HTTPS with " + jdk);
        run(
            jdk.resolve("bin/java").toString(),
            "-Dhttps.protocols=TLSv1.2",
            "-cp",
            System.getProperty("java.class.path"),
            "Certificates",
            "https",
            args[1]);
      }
    } else {
      throw new IllegalArgumentException("Expected install, check or https");
    }
  }

  static void install(List<Path> jdks, TreeMap<String, Certificate> certificates) throws Exception {
    Set<Path> installed = new HashSet<Path>();
    for (Path jdk : jdks) {
      Path store = truststore(jdk).toRealPath();
      if (!installed.add(store)) {
        continue;
      }
      KeyStore existing = load(store);
      Set<Certificate> original = contents(existing);
      Set<Certificate> trusted = new HashSet<Certificate>(original);
      // JKS lets Java 7 keytool read the temporary certificate bundle.
      KeyStore additions = KeyStore.getInstance("JKS");
      additions.load(null, PASSWORD);
      for (String fingerprint : certificates.keySet()) {
        Certificate certificate = certificates.get(fingerprint);
        if (trusted.add(certificate)) {
          additions.setCertificateEntry("datadog-" + fingerprint, certificate);
        }
      }
      if (additions.size() > 0) {
        Path bundle = Files.createTempFile("datadog-ca-", ".jks");
        try {
          try (OutputStream output = Files.newOutputStream(bundle)) {
            additions.store(output, PASSWORD);
          }
          run(
              jdk.resolve("bin/keytool").toString(),
              "-importkeystore",
              "-noprompt",
              "-srckeystore",
              bundle.toString(),
              "-srcstoretype",
              "JKS",
              "-srcstorepass",
              "changeit",
              "-destkeystore",
              store.toString(),
              "-deststoretype",
              existing.getType(),
              "-deststorepass",
              "changeit");
        } finally {
          Files.delete(bundle);
        }
      }
      if (!contents(load(store)).containsAll(original)) {
        throw new IllegalStateException("Existing certificates changed in " + store);
      }
      checkCertificates(store, certificates);
    }
  }

  private static void checkCertificates(Path store, TreeMap<String, Certificate> expected)
      throws Exception {
    if (!contents(load(store)).containsAll(expected.values())) {
      throw new IllegalStateException("Datadog certificates missing from " + store);
    }
  }

  private static Set<Certificate> contents(KeyStore store) throws Exception {
    Set<Certificate> certificates = new HashSet<Certificate>();
    for (String alias : Collections.list(store.aliases())) {
      certificates.add(store.getCertificate(alias));
    }
    return certificates;
  }

  private static KeyStore load(Path store) throws Exception {
    // Keep the JDK's JKS or PKCS12 format; keytool performs the actual imports.
    String type;
    try (DataInputStream input = new DataInputStream(Files.newInputStream(store))) {
      type = input.readInt() == 0xfeedfeed ? "JKS" : "PKCS12";
    }
    KeyStore result = KeyStore.getInstance(type);
    try (InputStream input = Files.newInputStream(store)) {
      result.load(input, PASSWORD);
    }
    return result;
  }

  private static Path truststore(Path jdk) throws Exception {
    Path security =
        Files.isDirectory(jdk.resolve("jre"))
            ? jdk.resolve("jre/lib/security/cacerts")
            : jdk.resolve("lib/security/cacerts");
    if (!Files.isRegularFile(security)
        || !Files.isReadable(security)
        || Files.size(security) == 0) {
      throw new IllegalStateException("Unreadable or missing truststore: " + security);
    }
    return security;
  }

  private static List<Path> directories(Path root) throws Exception {
    List<Path> result = new ArrayList<Path>();
    try (DirectoryStream<Path> entries = Files.newDirectoryStream(root)) {
      for (Path entry : entries) {
        if (Files.isExecutable(entry.resolve("bin/java"))) {
          result.add(entry);
        }
      }
    }
    Collections.sort(result);
    if (result.isEmpty()) {
      throw new IllegalStateException("No JDKs in " + root);
    }
    return result;
  }

  static TreeMap<String, Certificate> certificates(Path root) throws Exception {
    final TreeMap<String, Certificate> result = new TreeMap<String, Certificate>();
    Files.walkFileTree(
        root,
        new SimpleFileVisitor<Path>() {
          @Override
          public FileVisitResult visitFile(Path entry, BasicFileAttributes attributes)
              throws IOException {
            if (entry.toString().endsWith(".crt")) {
              try (InputStream input = Files.newInputStream(entry)) {
                Collection<? extends Certificate> parsed =
                    CertificateFactory.getInstance("X.509").generateCertificates(input);
                if (parsed.isEmpty()) {
                  throw new IllegalStateException("No certificates in " + entry);
                }
                for (Certificate certificate : parsed) {
                  result.put(
                      String.format(
                          "%064x",
                          new BigInteger(
                              1,
                              MessageDigest.getInstance("SHA-256")
                                  .digest(certificate.getEncoded()))),
                      certificate);
                }
              } catch (CertificateException e) {
                throw new IOException("Invalid certificate in " + entry, e);
              } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
              }
            }
            return FileVisitResult.CONTINUE;
          }
        });
    if (result.isEmpty()) {
      throw new IllegalStateException("No CA certificates in " + root);
    }
    return result;
  }

  private static void run(String... command) throws Exception {
    int status = new ProcessBuilder(command).inheritIO().start().waitFor();
    if (status != 0) {
      throw new IllegalStateException(command[0] + " exited with " + status);
    }
  }
}
