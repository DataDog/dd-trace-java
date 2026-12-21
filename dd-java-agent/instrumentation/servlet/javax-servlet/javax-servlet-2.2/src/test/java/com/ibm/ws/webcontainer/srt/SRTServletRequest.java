package com.ibm.ws.webcontainer.srt;

import static java.util.Collections.emptyEnumeration;
import static java.util.Collections.enumeration;

import com.ibm.ws.webcontainer.srt.http.HttpInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import javax.servlet.RequestDispatcher;
import javax.servlet.ServletInputStream;
import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;

/**
 * Test fake of traditional WebSphere's request, compiled against the Servlet 2.x API. Its {@link
 * #parseParameters()} casts {@link #getInputStream()} to {@link HttpInputStream}, like {@code
 * RequestUtils.getPostBody} does on tWAS.
 */
public class SRTServletRequest implements HttpServletRequest {
  private final byte[] body;
  private final String queryString;
  private final Map<String, String[]> parameters = new LinkedHashMap<>();
  private final Map<String, Object> attributes = new HashMap<>();

  /** When set, {@link #parseParameters()} throws after reading the body. */
  public boolean failParsing;

  /** The body read by the last {@link #parseParameters()} call. */
  public String parsedBody;

  public SRTServletRequest(String body) {
    this(body, null);
  }

  public SRTServletRequest(String body, String queryString) {
    this.body = body.getBytes(StandardCharsets.UTF_8);
    this.queryString = queryString;
  }

  /**
   * Mimics tWAS: {@code (HttpInputStream) getInputStream()}, reads the whole body and merges the
   * query and body parameters.
   */
  public void parseParameters() throws IOException {
    HttpInputStream in = (HttpInputStream) getInputStream();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) != -1) {
      out.write(b);
    }
    parsedBody = new String(out.toByteArray(), StandardCharsets.UTF_8);
    if (failParsing) {
      throw new IllegalStateException("parsing failed");
    }
    addParameters(queryString);
    // after a forward, the container also merges the original query string
    Object forwardQueryString = attributes.get("javax.servlet.forward.query_string");
    if (forwardQueryString instanceof String) {
      addParameters((String) forwardQueryString);
    }
    addParameters(parsedBody);
  }

  private void addParameters(String encoded) throws IOException {
    if (encoded == null || encoded.isEmpty()) {
      return;
    }
    for (String pair : encoded.split("&")) {
      int eq = pair.indexOf('=');
      String name = URLDecoder.decode(eq >= 0 ? pair.substring(0, eq) : pair, "UTF-8");
      String value = eq >= 0 ? URLDecoder.decode(pair.substring(eq + 1), "UTF-8") : "";
      String[] values = parameters.get(name);
      if (values == null) {
        values = new String[] {value};
      } else {
        values = Arrays.copyOf(values, values.length + 1);
        values[values.length - 1] = value;
      }
      parameters.put(name, values);
    }
  }

  @Override
  public ServletInputStream getInputStream() {
    return new HttpInputStream(body);
  }

  @Override
  public Object getAttribute(String name) {
    return attributes.get(name);
  }

  @Override
  public Enumeration<String> getAttributeNames() {
    return enumeration(attributes.keySet());
  }

  @Override
  public void setAttribute(String name, Object o) {
    attributes.put(name, o);
  }

  @Override
  public void removeAttribute(String name) {
    attributes.remove(name);
  }

  @Override
  public String getHeader(String name) {
    return null;
  }

  @Override
  public Enumeration<String> getHeaders(String name) {
    return emptyEnumeration();
  }

  @Override
  public Enumeration<String> getHeaderNames() {
    return emptyEnumeration();
  }

  @Override
  public String getCharacterEncoding() {
    return null;
  }

  @Override
  public String getMethod() {
    return "POST";
  }

  // remaining methods are unused stubs

  @Override
  public String getAuthType() {
    return null;
  }

  @Override
  public Cookie[] getCookies() {
    return null;
  }

  @Override
  public long getDateHeader(String name) {
    return -1;
  }

  @Override
  public int getIntHeader(String name) {
    return -1;
  }

  @Override
  public String getPathInfo() {
    return null;
  }

  @Override
  public String getPathTranslated() {
    return null;
  }

  @Override
  public String getContextPath() {
    return "";
  }

  @Override
  public String getQueryString() {
    return queryString;
  }

  @Override
  public String getRemoteUser() {
    return null;
  }

  @Override
  public boolean isUserInRole(String role) {
    return false;
  }

  @Override
  public Principal getUserPrincipal() {
    return null;
  }

  @Override
  public String getRequestedSessionId() {
    return null;
  }

  @Override
  public String getRequestURI() {
    return "/";
  }

  @Override
  public StringBuffer getRequestURL() {
    return new StringBuffer("http://localhost/");
  }

  @Override
  public String getServletPath() {
    return "";
  }

  @Override
  public HttpSession getSession(boolean create) {
    return null;
  }

  @Override
  public HttpSession getSession() {
    return null;
  }

  @Override
  public boolean isRequestedSessionIdValid() {
    return false;
  }

  @Override
  public boolean isRequestedSessionIdFromCookie() {
    return false;
  }

  @Override
  public boolean isRequestedSessionIdFromURL() {
    return false;
  }

  @Override
  @Deprecated
  public boolean isRequestedSessionIdFromUrl() {
    return false;
  }

  @Override
  public void setCharacterEncoding(String env) {}

  @Override
  public int getContentLength() {
    return body.length;
  }

  @Override
  public String getContentType() {
    return "application/x-www-form-urlencoded";
  }

  @Override
  public String getParameter(String name) {
    return null;
  }

  @Override
  public Enumeration<String> getParameterNames() {
    return enumeration(parameters.keySet());
  }

  @Override
  public String[] getParameterValues(String name) {
    return parameters.get(name);
  }

  @Override
  public Map<String, String[]> getParameterMap() {
    return parameters;
  }

  @Override
  public String getProtocol() {
    return "HTTP/1.1";
  }

  @Override
  public String getScheme() {
    return "http";
  }

  @Override
  public String getServerName() {
    return "localhost";
  }

  @Override
  public int getServerPort() {
    return 80;
  }

  @Override
  public BufferedReader getReader() {
    return null;
  }

  @Override
  public String getRemoteAddr() {
    return "127.0.0.1";
  }

  @Override
  public String getRemoteHost() {
    return "localhost";
  }

  @Override
  public Locale getLocale() {
    return Locale.ROOT;
  }

  @Override
  public Enumeration<Locale> getLocales() {
    return emptyEnumeration();
  }

  @Override
  public boolean isSecure() {
    return false;
  }

  @Override
  public RequestDispatcher getRequestDispatcher(String path) {
    return null;
  }

  @Override
  @Deprecated
  public String getRealPath(String path) {
    return null;
  }

  @Override
  public int getRemotePort() {
    return 0;
  }

  @Override
  public String getLocalName() {
    return "localhost";
  }

  @Override
  public String getLocalAddr() {
    return "127.0.0.1";
  }

  @Override
  public int getLocalPort() {
    return 80;
  }
}
