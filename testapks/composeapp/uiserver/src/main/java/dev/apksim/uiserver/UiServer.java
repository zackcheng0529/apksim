package dev.apksim.uiserver;

import android.app.UiAutomation;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Bundle;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import androidx.test.runner.MonitoringInstrumentation;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A screen-reading server run with `am instrument -w dev.apksim.uiserver/.UiServer &`, as the Android CLI runs its
 * layout server: it reports status 200 once listening on the local socket {@value #SOCKET}, answers an ordered
 * broadcast {@value #GET_INFO} with its version and socket, polls the socket before each accept, and only takes
 * connections from the shell user (adb). One request per line:
 * <ul>
 *   <li>{@code texts}: every text and content description in the windows, one per line, then an empty line;</li>
 *   <li>{@code tap X Y}: a tap at screen pixels X,Y through UiAutomation, then {@code ok};</li>
 *   <li>{@code key CODE META [3]}: a key press through UiAutomation, with 3 through its hidden overload of three
 *       arguments (Maestro 2.13), then {@code true} or {@code false}, what the injection answered;</li>
 *   <li>{@code motion ACTION FINGERS}: one motion event of that masked action through UiAutomation, for the finger with the
 *       last index, then {@code true} or {@code false};</li>
 *   <li>{@code screenshot}: UiAutomation's screenshot from this thread, as Maestro 2.14's driver takes it: its width
 *       and height, or {@code null};</li>
 *   <li>{@code descriptor}: {@code ok}, and the connection goes on over the socket's file descriptor: one line comes
 *       back upper-cased, read and written with Os.poll, recvfrom and sendto, and the connection closes;</li>
 *   <li>{@code sockets NAME}: {@code ok}, or what went wrong in that check of a connection within this process
 *       ({@link #sockets});</li>
 *   <li>{@code finish}: {@code ok}, and the instrumentation finishes.</li>
 * </ul>
 */
public class UiServer extends MonitoringInstrumentation {
  static final String SOCKET = "dev.apksim.uiserver";
  static final String GET_INFO = "dev.apksim.uiserver.GET_INFO";
  // Linux's, which OsConstants does not have.
  private static final int MSG_DONTWAIT = 0x40;
  private static final int MSG_NOSIGNAL = 0x4000;
  /** More bytes than a loopback connection holds unread, on a Mac and on Linux. */
  private static final int MUCH = 16 << 20;
  private volatile boolean finished;

  @Override
  public void onCreate(Bundle arguments) {
    super.onCreate(arguments);
    oneLook = arguments != null && "once".equals(arguments.getString("look"));
    start();
  }

  private boolean oneLook;
  private static final String LOOK_THREAD = "uiserver-one-look";

  /**
   * `-e look once`: a helper as a test harness runs one for every look at the screen. It works on a thread pool of
   * its own, reports and finishes without shutting the pool down, since on a device finishing ends its process. Its
   * result {@code leftover} is how many of an earlier run's pool threads are still alive: 0 on a device, always, and
   * so it must be where the helper shares a process with the app.
   */
  private void oneLook() {
    int leftover = 0;
    for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals(LOOK_THREAD)) leftover++;
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
      Thread t = new Thread(r, LOOK_THREAD);
      t.setDaemon(true);
      return t;
    });
    Bundle result = new Bundle();
    try {
      for (int i = 0; i < 4; i++) pool.submit(() -> { }).get(10, java.util.concurrent.TimeUnit.SECONDS);
      result.putInt("leftover", leftover);
    } catch (Exception e) {
      result.putString("error", e.toString());
    }
    finish(0, result);
  }

  @Override
  public void onStart() {
    super.onStart();
    if (oneLook) {
      oneLook();
      return;
    }
    try {
      String version;
      try (InputStream in = getContext().getAssets().open("VERSION")) {
        version = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
      }
      LocalServerSocket server = new LocalServerSocket(SOCKET);
      getTargetContext().registerReceiver(new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
          setResultCode(1);
          setResultData("version=" + version + " socket=" + SOCKET);
        }
      }, new IntentFilter(GET_INFO), Context.RECEIVER_EXPORTED);
      sendStatus(200, new Bundle());
      while (!finished) {
        StructPollfd p = new StructPollfd();
        p.fd = server.getFileDescriptor();
        p.events = (short) OsConstants.POLLIN;
        if (Os.poll(new StructPollfd[] {p}, 1000) == 0) continue;
        LocalSocket client = server.accept();
        int uid = client.getPeerCredentials().getUid();
        if (uid != 2000 && uid != 0 && uid != android.os.Process.myUid()) {
          client.close();
          continue;
        }
        Thread t = new Thread(() -> serve(client), "uiserver-client");
        t.setDaemon(true);
        t.start();
      }
      server.close();
    } catch (Exception e) {
      Bundle b = new Bundle();
      b.putString("error", String.valueOf(e));
      finish(1, b);
    }
  }

  private void serve(LocalSocket client) {
    try (client) {
      BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
      OutputStream raw = client.getOutputStream();
      PrintWriter out = new PrintWriter(new java.io.OutputStreamWriter(raw, StandardCharsets.UTF_8), true);
      String line;
      while ((line = in.readLine()) != null) {
        String[] a = line.trim().split(" +");
        switch (a[0]) {
          case "texts" -> {
            for (String s : texts()) out.println(s);
            out.println();
          }
          case "tap" -> {
            tap(Float.parseFloat(a[1]), Float.parseFloat(a[2]));
            out.println("ok");
          }
          case "key" -> out.println(key(Integer.parseInt(a[1]), Integer.parseInt(a[2]), a.length > 3));
          case "motion" -> out.println(motion(Integer.parseInt(a[1]), Integer.parseInt(a[2])));
          case "screenshot" -> {
            android.graphics.Bitmap shot = getUiAutomation().takeScreenshot();
            out.println(shot == null ? "null" : shot.getWidth() + " " + shot.getHeight());
          }
          case "descriptor" -> {
            out.println("ok");
            overDescriptor(client.getFileDescriptor());
            return;
          }
          case "sockets" -> out.println(sockets(a[1]));
          case "finish" -> {
            out.println("ok");
            finished = true;
            finish(0, new Bundle());
            return;
          }
          default -> out.println("error: unknown request " + a[0]);
        }
      }
    } catch (Exception e) {
      // The client went away.
    }
  }

  /** As a server that bounds each read and write by a deadline does: never blocking in the call, waiting in poll. */
  private static void overDescriptor(FileDescriptor fd) throws Exception {
    String first;
    byte[] buffer = new byte[256];
    try {
      first = "read " + Os.recvfrom(fd, buffer, 0, buffer.length, MSG_DONTWAIT, null);
    } catch (ErrnoException e) {
      first = OsConstants.errnoName(e.errno);  // the client sends nothing before it has this line
    }
    send(fd, first + " " + poll(fd, OsConstants.POLLIN, 50) + "\n");
    ByteArrayOutputStream line = new ByteArrayOutputStream();
    while (line.size() == 0 || line.toByteArray()[line.size() - 1] != '\n') {
      if (poll(fd, OsConstants.POLLIN, 5000) == 0) throw new IOException("nothing to read");
      int n = Os.recvfrom(fd, buffer, 0, buffer.length, MSG_DONTWAIT, null);
      if (n == 0) throw new IOException("closed");
      line.write(buffer, 0, n);
    }
    send(fd, line.toString("UTF-8").toUpperCase(Locale.ROOT));
  }

  /** What a server may do with a LocalSocket whose descriptor it has asked for, on a connection of its own. */
  private static String sockets(String name) {
    LocalServerSocket listening = null;
    try (LocalSocket client = new LocalSocket()) {
      listening = new LocalServerSocket(SOCKET + ".pair");
      client.connect(new LocalSocketAddress(SOCKET + ".pair"));
      client.setSoTimeout(5000);
      try (LocalSocket server = listening.accept()) {
        return switch (name) {
          case "stream-close" -> streamClose(client, server);
          case "send-all" -> sendAll(client, server);
          case "send-part" -> sendPart(client, server);
          case "send-dontwait" -> sendDontWait(client);
          case "close-while-sending" -> closeWhileSending(client);
          case "read-timeout" -> readTimeout(server);
          case "close-while-reading" -> closeWhileReading(client, server);
          case "interrupt" -> interrupt(client, server);
          default -> "unknown";
        };
      }
    } catch (Exception e) {
      return e.toString().replace('\n', ' ');
    } finally {
      Thread.interrupted();
      try {
        if (listening != null) listening.close();
      } catch (IOException e) {
        // Closed all the same.
      }
    }
  }

  /** Closing the output stream alone ends the connection, whoever has its descriptor. */
  private static String streamClose(LocalSocket client, LocalSocket server) throws Exception {
    server.getFileDescriptor();
    OutputStream out = server.getOutputStream();
    out.write("bye".getBytes(StandardCharsets.UTF_8));
    out.close();
    String got = new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8);  // up to the end, or a timeout
    if (!got.equals("bye")) return "read " + got;
    return server.getFileDescriptor() == null ? "ok" : "the closed socket has a descriptor";
  }

  /** Without MSG_DONTWAIT, sendto waits until all is taken. */
  private static String sendAll(LocalSocket client, LocalSocket server) throws Exception {
    byte[] data = new byte[MUCH];
    for (int i = 0; i < data.length; i++) data[i] = (byte) (i * 31 >> 8);
    byte[][] got = new byte[1][];
    Thread reader = new Thread(() -> {
      try {
        got[0] = server.getInputStream().readAllBytes();
      } catch (IOException e) {
        // Told by what is missing.
      }
    });
    reader.start();
    int n = Os.sendto(client.getFileDescriptor(), data, 0, data.length, 0, null, 0);
    client.close();
    reader.join(10_000);
    if (n != data.length) return "sent " + n + " of " + data.length;
    return java.util.Arrays.equals(got[0], data) ? "ok" : "other bytes came";
  }

  /** An error after some bytes went: how many did. */
  private static String sendPart(LocalSocket client, LocalSocket server) throws Exception {
    byte[] data = new byte[MUCH];
    Thread reader = new Thread(() -> {
      try {
        server.getInputStream().readNBytes(1 << 20);
        server.close();
      } catch (IOException e) {
        // Told by the count.
      }
    });
    reader.start();
    int n = Os.sendto(client.getFileDescriptor(), data, 0, data.length, MSG_NOSIGNAL, null, 0);
    reader.join(10_000);
    return n >= 1 << 20 && n < data.length ? "ok" : "sent " + n;
  }

  /** With MSG_DONTWAIT, sendto takes what there is room for, though nobody reads. */
  private static String sendDontWait(LocalSocket client) throws Exception {
    FileDescriptor fd = client.getFileDescriptor();
    int n = send(fd, MSG_DONTWAIT);
    return n > 0 && n < MUCH ? "ok" : n == -1 ? "sendto waits" : "sent " + n;
  }

  /** close() in another thread ends a sendto that waits for a reader: it says how much went. */
  private static String closeWhileSending(LocalSocket client) throws Exception {
    client.setSoTimeout(0);
    FileDescriptor fd = client.getFileDescriptor();
    Thread closer = new Thread(() -> {
      SystemClock.sleep(300);
      try {
        client.close();
      } catch (IOException e) {
        // Told by the sender.
      }
    });
    closer.start();
    int n = send(fd, 0);
    return n > 0 && n < MUCH ? "ok" : n == -1 ? "sendto goes on" : "sent " + n;
  }

  /** What sendto says to so much; -1 while it has not returned after 3 s. */
  private static int send(FileDescriptor fd, int flags) throws Exception {
    int[] sent = {-1};
    Thread sender = new Thread(() -> {
      try {
        sent[0] = Os.sendto(fd, new byte[MUCH], 0, MUCH, flags, null, 0);
      } catch (Exception e) {
        sent[0] = 0;
      }
    });
    sender.setDaemon(true);
    sender.start();
    sender.join(3000);
    return sent[0];
  }

  /** A blocking recvfrom gives up after setSoTimeout. */
  private static String readTimeout(LocalSocket server) throws Exception {
    FileDescriptor fd = server.getFileDescriptor();
    server.setSoTimeout(200);
    String ended = receive(fd);
    return ended.equals("EAGAIN") ? "ok" : ended;
  }

  /** close() in another thread ends a blocking recvfrom, and the peer's read. */
  private static String closeWhileReading(LocalSocket client, LocalSocket server) throws Exception {
    FileDescriptor fd = server.getFileDescriptor();
    Thread closer = new Thread(() -> {
      SystemClock.sleep(300);
      try {
        server.close();
      } catch (IOException e) {
        // Told by the reader.
      }
    });
    closer.start();
    String ended = receive(fd);
    closer.join();
    int end = client.getInputStream().read();
    return !ended.startsWith("E") ? ended : end == -1 ? "ok" : "the peer read " + end;
  }

  /** The error a blocking recvfrom ends with when nothing comes, or that it goes on after 3 s. */
  private static String receive(FileDescriptor fd) throws Exception {
    String[] ended = {"recvfrom goes on"};
    Thread reader = new Thread(() -> {
      try {
        ended[0] = "read " + Os.recvfrom(fd, new byte[16], 0, 16, 0, null);
      } catch (ErrnoException e) {
        ended[0] = OsConstants.errnoName(e.errno);
      } catch (Exception e) {
        ended[0] = e.toString();
      }
    });
    reader.setDaemon(true);
    reader.start();
    reader.join(3000);
    return ended[0];
  }

  /** An interrupted thread's reads and writes go on, and the connection stays. */
  private static String interrupt(LocalSocket client, LocalSocket server) throws Exception {
    server.getOutputStream().write('s');
    Thread.currentThread().interrupt();
    client.getOutputStream().write('c');
    int got = client.getInputStream().read();
    if (!Thread.interrupted()) return "no longer interrupted";
    if (got != 's') return "read " + got;
    int back = server.getInputStream().read();
    return back == 'c' ? "ok" : "the peer read " + back;
  }

  private static int poll(FileDescriptor fd, int events, int timeoutMs) throws ErrnoException {
    StructPollfd p = new StructPollfd();
    p.fd = fd;
    p.events = (short) events;
    return Os.poll(new StructPollfd[] {p}, timeoutMs) == 0 ? 0 : p.revents;
  }

  private static void send(FileDescriptor fd, String text) throws Exception {
    byte[] b = text.getBytes(StandardCharsets.UTF_8);
    for (int at = 0; at < b.length; ) {
      if ((poll(fd, OsConstants.POLLOUT, 5000) & OsConstants.POLLOUT) == 0) throw new IOException("cannot write");
      at += Os.sendto(fd, b, at, b.length - at, MSG_DONTWAIT | MSG_NOSIGNAL, null, 0);
    }
  }

  private List<String> texts() {
    UiAutomation ua = getUiAutomation();
    try {
      ua.waitForIdle(100, 2000);
    } catch (java.util.concurrent.TimeoutException e) {
      // Still changing (an animation): read it as it is.
    }
    List<String> out = new ArrayList<>();
    for (AccessibilityWindowInfo w : ua.getWindows()) collect(w.getRoot(), out);
    return out;
  }

  private static void collect(AccessibilityNodeInfo n, List<String> out) {
    if (n == null) return;
    if (n.getText() != null) out.add(n.getText().toString());
    if (n.getContentDescription() != null) out.add(n.getContentDescription().toString());
    for (int i = 0; i < n.getChildCount(); i++) collect(n.getChild(i), out);
  }

  private void tap(float x, float y) {
    UiAutomation ua = getUiAutomation();
    long down = SystemClock.uptimeMillis();
    MotionEvent e = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0);
    e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
    ua.injectInputEvent(e, true);
    e = MotionEvent.obtain(down, down + 50, MotionEvent.ACTION_UP, x, y, 0);
    e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
    ua.injectInputEvent(e, true);
  }

  /** One event of ACTION with FINGERS pointers, 50 px apart. */
  private boolean motion(int action, int fingers) {
    MotionEvent.PointerProperties[] ids = new MotionEvent.PointerProperties[fingers];
    MotionEvent.PointerCoords[] at = new MotionEvent.PointerCoords[fingers];
    for (int i = 0; i < fingers; i++) {
      ids[i] = new MotionEvent.PointerProperties();
      ids[i].id = i;
      at[i] = new MotionEvent.PointerCoords();
      at[i].x = 200 + 50 * i;
      at[i].y = 400;
    }
    long now = SystemClock.uptimeMillis();
    int indexed = action | (fingers - 1) << MotionEvent.ACTION_POINTER_INDEX_SHIFT;
    MotionEvent e = MotionEvent.obtain(now, now, indexed, fingers, ids, at, 0, 0, 1, 1, 0, 0,
        fingers > 1 ? InputDevice.SOURCE_TOUCHSCREEN : InputDevice.SOURCE_MOUSE, 0);
    return getUiAutomation().injectInputEvent(e, true);
  }

  /** A press and release as UiDevice.pressKeyCode and Maestro's InputInjector make them. */
  private boolean key(int code, int meta, boolean threeArguments) throws ReflectiveOperationException {
    UiAutomation ua = getUiAutomation();
    long now = SystemClock.uptimeMillis();
    boolean ok = true;
    for (int action : new int[] {KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP}) {
      KeyEvent e = new KeyEvent(now, now, action, code, 0, meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
      ok &= threeArguments
          ? (Boolean) UiAutomation.class.getMethod("injectInputEvent", InputEvent.class, boolean.class, boolean.class)
              .invoke(ua, e, true, false)
          : ua.injectInputEvent(e, true);
    }
    return ok;
  }
}
