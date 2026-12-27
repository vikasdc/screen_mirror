package com.screenmirror;

import android.content.ContentResolver;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal HTTP server that lets a Cast device on the same Wi-Fi fetch the files
 * the user picked. Every URL carries a random token, so other devices on the
 * network can't guess it.
 */
final class MediaServer implements Closeable {

    private static final String TAG = "MediaServer";
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 30_000;

    private final ContentResolver resolver;
    private final ServerSocket server;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<Uri> items = new CopyOnWriteArrayList<>();
    private final String token;

    private Uri cachedPhotoUri;
    private byte[] cachedPhoto;

    MediaServer(ContentResolver resolver) throws IOException {
        this.resolver = resolver;
        byte[] random = new byte[16];
        new SecureRandom().nextBytes(random);
        StringBuilder hex = new StringBuilder();
        for (byte b : random) hex.append(String.format(Locale.ROOT, "%02x", b));
        token = hex.toString();
        server = new ServerSocket(0);
        pool.execute(this::acceptLoop);
    }

    /** Returns the path under which the item is served. */
    String add(Uri uri) {
        int index = items.indexOf(uri);
        if (index < 0) {
            items.add(uri);
            index = items.indexOf(uri);
        }
        return "/" + token + "/" + index;
    }

    /** Blocking. Returns null when the phone has no local network address. */
    String baseUrl(InetAddress castDevice) {
        InetAddress local = localAddressFor(castDevice);
        return local == null ? null : "http://" + local.getHostAddress() + ":" + server.getLocalPort();
    }

    private static InetAddress localAddressFor(InetAddress target) {
        if (target instanceof Inet4Address) {
            // Connecting a UDP socket sends nothing; it only asks the OS for the route.
            try (DatagramSocket probe = new DatagramSocket()) {
                probe.connect(target, 9);
                InetAddress local = probe.getLocalAddress();
                if (local != null && local.isSiteLocalAddress()) return local;
            } catch (Exception e) {
                Log.w(TAG, "Route lookup failed", e);
            }
        }
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback() || nif.isPointToPoint()) continue;
                for (InetAddress address : Collections.list(nif.getInetAddresses())) {
                    if (address instanceof Inet4Address && address.isSiteLocalAddress()) return address;
                }
            }
        } catch (SocketException e) {
            Log.w(TAG, "Could not list network interfaces", e);
        }
        return null;
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                pool.execute(() -> serve(socket));
            } catch (Exception e) {
                if (!server.isClosed()) Log.w(TAG, "Accept failed", e);
            }
        }
    }

    private void serve(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(SOCKET_TIMEOUT_MS);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 64 * 1024);
            String[] lines = readHeader(new BufferedInputStream(s.getInputStream())).split("\r\n");
            String[] request = lines[0].split(" ");
            if (request.length < 2) return;
            String range = null;
            for (String line : lines) {
                if (line.regionMatches(true, 0, "Range:", 0, 6)) range = line.substring(6).trim();
            }
            respond(out, request[0], request[1], range);
            out.flush();
        } catch (IOException e) {
            // Cast devices routinely drop connections while seeking.
            Log.d(TAG, "Connection closed: " + e.getMessage());
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not serve request", e);
        }
    }

    private static String readHeader(InputStream in) throws IOException {
        StringBuilder header = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            header.append((char) c);
            if (c == '\n' && header.length() >= 4
                    && header.substring(header.length() - 4).equals("\r\n\r\n")) break;
            if (header.length() > MAX_HEADER_BYTES) throw new IOException("Header too large");
        }
        return header.toString();
    }

    private void respond(OutputStream out, String method, String path, String range) throws IOException {
        Uri uri = find(path);
        if (uri == null) {
            writeHead(out, "404 Not Found", null, 0, null);
            return;
        }
        if (method.equals("OPTIONS")) {
            writeHead(out, "204 No Content", null, 0, null);
            return;
        }
        boolean head = method.equals("HEAD");
        if (!head && !method.equals("GET")) {
            writeHead(out, "405 Method Not Allowed", null, 0, null);
            return;
        }

        String type = resolver.getType(uri);
        if (type != null && type.startsWith("image/") && !type.equals("image/gif")) {
            byte[] photo = photo(uri);
            send(out, head, range, "image/jpeg", photo.length, new ByteArrayInputStream(photo));
            return;
        }
        try (AssetFileDescriptor file = resolver.openAssetFileDescriptor(uri, "r")) {
            if (file == null) throw new FileNotFoundException(uri.toString());
            long length = file.getLength();
            try (FileInputStream in = new FileInputStream(file.getFileDescriptor())) {
                in.getChannel().position(file.getStartOffset());
                if (length < 0) length = in.getChannel().size() - file.getStartOffset();
                send(out, head, range, type == null ? "video/mp4" : type, length, in);
            }
        }
    }

    private Uri find(String path) {
        String prefix = "/" + token + "/";
        if (!path.startsWith(prefix)) return null;
        try {
            int index = Integer.parseInt(path.substring(prefix.length()));
            return index >= 0 && index < items.size() ? items.get(index) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private synchronized byte[] photo(Uri uri) throws IOException {
        if (!uri.equals(cachedPhotoUri)) {
            cachedPhoto = Photos.toTvJpeg(resolver, uri);
            cachedPhotoUri = uri;
        }
        return cachedPhoto;
    }

    private static void send(OutputStream out, boolean head, String range, String type,
                             long length, InputStream in) throws IOException {
        long[] span = parseRange(range, length);
        if (span == null) {
            writeHead(out, "416 Range Not Satisfiable", null, 0, "Content-Range: bytes */" + length);
            return;
        }
        long count = span[1] - span[0] + 1;
        if (range == null) {
            writeHead(out, "200 OK", type, length, null);
        } else {
            writeHead(out, "206 Partial Content", type, count,
                    "Content-Range: bytes " + span[0] + "-" + span[1] + "/" + length);
        }
        if (head) return;

        if (in instanceof FileInputStream) {
            FileInputStream file = (FileInputStream) in;
            file.getChannel().position(file.getChannel().position() + span[0]);
        } else if (in.skip(span[0]) != span[0]) {
            throw new IOException("Could not seek");
        }
        byte[] buffer = new byte[64 * 1024];
        while (count > 0) {
            int read = in.read(buffer, 0, (int) Math.min(buffer.length, count));
            if (read < 0) break;
            out.write(buffer, 0, read);
            count -= read;
        }
    }

    /** Returns {first, last} byte positions, or null when the range can't be served. */
    static long[] parseRange(String range, long length) {
        if (range == null) return new long[]{0, length - 1};
        if (!range.startsWith("bytes=") || range.contains(",")) return null;
        String[] parts = range.substring(6).trim().split("-", -1);
        if (parts.length != 2) return null;
        try {
            long first;
            long last = length - 1;
            if (parts[0].isEmpty()) {
                first = Math.max(0, length - Long.parseLong(parts[1]));
            } else {
                first = Long.parseLong(parts[0]);
                if (!parts[1].isEmpty()) last = Math.min(last, Long.parseLong(parts[1]));
            }
            return first <= last ? new long[]{first, last} : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void writeHead(OutputStream out, String status, String type, long length,
                                  String extra) throws IOException {
        StringBuilder head = new StringBuilder("HTTP/1.1 ").append(status).append("\r\n")
                .append("Accept-Ranges: bytes\r\n")
                .append("Access-Control-Allow-Origin: *\r\n")
                .append("Access-Control-Allow-Headers: Range\r\n")
                .append("Connection: close\r\n")
                .append("Content-Length: ").append(length).append("\r\n");
        if (type != null) head.append("Content-Type: ").append(type).append("\r\n");
        if (extra != null) head.append(extra).append("\r\n");
        out.write(head.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    public void close() {
        try {
            server.close();
        } catch (IOException e) {
            Log.w(TAG, "Close failed", e);
        }
        pool.shutdownNow();
    }
}
