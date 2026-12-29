package wiki.browser.host;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** java.util.concurrent.Executors over Host's threads: pools whose tasks are threads of their own. */
public final class Executors {
  private Executors() {}

  public static ExecutorService newFixedThreadPool(int n) { return new Pool(n); }
  public static ExecutorService newFixedThreadPool(int n, ThreadFactory f) { return new Pool(n); }
  public static ExecutorService newCachedThreadPool() { return new Pool(Integer.MAX_VALUE); }
  public static ExecutorService newCachedThreadPool(ThreadFactory f) { return new Pool(Integer.MAX_VALUE); }
  public static ExecutorService newSingleThreadExecutor() { return new Pool(1); }

  static final class Task<V> implements Future<V>, Runnable {
    private final Callable<V> body;
    private final CountDownLatch done = new CountDownLatch(1);
    private V value;
    private Throwable failure;
    private boolean cancelled;

    Task(Callable<V> body) { this.body = body; }

    @Override public void run() {
      if (cancelled) return;
      try { value = body.call(); } catch (Throwable t) {
        failure = t;
        // (what a browser lacks is an Error, which the program's own handlers let by)
        if (t instanceof Error) { t.printStackTrace(); }
      }
      done.countDown();
    }
    /** A task begun is not stopped: nothing here can be interrupted. */
    @Override public boolean cancel(boolean interrupt) {
      if (isDone()) return false;
      cancelled = true;
      done.countDown();
      return true;
    }
    @Override public boolean isCancelled() { return cancelled; }
    @Override public boolean isDone() { return done.getCount() == 0; }
    @Override public V get() throws ExecutionException { done.await(); return answer(); }
    @Override public V get(long time, TimeUnit unit) throws ExecutionException, TimeoutException {
      if (!done.await(time, unit)) throw new TimeoutException();
      return answer();
    }
    private V answer() throws ExecutionException {
      if (cancelled) throw new CancellationException();
      if (failure != null) throw new ExecutionException(failure);
      return value;
    }
  }

  static final class Pool implements ExecutorService {
    private final int size;
    private int running;
    private boolean shut;
    private final ArrayDeque<Runnable> queue = new ArrayDeque<>();

    Pool(int size) { this.size = size; }

    @Override public void execute(Runnable r) {
      queue.add(r);
      if (running < size) { running++; Host.spawn(this::work); }
    }
    private void work() {
      try {
        for (Runnable r; (r = queue.poll()) != null; )
          try { r.run(); } catch (Throwable t) { t.printStackTrace(); }
      } finally { running--; }
    }
    @Override public <T> Future<T> submit(Callable<T> c) {
      Task<T> t = new Task<>(c);
      execute(t);
      return t;
    }
    @Override public Future<?> submit(Runnable r) { return submit(r, null); }
    @Override public <T> Future<T> submit(Runnable r, T value) { return submit(() -> { r.run(); return value; }); }
    @Override public void shutdown() { shut = true; }
    @Override public List<Runnable> shutdownNow() {
      shut = true;
      List<Runnable> left = new ArrayList<>(queue);
      queue.clear();
      return left;
    }
    @Override public boolean isShutdown() { return shut; }
    @Override public boolean isTerminated() { return shut && running == 0; }
    @Override public boolean awaitTermination(long time, TimeUnit unit) {
      for (long left = unit.toMillis(time); !isTerminated() && left > 0; left -= 10) Host.sleep(10);
      return isTerminated();
    }
    @Override public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks) {
      List<Future<T>> all = new ArrayList<>();
      for (Callable<T> c : tasks) all.add(submit(c));
      for (Future<T> f : all) try { f.get(); } catch (Exception e) { /* told by the future */ }
      return all;
    }
    @Override public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> t, long time, TimeUnit unit) { return invokeAll(t); }
    @Override public <T> T invokeAny(Collection<? extends Callable<T>> t) { throw new UnsupportedOperationException(); }
    @Override public <T> T invokeAny(Collection<? extends Callable<T>> t, long time, TimeUnit unit) { throw new UnsupportedOperationException(); }
  }
}
