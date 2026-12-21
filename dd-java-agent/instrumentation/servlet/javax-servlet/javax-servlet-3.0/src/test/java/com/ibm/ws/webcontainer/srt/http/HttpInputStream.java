package com.ibm.ws.webcontainer.srt.http;

import java.io.ByteArrayInputStream;
import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;

/** Test fake of traditional WebSphere's own request input stream type. */
public class HttpInputStream extends ServletInputStream {
  private final ByteArrayInputStream in;

  public HttpInputStream(byte[] body) {
    this.in = new ByteArrayInputStream(body);
  }

  @Override
  public int read() {
    return in.read();
  }

  public boolean isFinished() {
    return in.available() == 0;
  }

  public boolean isReady() {
    return true;
  }

  public void setReadListener(ReadListener readListener) {}
}
