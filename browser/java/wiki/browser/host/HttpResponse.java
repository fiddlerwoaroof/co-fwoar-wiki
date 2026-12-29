package wiki.browser.host;

import java.nio.charset.Charset;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Spliterators;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/** java.net.http.HttpResponse: what the program uses of it. */
public interface HttpResponse<T> {
  int statusCode();
  T body();

  interface BodyHandler<T> { T read(int id); }

  final class BodyHandlers {
    /** The next piece of the body as text, or null at its end. */
    private static String piece(int id) {
      String s = Wait.of(() -> Page.suspendRead(id));
      return s.isEmpty() ? null : s;
    }
    public static BodyHandler<String> ofString() {
      return id -> {
        StringBuilder all = new StringBuilder();
        for (String s; (s = piece(id)) != null; ) all.append(s);
        return all.toString();
      };
    }
    public static BodyHandler<String> ofString(Charset c) { return ofString(); }
    public static BodyHandler<Void> discarding() { return id -> { Page.fetchStop(id); return null; }; }
    public static BodyHandler<Stream<String>> ofLines() {
      return id -> StreamSupport.stream(Spliterators.spliteratorUnknownSize(new Lines(id), 0), false)
                                .onClose(() -> Page.fetchStop(id));
    }

    private static final class Lines implements Iterator<String> {
      private final int id;
      private String held = "";
      private boolean ended;
      Lines(int id) { this.id = id; }
      @Override public boolean hasNext() {
        while (!ended && held.indexOf('\n') < 0) {
          String s = piece(id);
          if (s == null) ended = true; else held += s;
        }
        return !held.isEmpty();
      }
      @Override public String next() {
        if (!hasNext()) throw new NoSuchElementException();
        int at = held.indexOf('\n');
        String line = at < 0 ? held : held.substring(0, at);
        held = at < 0 ? "" : held.substring(at + 1);
        return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
      }
    }
  }
}
