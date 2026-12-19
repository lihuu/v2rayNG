import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Locale;

/**
 * Minimal fixed-length TCP download client for the v2rayNG power benchmark.
 *
 * It only reads exactly expectedBytes from the server and checks that the
 * server closes the stream afterwards. No files are read or written.
 *
 * Output protocol: one line starting with "POWER_BENCH_RESULT " followed by
 * a small hand-written JSON object.
 */
public final class PowerDownloadClient {
    private static String jsonString(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder();
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\':
                    sb.append("\\\\");
                    break;
                case '"':
                    sb.append("\\\"");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20 || c > 0x7e) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static void printResult(
            boolean ok,
            long expectedBytes,
            long receivedBytes,
            double elapsedSeconds,
            String error) {
        System.out.println(
                "POWER_BENCH_RESULT {"
                        + "\"ok\":" + (ok ? "true" : "false") + ","
                        + "\"expected_bytes\":" + expectedBytes + ","
                        + "\"received_bytes\":" + receivedBytes + ","
                        + "\"elapsed_s\":" + String.format(Locale.ROOT, "%.6f", elapsedSeconds) + ","
                        + "\"error\":" + jsonString(error)
                        + "}");
        System.out.flush();
    }

    public static void main(String[] args) {
        long startNanos = System.nanoTime();
        long expectedBytes = -1L;
        long receivedBytes = 0L;
        String error = null;
        boolean ok = false;

        try {
            if (args.length != 4) {
                throw new IllegalArgumentException(
                        "usage: PowerDownloadClient <host> <port> <expected_bytes> <timeout_ms>");
            }
            String host = args[0];
            int port = Integer.parseInt(args[1]);
            expectedBytes = Long.parseLong(args[2]);
            long timeoutMs = Long.parseLong(args[3]);
            if (port <= 0 || port > 65535) {
                throw new IllegalArgumentException("invalid port");
            }
            if (expectedBytes <= 0) {
                throw new IllegalArgumentException("expected_bytes must be positive");
            }
            if (timeoutMs <= 0) {
                throw new IllegalArgumentException("timeout_ms must be positive");
            }

            Socket socket = new Socket();
            boolean eof = false;
            boolean extra = false;
            int connectTimeoutMs = (int) Math.min(timeoutMs, 15000L);
            try {
                socket.connect(new InetSocketAddress(host, port), connectTimeoutMs);
                socket.setSoTimeout(1000);
                InputStream in = socket.getInputStream();
                byte[] buffer = new byte[65536];
                long deadlineNanos = startNanos + timeoutMs * 1_000_000L;

                while (receivedBytes < expectedBytes) {
                    if (System.nanoTime() > deadlineNanos) {
                        throw new IOException("deadline exceeded before expected bytes");
                    }
                    int want = (int) Math.min(buffer.length, expectedBytes - receivedBytes);
                    int read;
                    try {
                        read = in.read(buffer, 0, want);
                    } catch (SocketTimeoutException timeout) {
                        continue;
                    }
                    if (read < 0) {
                        eof = true;
                        break;
                    }
                    receivedBytes += read;
                }

                if (!eof && receivedBytes == expectedBytes) {
                    socket.setSoTimeout(3000);
                    try {
                        int next = in.read();
                        if (next >= 0) {
                            extra = true;
                            error = "server sent more bytes than expected";
                        } else {
                            eof = true;
                        }
                    } catch (SocketTimeoutException timeout) {
                        error = "timeout waiting for server EOF after expected bytes";
                    }
                }

                if (receivedBytes < expectedBytes) {
                    error = "short read: expected " + expectedBytes + " bytes, got " + receivedBytes;
                } else if (extra) {
                    error = "server sent extra bytes after expected length";
                } else if (error == null && (!eof || receivedBytes != expectedBytes)) {
                    error = "fixed-length protocol check failed";
                } else if (error == null) {
                    ok = true;
                }
            } finally {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // best effort close
                }
            }
        } catch (Exception e) {
            error = e.getClass().getSimpleName() + ": " + e.getMessage();
            ok = false;
        }

        double elapsedSeconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;
        printResult(ok, expectedBytes, receivedBytes, elapsedSeconds, error);
        System.exit(ok ? 0 : 2);
    }
}
