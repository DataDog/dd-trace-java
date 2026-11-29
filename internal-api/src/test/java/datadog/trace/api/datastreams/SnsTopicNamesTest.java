package datadog.trace.api.datastreams;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.tabletest.junit.TableTest;

class SnsTopicNamesTest {

  @TableTest({
    "Scenario                | Arn                                                                  | Expected Topic Name",
    "standard topic          | 'arn:aws:sns:us-east-1:123456789012:orders'                          | orders             ",
    "FIFO topic              | 'arn:aws:sns:us-east-1:123456789012:orders.fifo'                     | orders.fifo        ",
    "GovCloud partition      | 'arn:aws-us-gov:sns:us-gov-west-1:123456789012:orders'               | orders             ",
    "APNS endpoint           | 'arn:aws:sns:us-east-1:123456789012:endpoint/APNS/my-app/1a2b-3c4d'  | my-app             ",
    "APNS sandbox endpoint   | 'arn:aws:sns:us-east-1:123456789012:endpoint/APNS_SANDBOX/my-app/1a' | my-app             ",
    "FCM endpoint            | 'arn:aws:sns:us-east-1:123456789012:endpoint/GCM/my-app/5e3e9847'    | my-app             ",
    "endpoint without app    | 'arn:aws:sns:us-east-1:123456789012:endpoint/APNS'                   |                    ",
    "endpoint without id     | 'arn:aws:sns:us-east-1:123456789012:endpoint/APNS/my-app'            |                    ",
    "endpoint with empty app | 'arn:aws:sns:us-east-1:123456789012:endpoint/APNS//1a2b'             |                    ",
    "ARN with empty resource | 'arn:aws:sns:us-east-1:123456789012:'                                |                    ",
    "bare topic name         | orders                                                               | orders             ",
    "no ARN                  |                                                                      |                    "
  })
  void topicNameFromArn(String arn, String expectedTopicName) {
    assertEquals(expectedTopicName, SnsTopicNames.fromArn(arn));
  }
}
