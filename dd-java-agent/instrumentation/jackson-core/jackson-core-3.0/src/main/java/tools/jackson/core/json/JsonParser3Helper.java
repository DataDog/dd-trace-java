package tools.jackson.core.json;

import tools.jackson.core.sym.ByteQuadsCanonicalizer3Helper;

public final class JsonParser3Helper {
  private JsonParser3Helper() {}

  public static boolean fetchInterner(UTF8StreamJsonParser jsonParser) {
    return ByteQuadsCanonicalizer3Helper.fetchInterner(jsonParser._symbols);
  }
}
