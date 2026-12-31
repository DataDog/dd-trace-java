package datadog.trace.instrumentation.aws.v2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsCredentials;

/**
 * Reads the account from a credentials class that is not public, through its public interface.
 */
class NonPublicCredentialsAccountTest {
  @Test
  void readsTheAccountFromAPrivateCredentialsClass() {
    assertEquals(
        "123456789012",
        AwsSdkClientDecorator.credentialsAccountId(new PrivateCredentials())
    );
  }

  @Test
  void readsTheAccountFromAPackagePrivateCredentialsClass() {
    assertEquals(
        "123456789012",
        AwsSdkClientDecorator.credentialsAccountId(new PackagePrivateCredentials())
    );
  }

  private static final class PrivateCredentials implements AwsCredentials {
    @Override
    public String accessKeyId() {
      return "key";
    }

    @Override
    public String secretAccessKey() {
      return "secret";
    }

    @Override
    public Optional<String> accountId() {
      return Optional.of("123456789012");
    }
  }
}

final class PackagePrivateCredentials implements AwsCredentials {
  @Override
  public String accessKeyId() {
    return "key";
  }

  @Override
  public String secretAccessKey() {
    return "secret";
  }

  @Override
  public Optional<String> accountId() {
    return Optional.of("123456789012");
  }
}
