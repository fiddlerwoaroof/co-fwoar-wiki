package wiki.browser.host;

import java.io.IOException;

/** java.net.http.HttpClient over the page's fetch: what the program uses of it. */
public final class HttpClient {
  private static int ids;

  public interface Builder {
    Builder connectTimeout(java.time.Duration d);
    HttpClient build();
  }

  public static HttpClient newHttpClient() { return new HttpClient(); }
  public static Builder newBuilder() {
    return new Builder() {
      @Override public Builder connectTimeout(java.time.Duration d) { return this; }
      @Override public HttpClient build() { return new HttpClient(); }
    };
  }

  /** The calling thread waits for the answer; a body of lines is read as it comes. */
  public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException {
    int id = ++ids;
    // one line each: "status", or "timeout"/"error" and why
    String said = Wait.of(() -> Page.suspendFetch(id, request.told()));
    int at = said.indexOf('\n');
    String head = at < 0 ? said : said.substring(0, at);
    if (head.equals("timeout")) throw new java.net.http.HttpTimeoutException("request timed out");
    if (head.equals("error")) throw new java.net.ConnectException(said.substring(at + 1));
    T body = handler.read(id);
    int status = Integer.parseInt(head);
    return new HttpResponse<T>() {
      @Override public int statusCode() { return status; }
      @Override public T body() { return body; }
    };
  }
}
