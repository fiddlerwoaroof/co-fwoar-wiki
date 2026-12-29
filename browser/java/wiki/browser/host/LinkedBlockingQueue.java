package wiki.browser.host;

import java.util.AbstractQueue;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;

/** java.util.concurrent.LinkedBlockingQueue over Host's threads: what the program uses of it. */
public final class LinkedBlockingQueue<E> extends AbstractQueue<E> {
  private final ArrayDeque<E> items = new ArrayDeque<>();
  private final ArrayDeque<Host.Waiter> waiters = new ArrayDeque<>();

  @Override public boolean offer(E e) {
    items.add(e);
    Host.Waiter w = waiters.poll();
    if (w != null) w.wake();
    return true;
  }
  public void put(E e) { offer(e); }
  @Override public E poll() { return items.poll(); }
  @Override public E peek() { return items.peek(); }

  public E poll(long time, TimeUnit unit) {
    if (items.isEmpty()) await(Math.max(1, unit.toMillis(time)));
    return items.poll();
  }
  public E take() {
    while (items.isEmpty()) await(0);
    return items.poll();
  }
  private void await(long ms) {
    Host.Waiter w = new Host.Waiter();
    waiters.add(w);
    w.await(ms);
    waiters.remove(w);
  }

  @Override public Iterator<E> iterator() { return items.iterator(); }
  @Override public int size() { return items.size(); }
}
