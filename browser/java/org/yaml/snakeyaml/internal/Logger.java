package org.yaml.snakeyaml.internal;

/** In a page: SnakeYAML's logger says nothing (the JDK's asks which class called it, and a page cannot tell). */
public final class Logger {
  public enum Level { WARNING, DEBUG }
  private static final Logger QUIET = new Logger();
  public static Logger getLogger(String name) { return QUIET; }
  public boolean isLoggable(Level level) { return false; }
  public void warn(String message) {}
  public void debug(String message) {}
}
