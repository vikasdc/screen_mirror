package com.screenmirror;

import android.content.ContentResolver;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.SystemClock;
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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Minimal HTTP server that lets a Cast device on the same Wi-Fi fetch the files
 * the user picked. It lives for one cast session, answers only that device, and
 * gives every file its own unguessable path.
 */
final class MediaServer implements Closeable {

    private static final String TAG = "MediaServer";
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final int HEADER_DEADLINE_MS = 10_000;
    private static final int MAX_CONNECTIONS = 8;

    private final ContentResolver resolver;
    private final ServerSocket server;
    /** The only address served. Null until a caller proves it has the URL. */
    private InetAddress peer;
    private final Thread acceptThread = new Thread(this::acceptLoop, TAG);
    private final ExecutorService pool = new ThreadPoolExecutor(0, MAX_CONNECTIONS,
            10, TimeUnit.SECONDS, new SynchronousQueue<>());
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private final Map<String, Uri> items = new ConcurrentHashMap<>();

    private Uri cachedPhotoUri;
    private byte[] cachedPhoto;

    /** Blocking. Fails when the phone has no local network address. */
    MediaServer(ContentResolver resolver, InetAddress castDevice) throws IOException {
        this.resolver = resolver;
        // The URL is IPv4, so an IPv6 device address can't be compared with the caller's.
        // The first caller to present a valid path is then taken to be the TV.
        if (castDevice instanceof Inet4Address) peer = castDevice;
        InetAddress local = localAddressFor(castDevice);
        if (local == null) throw new IOException("No local network address");
        server = new ServerSocket(0, MAX_CONNECTIONS, local);
        acceptThread.start();
    }

    /** Replaces whatever was shared before and returns the new file's URL. */
    String share(Uri uri) {
        byte[] random = new byte[16];
        new SecureRandom().nextBytes(random);
        StringBuilder path = new StringBuilder("/");
        for (byte b : random) path.append(String.format(Locale.ROOT, "%02x", b));
        items.clear();
        items.put(path.toString(), uri);
        return "http://" + server.getInetAddress().getHostAddress() + ":" + server.getLocalPort() + path;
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
            Socket socket;
            try {
                socket = server.accept();
            } catch (IOException e) {
                if (!server.isClosed()) Log.w(TAG, "Accept failed", e);
                continue;
            }
            open.add(socket);
            try {
                if (!isAllowed(socket.getInetAddress(), false)) throw new RejectedExecutionException("Not the cast device");
                pool.execute(() -> serve(socket));
            } catch (RejectedExecutionException e) {
                Log.d(TAG, "Connection refused: " + e.getMessage());
                closeQuietly(socket);
            }
        }
    }

    private synchronized boolean isAllowed(InetAddress caller, boolean hasValidPath) {
        if (peer == null && hasValidPath) peer = caller;
        return peer == null || peer.equals(caller);
    }

    private void closeQuietly(Socket socket) {
        open.remove(socket);
        try {
            socket.close();
        } catch (IOException e) {
            Log.d(TAG, "Close failed: " + e.getMessage());
        }
    }

    private void serve(Socket socket) {
        try {
            OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 64 * 1024);
            String[] lines = readHeader(socket).split("\r\n");
            String[] request = lines[0].split(" ");
            if (request.length < 2) return;
            if (!isAllowed(socket.getInetAddress(), items.containsKey(request[1]))) return;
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
        } finally {
            closeQuietly(socket);
        }
    }

    private static String readHeader(Socket socket) throws IOException {
        InputStream in = new BufferedInputStream(socket.getInputStream());
        long deadline = SystemClock.elapsedRealtime() + HEADER_DEADLINE_MS;
        StringBuilder header = new StringBuilder();
        while (true) {
            long left = deadline - SystemClock.elapsedRealtime();
            if (left <= 0) throw new IOException("Header took too long");
            socket.setSoTimeout((int) left);
            int c = in.read();
            if (c == -1) break;
            header.append((char) c);
            if (c == '\n' && header.length() >= 4
                    && header.substring(header.length() - 4).equals("\r\n\r\n")) break;
            if (header.length() > MAX_HEADER_BYTES) throw new IOException("Header too large");
        }
        return header.toString();
    }

    private void respond(OutputStream out, String method, String path, String range) throws IOException {
        Uri uri = items.get(path);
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
        items.clear();
        pool.shutdownNow();
        for (Socket socket : open) closeQuietly(socket);
    }
}
