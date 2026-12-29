package wiki.browser.host;

import java.util.function.Supplier;
import clojure.lang.Var;

/** A call into the page that suspends this thread, whose bindings are its own again after it. */
final class Wait {
  private Wait() {}
  static <T> T of(Supplier<T> call) {
    Host.Fiber me = Host.current;
    Object frame = Var.getThreadBindingFrame();
    try { return call.get(); }
    finally { Host.again(me, frame); }
  }
}
