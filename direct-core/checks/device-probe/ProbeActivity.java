package com.v2ray.ang.directprobe;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;

/** Independent app UID, never bind to an underlying network or bypass Android VPN. */
public final class ProbeActivity extends Activity {
    private static final String TAG = "DirectCoreLanProbe";
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TextView display = new TextView(this);
        display.setText("LAN probe running");
        setContentView(display);
        final String host = getIntent().getStringExtra("host");
        final String nonce = getIntent().getStringExtra("nonce");
        final int port = getIntent().getIntExtra("port", -1);
        new Thread(() -> {
            String result;
            try {
                if (host == null || !host.matches("[0-9a-fA-F:.]+") ||
                        nonce == null || !nonce.matches("[0-9a-f]{32}") || port < 1024 || port > 65535)
                    throw new IllegalArgumentException("bad fixture parameters");
                InetAddress ip = InetAddress.getByName(host);
                if (!ip.isSiteLocalAddress() && !(ip instanceof Inet6Address && (ip.getAddress()[0] & 0xfe) == 0xfc))
                    throw new IllegalArgumentException("fixture must be LAN");
                byte[] challenge = nonce.getBytes(StandardCharsets.US_ASCII);
                boolean tcp = tcp(ip, port, challenge);
                boolean udp = udp(ip, port, challenge);
                result = "nonce=" + nonce + " TCP=" + (tcp ? "PASS" : "FAIL") + " UDP=" + (udp ? "PASS" : "FAIL");
            } catch (Exception e) {
                result = "nonce=" + nonce + " ERROR=" + e.getClass().getSimpleName();
            }
            Log.i(TAG, result);
            final String message = result;
            runOnUiThread(() -> display.setText(message));
        }, "lan-probe").start();
    }
    private static boolean tcp(InetAddress ip, int port, byte[] challenge) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, port), 3000);
            s.setSoTimeout(3000);
            s.getOutputStream().write(challenge);
            s.getOutputStream().flush();
            byte[] response = new byte[challenge.length];
            new DataInputStream(s.getInputStream()).readFully(response);
            return java.util.Arrays.equals(challenge, response);
        } catch (IOException e) { return false; }
    }
    private static boolean udp(InetAddress ip, int port, byte[] challenge) {
        try (DatagramSocket s = new DatagramSocket()) {
            s.connect(ip, port);
            s.setSoTimeout(3000);
            s.send(new DatagramPacket(challenge, challenge.length));
            byte[] bytes = new byte[challenge.length + 1];
            DatagramPacket packet = new DatagramPacket(bytes, bytes.length);
            s.receive(packet);
            return packet.getLength() == challenge.length &&
                java.util.Arrays.equals(challenge, java.util.Arrays.copyOf(bytes, packet.getLength()));
        } catch (IOException e) { return false; }
    }
}
