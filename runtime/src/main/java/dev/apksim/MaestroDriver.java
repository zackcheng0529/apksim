package dev.apksim;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;

/**
 * Maestro forwards the same port on host and device. They share the Mac's TCP namespace here:
 * connecting back to the CLI would recursively open adb forwards. Bind the driver's gRPC server
 * to loopback on a kernel-assigned port and forward to it only once start() succeeds.
 */
public final class MaestroDriver {
  private static final String BUILDER = "io/grpc/netty/shaded/io/grpc/netty/NettyServerBuilder";
  private static final String BRIDGE = "dev/apksim/MaestroDriver";
  private static int devicePort;
  private static int hostPort;
  private static Object server;
  private static Thread runner;

  private MaestroDriver() {}

  static synchronized void prepare(int port) throws IOException {
    if (port < 1 || port > 65535) throw new IOException("Invalid driver port");
    devicePort = port;
    hostPort = 0;
  }

  static synchronized int forward(int port) throws IOException {
    if (port != devicePort || port == 0) return port;
    if (hostPort == 0) throw new IOException("Maestro driver is not listening");
    return hostPort;
  }

  public static SocketAddress address(int ignored) {
    return new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
  }

  /** For the driver of Maestro 2.14, which names an address of every interface with the port (forPort before). */
  public static SocketAddress address(SocketAddress ignored) {
    return address(0);
  }

  public static synchronized void started(Object grpc) throws ReflectiveOperationException {
    hostPort = (int) grpc.getClass().getMethod("getPort").invoke(grpc);
    server = grpc;
    runner = Thread.currentThread();
  }

  // Android kills the driver's process at uninstall. Here the test sleeps until interrupted
  // and drops its reference to the server immediately after start(), so close both explicitly.
  static synchronized boolean stop(boolean interrupt) {
    if (server == null) {
      if (!interrupt) devicePort = 0;
      return false;
    }
    try {
      server.getClass().getMethod("shutdownNow").invoke(server);
    } catch (ReflectiveOperationException e) {
      System.err.println("[apksim] stopping Maestro: " + e);
      if (interrupt) return false;
    }
    if (interrupt) runner.interrupt();
    runner = null;
    server = null;
    devicePort = 0;
    hostPort = 0;
    return true;
  }

  /** Only the isolated driver's grpcServer method. Keep gRPC types out of the host class path. */
  static byte[] adapt(byte[] bytes) {
    ClassNode cls = new ClassNode();
    new ClassReader(bytes).accept(cls, 0);
    boolean bound = false;
    boolean started = false;
    for (var method : cls.methods) {
      if (!method.name.equals("grpcServer")) continue;
      var code = method.instructions;
      for (var insn : code.toArray()) {
        if (!(insn instanceof MethodInsnNode call)) continue;
        if (call.owner.equals(BUILDER) && call.name.equals("forPort") && call.desc.equals("(I)L" + BUILDER + ";")) {
          code.insertBefore(call, new MethodInsnNode(Opcodes.INVOKESTATIC, BRIDGE, "address", "(I)Ljava/net/SocketAddress;", false));
          call.name = "forAddress";
          call.desc = "(Ljava/net/SocketAddress;)L" + BUILDER + ";";
          bound = true;
        } else if (call.owner.equals(BUILDER) && call.name.equals("forAddress") && call.desc.equals("(Ljava/net/SocketAddress;)L" + BUILDER + ";")) {
          code.insertBefore(call, new MethodInsnNode(Opcodes.INVOKESTATIC, BRIDGE, "address", "(Ljava/net/SocketAddress;)Ljava/net/SocketAddress;", false));
          bound = true;
        } else if (call.owner.equals("io/grpc/Server") && call.name.equals("start") && call.desc.equals("()Lio/grpc/Server;")) {
          code.insert(call, new MethodInsnNode(Opcodes.INVOKESTATIC, BRIDGE, "started", "(Ljava/lang/Object;)V", false));
          code.insert(call, new InsnNode(Opcodes.DUP));
          started = true;
        }
      }
    }
    if (!bound || !started) throw new IllegalStateException("Unsupported Maestro driver");
    ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    cls.accept(writer);
    return writer.toByteArray();
  }
}
