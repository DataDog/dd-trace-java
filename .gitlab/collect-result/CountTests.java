import java.io.BufferedInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;

final class CountTests {
  private static final XMLInputFactory FACTORY = newFactory();

  private CountTests() {}

  static TestCounts count(Path path) throws IOException, XMLStreamException {
    var counts = new TestCounts.Accumulator();
    try (var input = new BufferedInputStream(Files.newInputStream(path))) {
      var reader = FACTORY.createXMLStreamReader(input);
      try {
        while (reader.hasNext()) {
          if (reader.next() == XMLStreamConstants.START_ELEMENT) {
            counts.countElement(reader.getLocalName());
          }
        }
      } finally {
        reader.close();
      }
    }
    return counts.totals();
  }

  private static XMLInputFactory newFactory() {
    var factory = XMLInputFactory.newFactory();
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    return factory;
  }
}
