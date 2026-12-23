import com.sun.jdi.*;
import com.sun.jdi.connect.*;
import com.sun.jdi.event.*;
import com.sun.jdi.request.*;
import java.util.*;

/**
 * Cmd+V without a window: {@code java scripts/jdi/Paste.java PORT TEXT} gives a headless instance started with
 * {@code --debug PORT} the events native/simwindow.m's pasteClipboard posts, one per character, as the answers of
 * SimWindow.poll. The `paste` command goes another way, through the script queue. For flutter-check.py's text_pasted.
 */
public class Paste {
  public static void main(String[] a) throws Exception {
    AttachingConnector c = Bootstrap.virtualMachineManager().attachingConnectors().stream()
        .filter(x -> x.name().equals("com.sun.jdi.SocketAttach")).findFirst().get();
    Map<String, Connector.Argument> args = c.defaultArguments();
    args.get("port").setValue(a[0]);
    VirtualMachine vm = c.attach(args);
    ClassType window = (ClassType) vm.classesByName("dev.apksim.SimWindow").get(0);
    ClassType event = (ClassType) vm.classesByName("dev.apksim.SimWindow$Event").get(0);
    Method make = event.methodsByName("<init>").get(0);
    int type = ((IntegerValue) window.getValue(window.fieldByName("CHAR"))).value();
    BreakpointRequest r = vm.eventRequestManager().createBreakpointRequest(window.methodsByName("poll").get(0).location());
    r.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
    r.enable();
    for (int i = 0; i < a[1].length(); ) {
      EventSet set = vm.eventQueue().remove();
      for (Event e : set) {
        if (e instanceof VMDeathEvent || e instanceof VMDisconnectEvent) throw new IllegalStateException("the instance ended");
        if (!(e instanceof BreakpointEvent b)) continue;
        List<Value> of = List.of(vm.mirrorOf(type), vm.mirrorOf(0f), vm.mirrorOf(1f), vm.mirrorOf((float) a[1].charAt(i++)));
        b.thread().forceEarlyReturn(event.newInstance(b.thread(), make, of, ObjectReference.INVOKE_SINGLE_THREADED));
      }
      if (i == a[1].length()) r.disable();
      set.resume();
    }
    vm.dispose();
  }
}
