package dev.ventry.raschet.ci.uiprobe;

import android.app.Instrumentation;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Bundle;
import android.view.accessibility.AccessibilityNodeInfo;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.UiDevice;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** CI-only instrumentation, targeting the separate empty probe app. */
@RunWith(AndroidJUnit4.class)
public final class HierarchyProbeTest {
    private static final int MAX_XML_BYTES = 8 * 1024 * 1024;
    private static final byte[] NO_ACTIVE_ROOT =
            "NO_ACTIVE_ROOT".getBytes(StandardCharsets.US_ASCII);

    @Test
    public void serveFreshHierarchies() throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        String socketName = args.getString("probeSocket");
        String token = args.getString("probeToken");
        assertNotNull(socketName);
        assertNotNull(token);
        assertTrue(socketName.matches("raschet-ci-[a-f0-9]{32}"));
        assertTrue(token.matches("[a-f0-9]{32}"));
        byte[] expectedToken = token.getBytes(StandardCharsets.US_ASCII);
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        UiDevice device = UiDevice.getInstance(instrumentation);
        int dumps = 0;
        try (LocalServerSocket server = new LocalServerSocket(socketName)) {
            while (true) {
                try (LocalSocket client = server.accept()) {
                    client.setSoTimeout(5000);
                    DataInputStream input = new DataInputStream(client.getInputStream());
                    DataOutputStream output = new DataOutputStream(client.getOutputStream());
                    byte[] received = new byte[32];
                    input.readFully(received);
                    if (!MessageDigest.isEqual(expectedToken, received)) {
                        continue;
                    }
                    int command = input.readUnsignedByte();
                    if (command == 'P') {
                        reply(output, "PONG".getBytes(StandardCharsets.US_ASCII));
                    } else if (command == 'S') {
                        assertTrue("No fresh hierarchy requests were executed", dumps > 0);
                        reply(output, ("STOP " + dumps).getBytes(StandardCharsets.US_ASCII));
                        break;
                    } else if (command == 'D') {
                        ByteArrayOutputStream xml = new ByteArrayOutputStream();
                        device.dumpWindowHierarchy(xml);
                        // AndroidX dumps multiple windows. Preserve the legacy active-root scope.
                        AccessibilityNodeInfo active = instrumentation.getUiAutomation().getRootInActiveWindow();
                        // Window transitions may briefly leave no active accessibility root.
                        // Report that specific condition without killing the probe server.
                        // The client must request a new dump within its existing retry bound.
                        if (active == null) {
                            reply(output, NO_ACTIVE_ROOT);
                            continue;
                        }
                        CharSequence pkg = active.getPackageName();
                        CharSequence cls = active.getClassName();
                        assertNotNull(pkg);
                        assertNotNull(cls);
                        byte[] prefix = (pkg + "\n" + cls + "\n").getBytes(StandardCharsets.UTF_8);
                        assertTrue("Empty or oversized hierarchy", xml.size() > 0 && xml.size() + prefix.length <= MAX_XML_BYTES);
                        ByteArrayOutputStream payload = new ByteArrayOutputStream();
                        payload.write(prefix);
                        xml.writeTo(payload);
                        reply(output, payload.toByteArray());
                        dumps++;
                    } else {
                        throw new IllegalArgumentException("Unsupported probe operation");
                    }
                }
            }
        }
    }

    private static void reply(DataOutputStream output, byte[] payload) throws Exception {
        output.writeInt(payload.length);
        output.write(payload);
        output.flush();
    }
}
