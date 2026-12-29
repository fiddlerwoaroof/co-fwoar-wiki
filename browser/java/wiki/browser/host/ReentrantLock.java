package wiki.browser.host;

import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;

/**
 * java.util.concurrent.locks.ReentrantLock among Host's threads (to the JDK's they are all
 * one, and a lock one of them holds would keep no other out). Clojure's lazy sequences and
 * delays each have one, so an uncontended one costs a field.
 */
public final class ReentrantLock implements Lock {
  private static final Host.Fiber FIRST = new Host.Fiber(null); // before any thread is started
  private Host.Fiber owner;
  private int count;
  private ArrayDeque<Host.Waiter> entering;

  public ReentrantLock() {}
  public ReentrantLock(boolean fair) {}

  private static Host.Fiber me() { return Host.current == null ? FIRST : Host.current; }

  @Override public void lock() {
    Host.Fiber me = me();
    while (owner != null && owner != me) {
      Host.Waiter w = new Host.Waiter();
      if (entering == null) entering = new ArrayDeque<>();
      entering.add(w);
      w.await(0);
    }
    owner = me;
    count++;
  }
  @Override public void unlock() {
    if (owner != me()) throw new IllegalMonitorStateException();
    if (--count > 0) return;
    owner = null;
    Host.Waiter next = entering == null ? null : entering.poll();
    if (next != null) next.wake();
  }
  @Override public boolean tryLock() {
    if (owner != null && owner != me()) return false;
    lock();
    return true;
  }
  @Override public void lockInterruptibly() { lock(); }
  @Override public boolean tryLock(long time, TimeUnit unit) { throw new UnsupportedOperationException(); }
  @Override public Condition newCondition() { throw new UnsupportedOperationException(); }
}
