package wiki.browser.host;

import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import clojure.lang.Var;

/**
 * Threads, monitors and waiting for a program that has one real thread. A thread is a
 * WebAssembly stack: it runs until it waits, and is then suspended (JSPI) until it is woken
 * or its time is up. The build (browser/build.clj) sends the compiled program's own
 * `Thread.start`, `Thread.sleep`, `Object.wait`, `notify` and monitors here.
 */
public final class Host {
  private Host() {}

  static final class Fiber {
    final Runnable body;
    Fiber(Runnable body) { this.body = body; }
  }

  /** One wait: woken once, by whoever it waits for, or by its time running out. */
  static final class Waiter {
    final int id = ++ids;
    boolean woken;
    void wake() { if (!woken) { woken = true; Page.wake(id); } }
    /** -> was it woken (and not timed out)? 0 waits for ever. */
    boolean await(long ms) {
      if (!woken) {
        Fiber me = current;
        // the dynamic bindings are the stack's, and another's run meanwhile
        Object frame = Var.getThreadBindingFrame();
        Page.suspendPark(id, (int) Math.min(ms, Integer.MAX_VALUE));
        again(me, frame);
      }
      return woken;
    }
  }

  private static final class Monitor {
    Fiber owner;
    int count;
    final ArrayDeque<Waiter> entering = new ArrayDeque<>();
    final ArrayDeque<Waiter> waiting = new ArrayDeque<>();
  }

  private static int ids;
  static Fiber current;
  private static Object unbound; // the bindings a thread begins with: none
  private static final ArrayDeque<Fiber> ready = new ArrayDeque<>();
  private static final IdentityHashMap<Object, Monitor> monitors = new IdentityHashMap<>();

  /** Called once, as the program starts. */
  public static void install() {
    unbound = Var.cloneThreadBindingFrame();
    Page.setBody(Host::runNext);
  }

  private static void runNext() {
    Fiber f = ready.poll();
    if (f == null) return;
    again(f, unbound);
    try { f.body.run(); } catch (Throwable t) { t.printStackTrace(); }
  }

  /** A thread goes on after it was suspended. */
  static void again(Fiber me, Object frame) {
    current = me;
    Var.resetThreadBindingFrame(frame);
    since = System.currentTimeMillis();
  }

  // One thread at a time has the page's worker: one that goes on for long lets the others
  // (and the page's messages) have a turn, as an operating system would.
  private static final int CALLS = 4000, TURN_MS = 30;
  private static int calls;
  private static long since;

  /** Called as each compiled Clojure function begins (browser/build.clj). */
  public static void breathe() { if (--calls < 0) turn(); }

  private static void turn() {
    calls = CALLS;
    Fiber me = current;
    if (me == null || System.currentTimeMillis() - since < TURN_MS) return;
    Object frame = Var.getThreadBindingFrame();
    Page.suspendTurn();
    again(me, frame);
  }

  /** Run `body` as a thread of its own, soon. */
  public static void spawn(Runnable body) {
    ready.add(new Fiber(body));
    Page.spawn();
  }

  // ------------------------------------------------ what the build sends here

  public static void start(Thread t) { spawn(t::run); }

  /** (a logging library asks whether there are any) */
  public static Thread.Builder.OfVirtual ofVirtual() { throw new UnsupportedOperationException("no virtual threads"); }

  public static void sleep(long ms) { new Waiter().await(Math.max(1, ms)); }

  public static void enter(Object o) { acquire(o, 1); }

  private static void acquire(Object o, int count) {
    Monitor m;
    // (asked for again after each wait: the monitor waited on may have been let go for good)
    while ((m = monitors.computeIfAbsent(o, k -> new Monitor())).owner != null && m.owner != current) {
      Waiter w = new Waiter();
      m.entering.add(w);
      w.await(0);
    }
    m.owner = current;
    m.count += count;
  }

  public static void exit(Object o) {
    Monitor m = monitors.get(o);
    if (--m.count == 0) release(o, m);
  }

  private static void release(Object o, Monitor m) {
    m.owner = null;
    Waiter next = m.entering.poll();
    if (next != null) next.wake();
    else if (m.waiting.isEmpty()) monitors.remove(o);
  }

  public static void wait(Object o) { wait(o, 0L); }

  public static void wait(Object o, long ms) {
    Monitor m = held(o);
    int count = m.count;
    Waiter w = new Waiter();
    m.waiting.add(w);
    m.count = 0;
    release(o, m);
    w.await(ms);
    m.waiting.remove(w);
    acquire(o, count);
  }

  public static void notify(Object o) {
    Waiter w = held(o).waiting.poll();
    if (w != null) w.wake();
  }

  public static void notifyAll(Object o) {
    Monitor m = held(o);
    for (Waiter w; (w = m.waiting.poll()) != null; ) w.wake();
  }

  private static Monitor held(Object o) {
    Monitor m = monitors.get(o);
    if (m == null || m.owner != current) throw new IllegalMonitorStateException();
    return m;
  }
}
