package wiki.browser.host;

import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;

/** java.util.concurrent.CountDownLatch over Host's threads (Clojure's promises wait on one). */
public final class CountDownLatch {
  private long count;
  private final ArrayDeque<Host.Waiter> waiters = new ArrayDeque<>();

  public CountDownLatch(int count) { this.count = count; }

  public void await() { while (count > 0) await(0); }

  public boolean await(long time, TimeUnit unit) {
    long ms = unit.toMillis(time);
    if (count > 0 && ms > 0) await(ms);
    return count == 0;
  }

  private void await(long ms) {
    Host.Waiter w = new Host.Waiter();
    waiters.add(w);
    w.await(ms);
    waiters.remove(w);
  }

  public void countDown() {
    if (count > 0 && --count == 0)
      for (Host.Waiter w; (w = waiters.poll()) != null; ) w.wake();
  }

  public long getCount() { return count; }
}
