package dev.apksim;

import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

/**
 * {@link MaestroDriver#adapt} on each way a Maestro driver has started its server (scripts/check-maestro-driver.sh, no
 * Maestro needed): 2.2 to 2.13 name the port (`forPort`), 2.14 an address of every interface with it (`forAddress`),
 * which was "Unsupported Maestro driver" and the end of the instance. Each must come out bound to the address apksim
 * gives and report the started server, and a driver that does neither is still refused.
 */
public final class MaestroDriverCheck {
  private static final String BUILDER = "io/grpc/netty/shaded/io/grpc/netty/NettyServerBuilder";

  private MaestroDriverCheck() {}

  public static void main(String[] args) {
    List<String> bad = new ArrayList<>();
    for (String how : new String[] {"forPort", "forAddress"}) {
      List<String> calls = calls(MaestroDriver.adapt(driver(how)));
      String want = how.equals("forPort")
          ? "dev/apksim/MaestroDriver.address(I)Ljava/net/SocketAddress;"
          : "dev/apksim/MaestroDriver.address(Ljava/net/SocketAddress;)Ljava/net/SocketAddress;";
      int bridge = calls.indexOf(want);
      int builder = calls.indexOf(BUILDER + ".forAddress(Ljava/net/SocketAddress;)L" + BUILDER + ";");
      int start = calls.indexOf("io/grpc/Server.start()Lio/grpc/Server;");
      int started = calls.indexOf("dev/apksim/MaestroDriver.started(Ljava/lang/Object;)V");
      if (bridge < 0 || builder != bridge + 1) bad.add(how + ": the server is not bound to apksim's address: " + calls);
      if (start < 0 || started != start + 1) bad.add(how + ": the started server is not reported: " + calls);
      if (calls.stream().anyMatch(c -> c.contains(".forPort("))) bad.add(how + ": forPort is still called: " + calls);
    }
    try {
      MaestroDriver.adapt(driver("none"));
      bad.add("a driver that starts no server was not refused");
    } catch (IllegalStateException expected) {
      // "Unsupported Maestro driver"
    }
    bad.forEach(b -> System.err.println("FAIL: " + b));
    if (!bad.isEmpty()) System.exit(1);
    System.out.println("maestro driver check passed: forPort (2.2 to 2.13) and forAddress (2.14) are adapted, another shape is refused");
  }

  /** A driver class whose grpcServer builds its server the given way; only the calls matter, it is never run. */
  private static byte[] driver(String how) {
    ClassWriter w = new ClassWriter(0);
    w.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "dev/mobile/maestro/MaestroDriverService", null, "java/lang/Object", null);
    MethodVisitor m = w.visitMethod(Opcodes.ACC_PUBLIC, "grpcServer", "()V", null, null);
    m.visitCode();
    if (how.equals("forPort")) {
      m.visitIntInsn(Opcodes.SIPUSH, 7001);
      m.visitMethodInsn(Opcodes.INVOKESTATIC, BUILDER, "forPort", "(I)L" + BUILDER + ";", false);
    } else if (how.equals("forAddress")) {
      m.visitTypeInsn(Opcodes.NEW, "java/net/InetSocketAddress");
      m.visitInsn(Opcodes.DUP);
      m.visitIntInsn(Opcodes.SIPUSH, 7001);
      m.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/net/InetSocketAddress", "<init>", "(I)V", false);
      m.visitMethodInsn(Opcodes.INVOKESTATIC, BUILDER, "forAddress", "(Ljava/net/SocketAddress;)L" + BUILDER + ";", false);
    }
    if (!how.equals("none")) {
      m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, BUILDER, "build", "()Lio/grpc/Server;", false);
      m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "io/grpc/Server", "start", "()Lio/grpc/Server;", false);
      m.visitInsn(Opcodes.POP);
    }
    m.visitInsn(Opcodes.RETURN);
    m.visitMaxs(3, 1);
    m.visitEnd();
    w.visitEnd();
    return w.toByteArray();
  }

  private static List<String> calls(byte[] bytes) {
    ClassNode cls = new ClassNode();
    new ClassReader(bytes).accept(cls, 0);
    List<String> out = new ArrayList<>();
    for (var method : cls.methods) {
      for (var insn : method.instructions.toArray()) {
        if (insn instanceof MethodInsnNode call) out.add(call.owner + "." + call.name + call.desc);
      }
    }
    return out;
  }
}
