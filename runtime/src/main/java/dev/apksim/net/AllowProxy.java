package dev.apksim.net;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code --network-allow HOST[:PORT],...}: the one way out of an instance whose sandbox allows loopback only. A
 * process of its own, started by the launcher OUTSIDE the sandbox (the instance cannot change it, and what the app's
 * own settings say does not matter): an HTTP proxy on 127.0.0.1 that tunnels CONNECT, and forwards plain HTTP, to the
 * named hosts and answers 403 for every other. Nothing is decrypted. Each first decision per host and port is one
 * line on stderr (the instance's log): {@code [apksim] network-allow: allowed HOST:PORT} or {@code refused}.
 *
 * <p>A name is a host ({@code api.example.com}: port 443 and 80), a host and port ({@code api.example.com:8443}), or
 * {@code *.example.com} (any name under it, not the bare domain). Addresses are matched as written: an app that
 * connects to an IP address is refused unless that address is listed.
 *
 * <p>It ends when its standard input does (the launcher hands the write end to the instance, so that is when the
 * instance has gone). While the file named by {@code --offline-file} exists (the instance's airplane mode and
 * {@code network offline}), every request is refused and open tunnels are closed.
 *
 * <p>JDK types only: it runs from apksim.jar with nothing else on the class path.
 */
public final class AllowProxy {
  private record Rule(String host, int port, boolean suffix) {
    boolean matches(String h, int p) {
      if (port == 0 ? p != 443 && p != 80 : p != port) return false;
      return suffix ? h.endsWith(host) && h.length() > host.length() : h.equals(host);
    }
  }

  private static final List<Rule> rules = new ArrayList<>();
  private static final Set<String> said = ConcurrentHashMap.newKeySet();
  private static final Set<Socket> open = ConcurrentHashMap.newKeySet();
  private static Path offlineFile;

  private AllowProxy() {}

  /** The rules of a list as the launcher takes it; an IllegalArgumentException names the entry that is not one. */
  static List<Rule> parse(String list) {
    List<Rule> out = new ArrayList<>();
    for (String e : list.split(",")) {
      String s = e.trim().toLowerCase(Locale.ROOT);
      if (s.isEmpty()) continue;
      int port = 0;
      int c = s.lastIndexOf(':');
      if (c > 0 && s.indexOf(':') == c) {
        try {
          port = Integer.parseInt(s.substring(c + 1));
        } catch (NumberFormatException x) {
          port = -1;
        }
        if (port < 1 || port > 65535) throw new IllegalArgumentException(e.trim());
        s = s.substring(0, c);
      }
      boolean suffix = s.startsWith("*.");
      if (suffix) s = s.substring(1);
      if (!s.matches(suffix ? "(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+" : "[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*")) {
        throw new IllegalArgumentException(e.trim());
      }
      out.add(new Rule(s, port, suffix));
    }
    if (out.isEmpty()) throw new IllegalArgumentException("(empty list)");
    return out;
  }

  public static void main(String[] args) throws Exception {
    String hosts = null, standInList = null;
    Path portFile = null;
    for (int i = 0; i + 1 < args.length; i += 2) {
      switch (args[i]) {
        case "--hosts" -> hosts = args[i + 1];
        case "--port-file" -> portFile = Path.of(args[i + 1]);
        case "--offline-file" -> offlineFile = Path.of(args[i + 1]);
        case "--stand-ins" -> standInList = args[i + 1];
        default -> {
          System.err.println("AllowProxy: unknown option " + args[i]);
          System.exit(2);
        }
      }
    }
    if (hosts == null || portFile == null) {
      System.err.println("usage: AllowProxy --hosts LIST --port-file FILE [--offline-file FILE]");
      System.exit(2);
    }
    try {
      rules.addAll(parse(hosts));
    } catch (IllegalArgumentException e) {
      System.err.println("--network-allow: not a host name, HOST:PORT or *.DOMAIN: " + e.getMessage());
      System.exit(2);
    }
    // --network-host H=ADDR:PORT with an allow-list: a server on this Mac stands in for H (a fixture, with
    // --network-trust for its certificate). Only an address of this Mac: a mapping must not be a way round the list.
    if (standInList != null) {
      for (String m : standInList.split(",")) {
        int eq = m.indexOf('='), c = m.lastIndexOf(':');
        String to = eq > 0 && c > eq ? m.substring(eq + 1, c) : "";
        int port = c > eq ? number(m.substring(c + 1)) : -1;
        if (to.startsWith("[") && to.endsWith("]")) to = to.substring(1, to.length() - 1);
        if (port < 1 || !(to.equals("127.0.0.1") || to.equals("::1") || to.equals("localhost"))) {
          System.err.println("--network-host with --network-allow: " + m + " is not HOST=127.0.0.1:PORT (only a server on"
              + " this Mac may stand in for a host; another address goes on the allow-list itself)");
          System.exit(2);
        }
        standIns.put(m.substring(0, eq).toLowerCase(Locale.ROOT), new InetSocketAddress(InetAddress.getByName(to), port));
      }
    }
    ServerSocket server = new ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"));
    // Written whole, then moved: the launcher reads the file as soon as it is there.
    Path tmp = portFile.resolveSibling(portFile.getFileName() + ".tmp");
    Files.writeString(tmp, Integer.toString(server.getLocalPort()));
    Files.move(tmp, portFile, StandardCopyOption.ATOMIC_MOVE);
    Thread.ofPlatform().daemon().name("apksim-allow-proxy-stdin").start(() -> {
      try {
        while (System.in.read() >= 0) { /* nothing is ever written; the end is what matters */ }
      } catch (IOException ignored) {
        // the same as its end
      }
      System.exit(0);
    });
    if (offlineFile != null) Thread.ofPlatform().daemon().name("apksim-allow-proxy-offline").start(AllowProxy::watchOffline);
    while (true) {
      Socket s = server.accept();
      Thread.ofVirtual().start(() -> serve(s));
    }
  }

  private static final java.util.Map<String, InetSocketAddress> standIns = new java.util.concurrent.ConcurrentHashMap<>();

  private static boolean offline() {
    return offlineFile != null && Files.exists(offlineFile);
  }

  /** Airplane mode cuts what is open as well, as a radio going does. */
  private static void watchOffline() {
    boolean was = false;
    while (true) {
      boolean now = offline();
      if (now && !was) {
        for (Socket s : open) close(s);
      }
      was = now;
      try {
        Thread.sleep(150);
      } catch (InterruptedException e) {
        return;
      }
    }
  }

  private static void say(String what, String host, int port) {
    if (said.add(what + " " + host + ":" + port)) System.err.println("[apksim] network-allow: " + what + " " + host + ":" + port);
  }

  private static boolean allowed(String host, int port) {
    for (Rule r : rules) {
      if (r.matches(host, port)) return true;
    }
    return false;
  }

  private static void serve(Socket client) {
    Socket up = null;
    try (client) {
      client.setTcpNoDelay(true);
      InputStream in = client.getInputStream();
      OutputStream out = client.getOutputStream();
      byte[] head = readHead(in);
      if (head == null) return;
      String text = new String(head, StandardCharsets.ISO_8859_1);
      String[] line = text.substring(0, Math.max(0, text.indexOf('\r'))).split(" ");
      if (line.length < 3) {
        answer(out, "400 Bad Request");
        return;
      }
      boolean connect = line[0].equals("CONNECT");
      String host;
      int port;
      if (connect) {
        int c = line[1].lastIndexOf(':');
        if (c <= 0) {
          answer(out, "400 Bad Request");
          return;
        }
        host = line[1].substring(0, c);
        port = number(line[1].substring(c + 1));
      } else {
        // Plain HTTP through a proxy names the whole URL: http://HOST[:PORT]/path
        if (!line[1].regionMatches(true, 0, "http://", 0, 7)) {
          answer(out, "400 Bad Request");
          return;
        }
        String rest = line[1].substring(7);
        int slash = rest.indexOf('/');
        String authority = slash < 0 ? rest : rest.substring(0, slash);
        int c = authority.lastIndexOf(':');
        host = c > 0 ? authority.substring(0, c) : authority;
        port = c > 0 ? number(authority.substring(c + 1)) : 80;
      }
      host = host.toLowerCase(Locale.ROOT);
      if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
      InetSocketAddress standIn = standIns.get(host);
      if (port < 1 || offline() || (standIn == null && !allowed(host, port))) {
        say(offline() ? "refused (offline)" : "refused", host, port);
        answer(out, "403 Forbidden");
        return;
      }
      say(standIn != null ? "answered on this Mac (port " + standIn.getPort() + "), not sent on:" : "allowed", host, port);
      up = new Socket();
      open.add(up);
      open.add(client);
      try {
        up.connect(standIn != null ? standIn : new InetSocketAddress(host, port), 20_000);
      } catch (IOException e) {
        answer(out, "502 Bad Gateway");
        return;
      }
      up.setTcpNoDelay(true);
      if (connect) {
        out.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
      } else {
        // The request with its line in origin form (METHOD /path VERSION): not every server takes the absolute form.
        // Whatever follows on this connection goes to the same host, so a later request cannot ride on this decision
        // to reach another one.
        int slash = line[1].indexOf('/', 7);
        String first = line[0] + " " + (slash < 0 ? "/" : line[1].substring(slash)) + " " + line[2];
        OutputStream o = up.getOutputStream();
        o.write((first + text.substring(text.indexOf('\r'))).getBytes(StandardCharsets.ISO_8859_1));
        o.flush();
      }
      Socket u = up;
      Thread back = Thread.ofVirtual().start(() -> pipe(u, client));
      pipe(client, up);
      back.join();
    } catch (IOException | InterruptedException ignored) {
      // a closed connection, either side
    } finally {
      if (up != null) {
        close(up);
        open.remove(up);
      }
      open.remove(client);
    }
  }

  private static int number(String s) {
    try {
      return Integer.parseInt(s);
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  /** The request's head up to and with the blank line; null if the client went or sent more than 64 KB of it. */
  private static byte[] readHead(InputStream in) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream(512);
    int state = 0;
    while (b.size() < 65536) {
      int c = in.read();
      if (c < 0) return null;
      b.write(c);
      state = c == '\r' ? (state == 2 ? 3 : 1) : c == '\n' ? (state == 1 ? 2 : state == 3 ? 4 : 0) : 0;
      if (state == 4) return b.toByteArray();
    }
    return null;
  }

  private static void answer(OutputStream out, String status) throws IOException {
    out.write(("HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
    out.flush();
  }

  private static void pipe(Socket from, Socket to) {
    byte[] buf = new byte[16384];
    try {
      InputStream in = from.getInputStream();
      OutputStream out = to.getOutputStream();
      int n;
      while ((n = in.read(buf)) >= 0) {
        out.write(buf, 0, n);
        out.flush();
      }
      to.shutdownOutput();
    } catch (IOException e) {
      close(from);
      close(to);
    }
  }

  private static void close(Socket s) {
    try {
      s.close();
    } catch (IOException ignored) {
      // closing
    }
  }
}
