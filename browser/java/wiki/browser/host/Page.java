package wiki.browser.host;

import org.graalvm.webimage.api.JS;

/** What the page gives the program: the functions of `globalThis.wikiHost` (site/engine.js). */
public final class Page {
  private Page() {}

  /** What JavaScript calls to run a thread's body; its export is wrapped so that it may suspend. */
  @FunctionalInterface
  public interface Body { void runThread(); }

  @JS(args = {"body"}, value = "wikiHost.runThread = body;")
  static native void setBody(Body body);
  @JS.Coerce @JS("wikiHost.spawn();")
  static native void spawn();
  // the functions named suspend… answer a promise: the calling stack waits for it (JSPI)
  @JS.Coerce @JS(args = {"id", "ms"}, value = "return wikiHost.park(id, ms);")
  static native int suspendPark(int id, int ms);
  @JS.Coerce @JS("return wikiHost.turn();")
  static native int suspendTurn();
  @JS.Coerce @JS(args = {"id"}, value = "wikiHost.wake(id);")
  static native void wake(int id);
  @JS.Coerce @JS(args = {"id", "request"}, value = "return wikiHost.fetchStart(id, request);")
  static native String suspendFetch(int id, String request);
  @JS.Coerce @JS(args = {"id"}, value = "return wikiHost.fetchRead(id);")
  static native String suspendRead(int id);
  @JS.Coerce @JS(args = {"id"}, value = "wikiHost.fetchStop(id);")
  static native void fetchStop(int id);

  @JS.Coerce @JS("return wikiHost.next();")
  static native String suspendNext();
  /** The next thing asked of the program, as JSON: waited for. */
  public static String next() { return Wait.of(Page::suspendNext); }

  /** One message to the page: its kind, a head as JSON, and a text or (binary) one char a byte. */
  @JS.Coerce @JS(args = {"kind", "head", "body", "binary"}, value = "wikiHost.say(kind, head, body, binary);")
  public static native void say(String kind, String head, String body, boolean binary);
}
