package io.qapilot;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.content.res.Resources;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * qapilot's on-device agent for Android. Started by app_process as the shell user (nothing is installed — the same way
 * the platform's own `uiautomator` command runs), it holds one UiAutomation connection and answers on 127.0.0.1:<port>:
 *
 *   request:  one line, "<command> [argument]\n"
 *   answer:   "OK <n>\n" or "ERR <n>\n", then n bytes
 *
 *   ping            the version it was started with
 *   info            "<width> <height> <rotation>" of the display
 *   tree            every window's views as uiautomator XML, read without waiting for the app to be idle
 *   type <base64>   UTF-8 text typed into the focused field: key events where a key makes the character, else set text
 *   erase <n>       the cursor to the end, then n deletes
 *   quit            stops the agent
 *
 * Taps, swipes, keys and screenshots do not need it: qapilot sends those over adb.
 */
public final class Agent {
    private static UiAutomation ua;
    private static String version = "dev";

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 7102;
        if (args.length > 1) version = args[1];
        if (args.length > 2) {
            PrintStream log = new PrintStream(new FileOutputStream(args[2]), true);
            System.setOut(log);
            System.setErr(log);
        }
        // A process started by app_process has no main looper; the accessibility client posts to it.
        Looper.prepareMainLooper();
        HandlerThread thread = new HandlerThread("qapilot-agent");
        thread.start();
        ua = connect(thread.getLooper());
        AccessibilityServiceInfo info = ua.getServiceInfo();
        info.flags |= AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        ua.setServiceInfo(info);
        ServerSocket server = new ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"));
        System.out.println("qapilot agent " + version + " listening on " + port);
        Thread requests = new Thread(() -> {
            while (true) {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(30_000);
                    serve(s);
                } catch (Exception e) {
                    System.out.println("connection: " + e);
                }
            }
        }, "qapilot-requests");
        requests.start();
        Looper.loop();
    }

    /** UiAutomation over a UiAutomationConnection, as the platform's UiAutomationShellWrapper does (hidden APIs). */
    private static UiAutomation connect(Looper looper) throws Exception {
        Class<?> iface = Class.forName("android.app.IUiAutomationConnection");
        Object connection = Class.forName("android.app.UiAutomationConnection").getDeclaredConstructor().newInstance();
        Constructor<UiAutomation> ctor = UiAutomation.class.getDeclaredConstructor(Looper.class, iface);
        ctor.setAccessible(true);
        UiAutomation u = ctor.newInstance(looper, connection);
        Method connect;
        try {
            connect = UiAutomation.class.getDeclaredMethod("connect", int.class);
            connect.setAccessible(true);
            connect.invoke(u, 0);
        } catch (NoSuchMethodException e) {
            connect = UiAutomation.class.getDeclaredMethod("connect");
            connect.setAccessible(true);
            connect.invoke(u);
        }
        return u;
    }

    private static void serve(Socket s) throws Exception {
        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        OutputStream out = s.getOutputStream();
        String line = in.readLine();
        if (line == null) return;
        int sp = line.indexOf(' ');
        String cmd = sp < 0 ? line : line.substring(0, sp);
        String arg = sp < 0 ? "" : line.substring(sp + 1);
        byte[] body;
        boolean ok = true;
        try {
            body = run(cmd, arg).getBytes(StandardCharsets.UTF_8);
        } catch (Throwable e) {
            ok = false;
            Throwable c = e.getCause() != null ? e.getCause() : e;
            body = (c.getClass().getSimpleName() + ": " + c.getMessage()).getBytes(StandardCharsets.UTF_8);
        }
        out.write(((ok ? "OK " : "ERR ") + body.length + "\n").getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
        if (cmd.equals("quit")) System.exit(0);
    }

    private static String run(String cmd, String arg) throws Exception {
        switch (cmd) {
            case "ping":
            case "quit":
                return version;
            case "info": {
                int[] d = display();
                return d[0] + " " + d[1] + " " + d[2];
            }
            case "tree":
                return tree();
            case "type":
                return type(new String(Base64.decode(arg, Base64.DEFAULT), StandardCharsets.UTF_8));
            case "erase":
                return erase(Integer.parseInt(arg.trim()));
            default:
                throw new IllegalArgumentException("unknown command " + cmd);
        }
    }

    /** Width, height and rotation of the default display, as the screen is turned now. */
    private static int[] display() {
        try {
            Class<?> dmg = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object global = dmg.getMethod("getInstance").invoke(null);
            Object di = dmg.getMethod("getDisplayInfo", int.class).invoke(global, 0);
            Class<?> c = di.getClass();
            return new int[] {c.getField("logicalWidth").getInt(di), c.getField("logicalHeight").getInt(di), c.getField("rotation").getInt(di)};
        } catch (Throwable t) {
            DisplayMetrics m = Resources.getSystem().getDisplayMetrics();
            return new int[] {m.widthPixels, m.heightPixels, 0};
        }
    }

    // ---------- the screen ----------

    private static String tree() {
        int[] d = display();
        StringBuilder sb = new StringBuilder(64 * 1024);
        sb.append("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation=\"").append(d[2]).append("\">");
        // The active window first (UiAutomation sometimes leaves it out of getWindows()), then every other one: dialogs,
        // the keyboard, system bars.
        Set<Integer> seen = new HashSet<>();
        AccessibilityNodeInfo active = ua.getRootInActiveWindow();
        if (active != null) {
            seen.add(active.getWindowId());
            dump(active, 0, sb, d[0], d[1], 0);
        }
        List<AccessibilityWindowInfo> windows = ua.getWindows();
        if (windows != null) {
            for (AccessibilityWindowInfo w : windows) {
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null || !seen.add(root.getWindowId())) continue;
                dump(root, 0, sb, d[0], d[1], 0);
            }
        }
        return sb.append("</hierarchy>").toString();
    }

    private static void dump(AccessibilityNodeInfo n, int index, StringBuilder sb, int width, int height, int depth) {
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        if (!r.intersect(0, 0, width, height)) r.setEmpty();
        sb.append("<node index=\"").append(index).append('"');
        attr(sb, "text", n.getText());
        attr(sb, "resource-id", n.getViewIdResourceName());
        attr(sb, "class", n.getClassName());
        attr(sb, "package", n.getPackageName());
        attr(sb, "content-desc", n.getContentDescription());
        attr(sb, "hint", n.getHintText());
        flag(sb, "checkable", n.isCheckable());
        flag(sb, "checked", n.isChecked());
        flag(sb, "clickable", n.isClickable());
        flag(sb, "enabled", n.isEnabled());
        flag(sb, "focusable", n.isFocusable());
        flag(sb, "focused", n.isFocused());
        flag(sb, "scrollable", n.isScrollable());
        flag(sb, "long-clickable", n.isLongClickable());
        flag(sb, "password", n.isPassword());
        flag(sb, "selected", n.isSelected());
        sb.append(" bounds=\"[").append(r.left).append(',').append(r.top).append("][").append(r.right).append(',').append(r.bottom).append("]\">");
        if (depth < 120) {
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null && c.isVisibleToUser()) dump(c, i, sb, width, height, depth + 1);
            }
        }
        sb.append("</node>");
    }

    private static void flag(StringBuilder sb, String name, boolean v) {
        sb.append(' ').append(name).append("=\"").append(v).append('"');
    }

    private static void attr(StringBuilder sb, String name, CharSequence v) {
        sb.append(' ').append(name).append("=\"");
        if (v != null) {
            for (int i = 0; i < v.length(); i++) {
                char c = v.charAt(i);
                switch (c) {
                    case '&': sb.append("&amp;"); break;
                    case '<': sb.append("&lt;"); break;
                    case '>': sb.append("&gt;"); break;
                    case '"': sb.append("&quot;"); break;
                    case '\n': sb.append("&#10;"); break;
                    case '\r': sb.append("&#13;"); break;
                    case '\t': sb.append("&#9;"); break;
                    default:
                        if (c >= 0x20 && c != 0xFFFE && c != 0xFFFF) sb.append(c); // XML has no other control characters
                }
            }
        }
        sb.append('"');
    }

    // ---------- typing ----------

    private static AccessibilityNodeInfo focusedInput() {
        AccessibilityNodeInfo f = ua.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f == null) {
            AccessibilityNodeInfo root = ua.getRootInActiveWindow();
            if (root != null) f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        }
        return f;
    }

    private static void key(KeyEvent e) {
        long now = SystemClock.uptimeMillis();
        KeyEvent ev = new KeyEvent(now, now, e.getAction(), e.getKeyCode(), 0, e.getMetaState(), KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        if (!ua.injectInputEvent(ev, true)) throw new IllegalStateException("the key event was not injected");
    }

    private static void press(int code) {
        key(new KeyEvent(KeyEvent.ACTION_DOWN, code));
        key(new KeyEvent(KeyEvent.ACTION_UP, code));
    }

    /**
     * Like a person, key by key, when the virtual keyboard has a key for every character. Text it has no key for
     * (Greek, emoji) is added to the end of the focused field in one go — mixing the two loses keys typed right after
     * the field's text was set (the field restarts its input connection).
     */
    private static String type(String text) {
        KeyEvent[] evs = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray());
        if (evs != null) {
            for (KeyEvent e : evs) key(e);
            return "typed by key";
        }
        AccessibilityNodeInfo f = focusedInput();
        if (f == null) throw new IllegalStateException("no focused text field to type into");
        f.refresh(); // the text as the app has it now (the cached copy can be behind)
        CharSequence cur = f.isShowingHintText() ? null : f.getText();
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, (cur == null ? "" : cur.toString()) + text);
        if (!f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) throw new IllegalStateException("the focused field did not take the text");
        return "typed by setting the text";
    }

    private static String erase(int n) {
        press(KeyEvent.KEYCODE_MOVE_END);
        for (int i = 0; i < n; i++) press(KeyEvent.KEYCODE_DEL);
        return "erased " + n;
    }
}
