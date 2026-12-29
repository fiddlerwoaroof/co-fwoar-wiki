package wiki.browser.host;

import java.net.URI;
import java.nio.charset.Charset;
import java.time.Duration;

/** java.net.http.HttpRequest: what the program uses of it. */
public final class HttpRequest {
  private final String told;
  HttpRequest(String told) { this.told = told; }
  /** The method, the address, the time allowed (ms), each header's name and value, a blank line, the body. */
  String told() { return told; }

  public interface BodyPublisher { String text(); }
  public static final class BodyPublishers {
    public static BodyPublisher ofString(String s) { return () -> s; }
    public static BodyPublisher ofString(String s, Charset c) { return () -> s; }
    public static BodyPublisher noBody() { return () -> ""; }
  }

  public interface Builder {
    Builder timeout(Duration d);
    Builder header(String name, String value);
    Builder GET();
    Builder POST(BodyPublisher body);
    HttpRequest build();
  }

  public static Builder newBuilder(URI uri) {
    return new Builder() {
      private String method = "GET", body = "";
      private long ms;
      private final StringBuilder headers = new StringBuilder();
      @Override public Builder timeout(Duration d) { ms = d.toMillis(); return this; }
      @Override public Builder header(String name, String value) {
        if ((name + value).indexOf('\n') >= 0) throw new IllegalArgumentException("a header holds no line break");
        headers.append(name).append('\n').append(value).append('\n');
        return this;
      }
      @Override public Builder GET() { method = "GET"; body = ""; return this; }
      @Override public Builder POST(BodyPublisher b) { method = "POST"; body = b.text(); return this; }
      @Override public HttpRequest build() {
        return new HttpRequest(method + "\n" + uri + "\n" + ms + "\n" + headers + "\n" + body);
      }
    };
  }
}
