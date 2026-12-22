package dev.apksim;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Makes this instance an adb device: `--adb PORT`, then `adb connect localhost:PORT`. It speaks the device side of adb's transport (CNXN, OPEN, OKAY, WRTE, CLSE)
 * as an insecure device: no AUTH, no TLS. Services: `shell:`/`exec:` (AdbShell, which maps getprop, input, am, wm,
 * settings, pm, logcat and screencap onto the control commands) and `sync:` (push, pull, ls), on the app's folders.
 * Bound to loopback, or to -Dapksim.controlBind as the control channel is.
 */
final class AdbServer {
  private static final int A_CNXN = 0x4e584e43;
  private static final int A_OPEN = 0x4e45504f;
  private static final int A_OKAY = 0x59414b4f;
  private static final int A_WRTE = 0x45545257;
  private static final int A_CLSE = 0x45534c43;
  private static final java.util.concurrent.CountDownLatch FRAMEWORK_READY = new java.util.concurrent.CountDownLatch(1);

  /** Called by Host once the sandbox is up: shell and exec requests held until now may run. */
  static void frameworkReady() {
    FRAMEWORK_READY.countDown();
  }

  /** Whether the framework is ready (the emulator console's `status`). */
  static boolean frameworkStarted() {
    return FRAMEWORK_READY.getCount() == 0;
  }

  /** Holds a shell/exec request until the framework is ready (Host.run, or SimRunner for test runs). */
  static boolean awaitFramework() {
    try {
      return FRAMEWORK_READY.await(60, java.util.concurrent.TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /** Checksums are optional from this version on; it is what current adb sends. */
  private static final int VERSION = 0x01000001;
  private static final int MAX_PAYLOAD = 256 * 1024;
  private static final int SYNC_DATA_MAX = 64 * 1024;

  static volatile int port;
  /** -Dapksim.adbTrace=true: log every service a client opens, to see what a tool asks the device for. */
  static final boolean TRACE = Boolean.getBoolean("apksim.adbTrace");
  private static volatile boolean saidJdwp;

  private AdbServer() {}

  static void start(int requested) throws IOException {
    String bind = System.getProperty("apksim.controlBind");
    InetAddress on = bind == null ? InetAddress.getLoopbackAddress() : InetAddress.getByName(bind);
    ServerSocket server = null;
    int kept = requested == 0 ? Restarts.adbPort() : 0;  // --adb auto: a restarted instance keeps its serial
    if (kept > 0) {
      try {
        server = LoopbackPorts.listen(kept, on);
      } catch (IOException e) {
        // Taken meanwhile: any other.
      }
    }
    if (server == null) server = LoopbackPorts.listen(requested, on);
    port = server.getLocalPort();
    Files.writeString(Path.of(System.getProperty("java.io.tmpdir"), "adb.port"), String.valueOf(port));
    System.err.println("[apksim] adb device on localhost:" + port + " (adb connect localhost:" + port + ")");
    Updates.adopt();
    serve(server);
  }

  /**
   * `--adb emulator` (issue 879): the device as an emulator is, so `adb emu` reaches it (EmulatorConsole). The first
   * free pair in adb's emulator range, console port N (even, 5554-5584) and adb port N + 1, on loopback; then the adb
   * server is told of it and lists it as `emulator-N`, with no `adb connect`.
   */
  static void startEmulator() throws IOException {
    InetAddress lo = InetAddress.getLoopbackAddress();
    if (System.getProperty("apksim.controlBind") != null) {
      System.err.println("[apksim] --adb emulator listens on loopback only (adb's emulator ports): --control-bind does not apply to it");
    }
    ServerSocket console = null;
    ServerSocket server = null;
    int kept = Restarts.adbPort() - 1;  // a restarted instance stays the emulator-N it was
    for (int i = 0; i <= 16 && server == null; i++) {
      int n = i == 0 ? kept : 5552 + 2 * i;
      if (n < 5554 || n > 5584) continue;
      try {
        console = new ServerSocket(n, 8, lo);
        server = new ServerSocket(n + 1, 8, lo);
      } catch (IOException e) {
        if (console != null) console.close();
        console = null;
      }
    }
    if (server == null) throw new IOException("--adb emulator: no free port pair in 5554-5585 (each emulator and instance takes two)");
    port = server.getLocalPort();
    int n = console.getLocalPort();
    Files.writeString(Path.of(System.getProperty("java.io.tmpdir"), "adb.port"), String.valueOf(port));
    EmulatorConsole.serve(console);
    boolean adopted = Updates.adopt();
    serve(server);
    boolean told = adopted || EmulatorConsole.announce(port);
    System.err.println("[apksim] adb device on localhost:" + port + " (emulator-" + n + ": adb -s emulator-" + n
        + " shell|emu ...; console on localhost:" + n
        + (told ? "" : "; no adb server running: one started later lists it by itself") + ")");
  }

  private static void serve(ServerSocket server) {
    AdbLog.install();
    Thread t = new Thread(() -> {
      while (true) {
        try {
          Socket s = server.accept();
          s.setTcpNoDelay(true);
          new Connection(s).start();
        } catch (IOException e) {
          // Keep accepting.
        }
      }
    }, "apksim-adb");
    t.setDaemon(true);
    t.start();
  }

  // ---------------------------------------------------------------- an update's restart (Updates, issue 1143)

  private static final java.util.Set<Connection> CONNECTIONS = ConcurrentHashMap.newKeySet();
  /** How many connections an instance hands on (HAND_MAX in native/standby.c). */
  private static final int HAND_MAX = 8;

  /**
   * Where a stream's command line is, for the next instance to go on with: the command at [index] of [line] (null for a
   * shell waiting at its prompt; empty at the line's end), after printing [answer] (what the install before it still owes,
   * or null when it was no install).
   */
  record At(String line, int index, String cwd, String answer) {}

  /** The connections {@link #handOver} stopped, and a duplicate of each one's socket. */
  static final class Handed {
    private final java.util.List<Connection> connections = new java.util.ArrayList<>();
    int[] sockets;
  }

  /** The installs this instance still owes the last one's clients an answer, or null: {@link #loaded}. */
  private static volatile java.util.concurrent.CountDownLatch owed;
  private static final java.util.concurrent.CountDownLatch LOADED = new java.util.concurrent.CountDownLatch(1);

  /**
   * The app is loaded and its own code is next: the install that put this build in place is answered now. As on a device,
   * a build that crashes as it starts is an installed one, and here the crash ends the device (Crashes).
   */
  static void loaded() {
    java.util.concurrent.CountDownLatch answers = owed;
    if (answers == null) return;
    LOADED.countDown();
    try {
      answers.await(1, TimeUnit.SECONDS);  // sent before a crash could end the process
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * On a device adbd outlives the app that `adb install` replaces; here it ends with this process, so its connections
   * go on in the next one. Stops them between packets, writes what the next instance needs to go on ({@link #adopt}),
   * and returns duplicates of their sockets, still open. Streams that can go on do ({@link At}: the install itself, a
   * following logcat, a shell at its prompt); the others get a second to end, and are then closed. {@link #resume} undoes it.
   */
  static Handed handOver(java.io.DataOutputStream to) throws IOException {
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
    while (System.nanoTime() < until
        && CONNECTIONS.stream().anyMatch(c -> c.streams.values().stream().anyMatch(s -> s.at == null && !s.forward))) {
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        break;
      }
    }
    Handed h = new Handed();
    java.util.List<Integer> sockets = new java.util.ArrayList<>();
    java.util.List<Connection> all = new java.util.ArrayList<>(CONNECTIONS);
    all.sort(java.util.Comparator.comparing(c -> !c.installing()));  // the one that waits for this first
    for (Connection c : all) {
      if (sockets.size() == HAND_MAX) break;
      int fd = c.stop();
      if (fd < 0) continue;  // it ended just now
      sockets.add(fd);
      h.connections.add(c);
    }
    h.sockets = sockets.stream().mapToInt(Integer::intValue).toArray();
    to.writeInt(h.sockets.length);
    for (Connection c : h.connections) c.write(to);
    return h;
  }

  /** No instance took them: this one's go on where they stopped, so the client hears why. */
  static void resume(Handed h) {
    for (int i = 0; i < h.sockets.length; i++) h.connections.get(i).resume(h.sockets[i]);
  }

  /**
   * Goes on with the connections the last instance handed over ({@link #handOver}). Returns whether there are any. One
   * that cannot go on is closed, so its client hears of the end rather than wait for this instance's.
   */
  static boolean adopt(DataInputStream from, int[] sockets) throws IOException {
    Map<Stream, Connection> streams = new java.util.LinkedHashMap<>();
    int next = 0;
    boolean any = false;
    try {
      int n = from.readInt();
      if (n != sockets.length) throw new IOException(sockets.length + " adb connections handed over, not " + n);
      while (next < n) {
        Connection c = new Connection();
        java.util.List<Stream> its = c.read(from);
        try {
          c.use(Standby.takeSocket(sockets[next++]));
        } catch (IOException e) {
          System.err.println("[apksim] adb: a connection of the last instance has ended: " + e.getMessage());
          continue;
        }
        for (Stream s : its) streams.put(s, c);
        c.start();
        any = true;
      }
    } finally {
      drop(sockets, next);
      owed = new java.util.concurrent.CountDownLatch((int) streams.keySet().stream().filter(s -> s.at.answer != null).count());
      streams.forEach((s, c) -> c.startServing(s));
    }
    return any;
  }

  /** Closes the handed descriptors from [from] on. */
  static void drop(int[] sockets, int from) {
    for (int i = from; i < sockets.length; i++) Standby.closeHanded(sockets[i]);
  }

  /** One adb server's connection to this device. Streams are multiplexed on it, each served on its own thread. */
  private static final class Connection implements Runnable {
    private volatile Socket socket;
    private volatile OutputStream out;
    private final Map<Integer, Stream> streams = new ConcurrentHashMap<>();
    private int nextId = 1;
    volatile int maxPayload = 4096;
    /** The packet being read: its first [have] bytes. */
    private byte[] packet = new byte[24];
    private int have;
    private byte[] held = new byte[0];
    private Thread reader;
    /** Held while a packet is handled; [frozen] is set with it and the connection's lock both held. */
    private final Object gate = new Object();
    private volatile boolean frozen;

    Connection(Socket socket) throws IOException {
      use(socket);
    }

    /** One of the last instance's, before it has its socket ({@link #adopt}). */
    Connection() {}

    void use(Socket socket) throws IOException {
      try {
        // With a timeout (25 days), java.net waits in poll(), not in read(): macOS fails every later wait on a connection
        // whose descriptor was closed under a read, through a duplicate (stop) too.
        socket.setSoTimeout(Integer.MAX_VALUE);
        out = new BufferedOutputStream(socket.getOutputStream(), 64 * 1024);
        this.socket = socket;
      } catch (IOException e) {
        socket.close();
        throw e;
      }
    }

    /** Whether an install on it goes on in the next instance, which owes it the answer. */
    boolean installing() {
      for (Stream s : streams.values()) {
        At at = s.at;
        if (at != null && at.answer != null) return true;
      }
      return false;
    }

    void start() {
      reader = new Thread(this, "apksim-adb-transport");
      reader.setDaemon(true);
      CONNECTIONS.add(this);
      reader.start();
    }

    /**
     * Stops between two packets each way. Returns the connection's own descriptor, open past this process, or -1 when the
     * client has just ended it.
     */
    int stop() {
      int fd = -1;
      try {
        synchronized (gate) {
          for (Stream s : streams.values()) {
            s.handed = s.at;  // its thread may go on to another command yet
            if (s.handed == null) s.close();
          }
          fd = Descriptors.dup(Descriptors.of(socket));
          // Or a close would shut the connection down, which the duplicate shares: the reader's too, once frozen is set.
          socket.setSoLinger(true, 0);
          synchronized (this) {
            frozen = true;
          }
        }
        socket.close();  // wakes the reader
        reader.join(2000);
      } catch (IOException | RuntimeException e) {
        if (fd >= 0 && !frozen) {
          try {
            Descriptors.close(Descriptors.owning(fd));
          } catch (IOException ignored) {
            // Closed all the same, as close(2) does.
          }
          return -1;
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return fd;
    }

    /** Goes on after {@link #stop} in this process, on the descriptor it returned: what waits to be sent is sent. */
    void resume(int fd) {
      try {
        use(Standby.takeSocket(fd));
      } catch (IOException e) {
        // The reader ends at once then, and with it the streams.
      }
      synchronized (this) {
        frozen = false;
        notifyAll();
      }
      start();
    }

    synchronized void write(java.io.DataOutputStream to) throws IOException {
      to.writeInt(maxPayload);
      to.writeInt(nextId);
      to.writeInt(have);
      to.write(packet, 0, have);
      java.util.List<Stream> all = new java.util.ArrayList<>(streams.values());
      all.removeIf(s -> s.handed == null);
      to.writeInt(all.size());
      for (Stream s : all) s.write(to);
    }

    java.util.List<Stream> read(DataInputStream from) throws IOException {
      maxPayload = from.readInt();
      nextId = from.readInt();
      held = from.readNBytes(from.readInt());
      java.util.List<Stream> all = new java.util.ArrayList<>();
      for (int n = from.readInt(); n > 0; n--) {
        Stream s = Stream.read(this, from);
        streams.put(s.local, s);
        all.add(s);
      }
      return all;
    }

    private void whileFrozen() throws IOException {
      while (frozen) {
        try {
          wait();
        } catch (InterruptedException e) {
          throw new IOException(e);
        }
      }
    }

    synchronized void send(int cmd, int arg0, int arg1, byte[] data, int off, int len) throws IOException {
      whileFrozen();
      ByteBuffer h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
      int sum = 0;
      for (int i = off; i < off + len; i++) sum += data[i] & 0xff;
      h.putInt(cmd).putInt(arg0).putInt(arg1).putInt(len).putInt(sum).putInt(~cmd);
      out.write(h.array());
      if (len > 0) out.write(data, off, len);
      out.flush();
    }

    void send(int cmd, int arg0, int arg1) throws IOException {
      send(cmd, arg0, arg1, new byte[0], 0, 0);
    }

    /** A stream's data, or its OKAY for the client's (null), with what is owed for it noted as it goes. */
    synchronized void send(Stream s, byte[] data, int off, int len) throws IOException {
      whileFrozen();
      if (data == null) {
        s.owesOkay = false;
        send(A_OKAY, s.local, s.remote);
      } else {
        s.unacked = true;
        send(A_WRTE, s.local, s.remote, data, off, len);
      }
    }

    private void fill(InputStream in, int len) throws IOException {
      if (packet.length < len) packet = java.util.Arrays.copyOf(packet, len);
      while (have < len) {
        int n = in.read(packet, have, len - have);
        if (n < 0) throw new EOFException();
        have += n;
      }
    }

    @Override
    public void run() {
      try (Socket socket = this.socket) {
        InputStream in = socket.getInputStream();
        if (held.length > 0) in = new java.io.SequenceInputStream(new java.io.ByteArrayInputStream(held), in);
        held = new byte[0];
        while (true) {
          fill(in, 24);
          ByteBuffer h = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
          int cmd = h.getInt();
          int arg0 = h.getInt();
          int arg1 = h.getInt();
          int len = h.getInt();
          // The header ends with a checksum and the command's complement: bytes that are not adb's (a browser's HTTP
          // request to this port) end the connection before anything is read as a command.
          if (h.getInt(20) != ~cmd) throw new IOException("not an adb packet");
          if (len < 0 || len > 16 * 1024 * 1024) throw new IOException("bad adb packet length " + len);
          fill(in, 24 + len);
          synchronized (gate) {
            if (frozen) return;  // the next instance's to handle
            handle(cmd, arg0, arg1, java.util.Arrays.copyOfRange(packet, 24, 24 + len));
            have = 0;
          }
        }
      } catch (IOException e) {
        // The adb server went away (adb disconnect, or kill-server), or the next instance goes on with it (stop).
      } finally {
        CONNECTIONS.remove(this);
        if (!frozen) {
          for (Stream s : streams.values()) s.remoteClosed();
          streams.clear();
        }
      }
    }

    private void handle(int cmd, int arg0, int arg1, byte[] data) throws IOException {
      switch (cmd) {
        case A_CNXN -> {
          maxPayload = Math.max(4096, Math.min(arg1, MAX_PAYLOAD));
          byte[] banner = banner().getBytes(StandardCharsets.UTF_8);
          send(A_CNXN, VERSION, MAX_PAYLOAD, banner, 0, banner.length);
        }
        case A_OPEN -> open(arg0, nul(data));
        case A_OKAY -> {
          Stream s = streams.get(arg1);
          if (s != null) {
            s.unacked = false;
            s.window.release();
          }
        }
        case A_WRTE -> {
          Stream s = streams.get(arg1);
          if (s == null) send(A_CLSE, 0, arg0);
          else s.received(data);
        }
        case A_CLSE -> {
          Stream s = streams.remove(arg1);
          if (s != null) s.remoteClosed();
        }
        default -> {
          // AUTH and STLS only follow a device's request for them, which this device never makes.
        }
      }
    }

    private void open(int remote, String service) throws IOException {
      if (TRACE && !service.equals("track-jdwp")) System.err.println("[apksim] adb open " + service.replace("\0", "\\0"));
      boolean known = service.startsWith("shell") || service.startsWith("exec:") || service.equals("sync:")
          || service.equals("root:") || service.equals("unroot:");
      if (!known && isForward(service)) {
        // `adb forward tcp:N localabstract:NAME` (or tcp:PORT): the adb server opens this for each connection to N.
        // Connected on a thread of its own, so a slow or unreachable target does not hold up this connection's reader;
        // OKAY once connected, CLSE if not, as adbd answers.
        Thread t = new Thread(() -> {
          Socket target;
          try {
            target = forwardTarget(service);
          } catch (IOException e) {
            System.err.println("[apksim] adb " + service + ": " + e.getMessage());
            try {
              send(A_CLSE, 0, remote);
            } catch (IOException ignored) {
              // The adb server went away.
            }
            return;
          }
          Stream s;
          try {
            s = accept(remote, service);
            s.forward = true;
          } catch (IOException e) {
            try {
              target.close();
            } catch (IOException ignored) {
              // Closing anyway.
            }
            return;
          }
          pump(s, target);
        }, "apksim-adb-forward");
        t.setDaemon(true);
        t.start();
        return;
      }
      if (!known) {
        // Once for track-jdwp: Android Studio asks again every 2 s, as long as the device is connected.
        boolean jdwp = service.equals("track-jdwp");
        if (!jdwp || !saidJdwp) System.err.println("[apksim] adb: unsupported service " + service);
        saidJdwp |= jdwp;
        send(A_CLSE, 0, remote);
        return;
      }
      startServing(accept(remote, service));
    }

    private void startServing(Stream s) {
      Thread t = new Thread(() -> serve(s, s.service), "apksim-adb-" + s.service.split("[: ]", 2)[0]);
      t.setDaemon(true);
      t.start();
    }

    /** A new stream for the client's REMOTE id, registered before its OKAY so that the client's writes find it. */
    private Stream accept(int remote, String service) throws IOException {
      int local;
      synchronized (this) {
        local = nextId++;
      }
      Stream s = new Stream(this, local, remote, service);
      streams.put(local, s);
      send(A_OKAY, local, remote);
      return s;
    }

    private static boolean isForward(String service) {
      return service.startsWith("localabstract:") || service.startsWith("localreserved:")
          || service.startsWith("localfilesystem:") || service.startsWith("tcp:");
    }

    private static Socket forwardTarget(String service) throws IOException {
      String name = service.substring(service.indexOf(':') + 1);
      if (service.startsWith("tcp:")) {
        // tcp:PORT or tcp:HOST:PORT, as adbd connects from the device: here the device's localhost is the Mac's.
        int colon = name.lastIndexOf(':');
        String host = colon < 0 ? null : name.substring(0, colon);
        Socket s = new Socket();
        try {
          int port = Integer.parseInt(name.substring(colon + 1));
          if (host == null) port = MaestroDriver.forward(port);
          s.connect(new java.net.InetSocketAddress(host == null ? InetAddress.getLoopbackAddress() : InetAddress.getByName(host),
              port), 10_000);
        } catch (IOException | RuntimeException e) {
          s.close();
          throw e;
        }
        s.setTcpNoDelay(true);
        return s;
      }
      return LocalSockets.connect(name, true);
    }

    /** Copies bytes both ways between an adb stream and a socket until either side closes. */
    private void pump(Stream s, Socket socket) {
      Thread up = new Thread(() -> {
        try {
          s.in.transferTo(socket.getOutputStream());
        } catch (IOException e) {
          // Either side went away.
        } finally {
          // An adb stream has no half-close: the client's CLSE ends both directions, and closing the socket also
          // ends the read below, so neither thread nor socket outlives the stream.
          try {
            socket.close();
          } catch (IOException e) {
            // Already closed.
          }
        }
      }, "apksim-adb-forward-in");
      up.setDaemon(true);
      up.start();
      try (socket) {
        InputStream in = socket.getInputStream();
        byte[] buf = new byte[maxPayload];
        int n;
        while ((n = in.read(buf)) > 0) {
          s.out.write(buf, 0, n);
          s.out.flush();
        }
      } catch (IOException e) {
        // Either side went away.
      } finally {
        s.close();
      }
    }

    private void serve(Stream s, String service) {
      try {
        if (service.equals("sync:")) {
          sync(s);
        } else if (service.equals("root:") || service.equals("unroot:")) {
          s.out.write("adbd is already running as root\n".getBytes(StandardCharsets.UTF_8));
        } else {
          // "shell:CMD" (or "shell,OPTIONS:CMD") and "exec:CMD". exec-out has no terminal in between, which
          // the raw stream here never has either: both deliver bytes as written.
          String cmd = service.substring(service.indexOf(':') + 1);
          boolean exec = service.startsWith("exec:");
          boolean v2 = service.startsWith("shell,v2,") || service.startsWith("shell,v2:");
          if (answered(s, cmd.isBlank() && !exec, v2)) {
            s.out.flush();
            return;
          }
          if (v2) {
            shellV2(s, cmd);
            s.out.flush();
            return;
          }
          if (!awaitFramework()) {
            // Handling a command first would initialise framework classes (Looper) outside the sandbox.
            s.out.write("apksim: still starting, retry\n".getBytes(StandardCharsets.UTF_8));
            s.out.flush();
            return;
          }
          if (s.isClosed()) return;  // the client gave up while the request was held
          if (cmd.isBlank() && !exec) new AdbShell(s.out, InputStream.nullInputStream(), s::isClosed).on(s).interactive(s.in, s.at);
          else new AdbShell(s.out, s.in, s::isClosed).on(s).run(cmd, s.at);
        }
        s.out.flush();
      } catch (IOException e) {
        // The client closed the stream (Ctrl-C on logcat, for instance).
      } catch (Exception e) {
        System.err.println("[apksim] adb " + service + ": " + e);
        try {
          s.out.write(("error: " + e + "\n").getBytes(StandardCharsets.UTF_8));
          s.out.flush();
        } catch (IOException ignored) {
          // Gone.
        }
      } finally {
        s.close();
      }
    }

    /**
     * Answers the install the last instance left to this one, once the build is loaded ({@link #loaded}). Returns whether
     * that was all: the rest of its command line waits for the framework.
     */
    private boolean answered(Stream s, boolean terminal, boolean v2) throws IOException, InterruptedException {
      At at = s.at;
      if (at == null || at.answer == null) return false;
      try {
        if (!LOADED.await(60, TimeUnit.SECONDS)) return false;
        OutputStream to = v2 ? v2Output(s) : s.out;
        to.write((terminal ? at.answer.replace("\n", "\r\n") : at.answer).getBytes(StandardCharsets.UTF_8));
        boolean all = !terminal && at.line.isEmpty();
        if (all && v2) s.out.write(new byte[] {3, 1, 0, 0, 0, 0});
        s.out.flush();
        s.at = new At(at.line, at.index, at.cwd, "");
        return all;
      } finally {
        owed.countDown();
      }
    }

    private static OutputStream v2Output(Stream s) {
      return new OutputStream() {
        public void write(int b) throws IOException { write(new byte[] {(byte) b}); }
        public synchronized void write(byte[] b, int off, int len) throws IOException {
          s.out.write(ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN).put((byte) 1).putInt(len).array());
          s.out.write(b, off, len);
        }
        public void flush() throws IOException { s.out.flush(); }
      };
    }

    // dadb requests v2 directly. Frame stdout (1) and exit (3) for single commands.
    // Keep it out of CNXN until interactive input and separate stderr work too.
    private void shellV2(Stream s, String cmd) throws IOException {
      OutputStream stdout = v2Output(s);
      int status = 1;
      try {
        if (!awaitFramework()) throw new IOException("apksim: still starting, retry");
        if (s.isClosed()) return;
        status = new AdbShell(stdout, InputStream.nullInputStream(), s::isClosed).on(s).run(cmd, s.at);
      } catch (Exception e) {
        stdout.write(("error: " + e + "\n").getBytes(StandardCharsets.UTF_8));
      }
      s.out.write(new byte[] {3, 1, 0, 0, 0, (byte) status});
    }

    private String banner() {
      String device = System.getProperty("apksim.device", "phone");
      // fixed_push_mkdir: the device makes a pushed file's folders (otherwise adb runs `mkdir -p` first).
      return "device::ro.product.name=apksim;ro.product.model=apksim_" + device + ";ro.product.device=apksim_" + device
          + ";features=fixed_push_mkdir";
    }
  }

  /** One adb stream: an input fed by WRTE packets (each OKAYed once read) and an output sent as WRTEs, one at a time. */
  static final class Stream {
    private final Connection c;
    private final int local;
    private final int remote;
    final Semaphore window = new Semaphore(1);
    private final BlockingQueue<byte[]> incoming = new ArrayBlockingQueue<>(4);
    private static final byte[] EOF = new byte[0];
    private volatile boolean closed;
    private final In input = new In();
    final InputStream in = input;
    final OutputStream out;
    private final String service;
    private volatile boolean forward;
    /** Where the next instance would go on with it, or null when it could not ({@link #handOver}). */
    volatile At at;
    /** {@link #at} as it was when the connection stopped. */
    private At handed;
    /** A packet sent and one received without an OKAY for it yet. */
    private volatile boolean unacked;
    private volatile boolean owesOkay;

    Stream(Connection c, int local, int remote, String service) {
      this.service = service;
      this.c = c;
      this.local = local;
      this.remote = remote;
      this.out = new BufferedOutputStream(new Out(), c.maxPayload);
    }

    void write(java.io.DataOutputStream to) throws IOException {
      to.writeInt(local);
      to.writeInt(remote);
      Updates.text(to, service);
      to.writeBoolean(unacked);
      to.writeBoolean(owesOkay);
      byte[] unread = input.unread();
      to.writeInt(unread.length);
      to.write(unread);
      At at = handed;
      to.writeBoolean(at.line != null);
      if (at.line != null) Updates.text(to, at.line);
      to.writeInt(at.index);
      Updates.text(to, at.cwd);
      to.writeBoolean(at.answer != null);
      if (at.answer != null) Updates.text(to, at.answer);
    }

    static Stream read(Connection c, DataInputStream from) throws IOException {
      Stream s = new Stream(c, from.readInt(), from.readInt(), Updates.text(from));
      if (from.readBoolean()) {
        s.unacked = true;
        s.window.drainPermits();
      }
      boolean owes = from.readBoolean();
      s.input.buf = from.readNBytes(from.readInt());
      s.at = new At(from.readBoolean() ? Updates.text(from) : null, from.readInt(), Updates.text(from), from.readBoolean() ? Updates.text(from) : null);
      if (owes) c.send(s, null, 0, 0);
      return s;
    }

    boolean isClosed() {
      return closed;
    }

    void received(byte[] data) {
      owesOkay = true;
      if (!incoming.offer(data)) System.err.println("[apksim] adb: peer wrote without waiting for OKAY");
    }

    void remoteClosed() {
      closed = true;
      incoming.clear();
      incoming.offer(EOF);
      window.release();
    }

    void close() {
      if (closed) return;
      closed = true;
      c.streams.remove(local);
      incoming.clear();
      incoming.offer(EOF);  // a reader of this stream's input (a forward's other half) stops too
      try {
        c.send(A_CLSE, local, remote);
      } catch (IOException e) {
        // Connection already gone.
      }
    }

    private final class In extends InputStream {
      private byte[] buf = new byte[0];
      private int pos;

      byte[] unread() {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        b.write(buf, pos, buf.length - pos);
        for (byte[] next : incoming) b.writeBytes(next);
        return b.toByteArray();
      }

      private boolean fill() throws IOException {
        while (pos >= buf.length) {
          if (buf == EOF) return false;
          try {
            byte[] next = incoming.take();
            if (next == EOF) {
              buf = EOF;
              incoming.offer(EOF);
              return false;
            }
            buf = next;
            pos = 0;
            c.send(Stream.this, null, 0, 0);  // ready for the next packet
          } catch (InterruptedException e) {
            throw new IOException(e);
          }
        }
        return true;
      }

      @Override
      public int read() throws IOException {
        return fill() ? buf[pos++] & 0xff : -1;
      }

      /** Bytes that can be read without waiting: how a command that runs for a while sees an interactive Ctrl-C. */
      @Override
      public int available() {
        if (pos < buf.length) return buf.length - pos;
        byte[] next = incoming.peek();
        return next == null || next == EOF ? 0 : next.length;
      }

      @Override
      public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) return 0;
        if (!fill()) return -1;
        int n = Math.min(len, buf.length - pos);
        System.arraycopy(buf, pos, b, off, n);
        pos += n;
        return n;
      }
    }

    private final class Out extends OutputStream {
      @Override
      public void write(int b) throws IOException {
        write(new byte[] {(byte) b}, 0, 1);
      }

      @Override
      public void write(byte[] b, int off, int len) throws IOException {
        while (len > 0) {
          try {
            while (!window.tryAcquire(200, TimeUnit.MILLISECONDS)) {
              if (closed) throw new IOException("stream closed");
            }
          } catch (InterruptedException e) {
            throw new IOException(e);
          }
          if (closed) throw new IOException("stream closed");
          int n = Math.min(len, c.maxPayload);
          c.send(Stream.this, b, off, n);
          off += n;
          len -= n;
        }
      }
    }
  }

  // ---------------------------------------------------------------- sync: (push, pull, ls)

  private static void sync(Stream s) throws IOException {
    DataInputStream in = new DataInputStream(s.in);
    byte[] header = new byte[8];
    while (true) {
      try {
        in.readFully(header);
      } catch (EOFException e) {
        return;
      }
      String id = new String(header, 0, 4, StandardCharsets.US_ASCII);
      int len = le(header, 4);
      if (id.equals("QUIT")) return;
      byte[] arg = new byte[len];
      in.readFully(arg);
      String path = new String(arg, StandardCharsets.UTF_8);
      switch (id) {
        case "STAT" -> {
          Path p = AdbShell.Paths.host(path, "/");
          int[] st = AdbShell.Paths.stat(path, p);
          s.out.write(msg("STAT", st[0], st[1], st[2]));
        }
        case "LIST" -> {
          for (AdbShell.Paths.Entry e : AdbShell.Paths.list(path)) {
            byte[] name = e.name().getBytes(StandardCharsets.UTF_8);
            s.out.write(msg("DENT", e.mode(), e.size(), e.mtime(), name.length));
            s.out.write(name);
          }
          s.out.write(msg("DONE", 0, 0, 0, 0));
        }
        case "SEND" -> {
          int comma = path.lastIndexOf(',');
          String target = comma > 0 ? path.substring(0, comma) : path;
          String error = null;
          Path p = AdbShell.Paths.host(target, "/");
          Path tmp = null;
          OutputStream file = null;
          if (p == null) {
            error = target + ": apksim maps only /sdcard, /data/local/tmp and the app's /data/data folder";
          } else {
            try {
              if (Files.isDirectory(p)) throw new IOException("is a directory");
              Files.createDirectories(p.getParent());
              tmp = p.resolveSibling("." + p.getFileName() + ".adbpush");
              file = Files.newOutputStream(tmp);
            } catch (IOException e) {
              error = target + ": " + e.getMessage();
            }
          }
          // As adbd does: a failure is reported at once, and the DATA chunks the client sends anyway are read to DONE.
          boolean reported = error != null;
          if (reported) {
            fail(s.out, error);
            s.out.flush();
          }
          while (true) {
            in.readFully(header);
            String part = new String(header, 0, 4, StandardCharsets.US_ASCII);
            int n = le(header, 4);
            if (part.equals("DONE")) {
              if (file != null) {
                file.close();
                try {
                  MediaStoreProvider.markPushed(tmp);
                  Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                  Files.setLastModifiedTime(p, java.nio.file.attribute.FileTime.from(n & 0xffffffffL, TimeUnit.SECONDS));
                } catch (IOException e) {
                  error = target + ": " + e.getMessage();
                }
              }
              break;
            }
            if (!part.equals("DATA") || n < 0 || n > SYNC_DATA_MAX) {
              if (file != null) file.close();
              if (tmp != null) Files.deleteIfExists(tmp);
              fail(s.out, "bad sync packet " + part);
              return;
            }
            byte[] data = new byte[n];
            in.readFully(data);
            if (file != null) {
              try {
                file.write(data);
              } catch (IOException e) {
                error = target + ": " + e.getMessage();
                file.close();
                file = null;
                Files.deleteIfExists(tmp);
              }
            }
          }
          if (reported) continue;
          if (error != null) fail(s.out, error);
          else s.out.write(msg("OKAY", 0));
        }
        case "RECV" -> {
          Path p = AdbShell.Paths.host(path, "/");
          if (p == null || !Files.isRegularFile(p)) {
            fail(s.out, "remote object '" + path + "' does not exist");
          } else {
            try (InputStream file = Files.newInputStream(p)) {
              byte[] buf = new byte[SYNC_DATA_MAX];
              int n;
              while ((n = file.readNBytes(buf, 0, buf.length)) > 0) {
                s.out.write(msg("DATA", n));
                s.out.write(buf, 0, n);
              }
            }
            s.out.write(msg("DONE", 0));
          }
        }
        default -> {
          fail(s.out, "unknown sync request " + id);
          s.out.flush();
          return;
        }
      }
      s.out.flush();
    }
  }

  private static void fail(OutputStream out, String why) throws IOException {
    byte[] m = why.getBytes(StandardCharsets.UTF_8);
    out.write(msg("FAIL", m.length));
    out.write(m);
  }

  private static byte[] msg(String id, int... words) {
    ByteBuffer b = ByteBuffer.allocate(4 + 4 * words.length).order(ByteOrder.LITTLE_ENDIAN);
    b.put(id.getBytes(StandardCharsets.US_ASCII));
    for (int w : words) b.putInt(w);
    return b.array();
  }

  private static int le(byte[] b, int off) {
    return ByteBuffer.wrap(b, off, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
  }

  private static String nul(byte[] data) {
    int n = 0;
    while (n < data.length && data[n] != 0) n++;
    return new String(data, 0, n, StandardCharsets.UTF_8);
  }
}
