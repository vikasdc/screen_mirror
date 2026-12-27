package com.screenmirror;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.provider.MediaStore;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

@RunWith(AndroidJUnit4.class)
public class MediaServerTest {

    private ContentResolver resolver;
    private MediaServer server;
    private String base;
    private byte[] video;
    private String videoPath;

    @Before
    public void setUp() throws Exception {
        resolver = InstrumentationRegistry.getInstrumentation().getTargetContext().getContentResolver();
        server = new MediaServer(resolver, null);
        video = new byte[300_000];
        for (int i = 0; i < video.length; i++) video[i] = (byte) (i * 31);
        File file = File.createTempFile("clip", ".mp4", InstrumentationRegistry.getInstrumentation()
                .getTargetContext().getCacheDir());
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(video);
        }
        videoPath = share(Uri.fromFile(file));
    }

    private String share(Uri uri) {
        String url = server.share(uri);
        int slash = url.indexOf('/', "http://".length());
        base = url.substring(0, slash);
        return url.substring(slash);
    }

    @Test
    public void newFileRevokesTheOldLink() throws Exception {
        String newer = share(Uri.fromFile(new File("/dev/null")));
        assertTrue(request("GET", videoPath, null).head.startsWith("HTTP/1.1 404"));
        assertTrue(!newer.equals(videoPath));
    }

    @Test
    public void refusesOtherDevices() throws Exception {
        server.close();
        server = new MediaServer(resolver, InetAddress.getByName("10.99.99.99"));
        String path = share(Uri.fromFile(new File("/dev/null")));
        try {
            assertEquals("", request("GET", path, null).head);
        } catch (IOException expected) {
            // The refused connection may also surface as a reset.
        }
    }

    @After
    public void tearDown() {
        server.close();
    }

    @Test
    public void servesWholeFile() throws Exception {
        Response r = request("GET", videoPath, null);
        assertTrue(r.head, r.head.startsWith("HTTP/1.1 200"));
        assertArrayEquals(video, r.body);
    }

    @Test
    public void servesRanges() throws Exception {
        Response middle = request("GET", videoPath, "bytes=1000-1999");
        assertTrue(middle.head, middle.head.startsWith("HTTP/1.1 206"));
        assertTrue(middle.head, middle.head.contains("Content-Range: bytes 1000-1999/300000"));
        assertArrayEquals(Arrays.copyOfRange(video, 1000, 2000), middle.body);

        assertArrayEquals(Arrays.copyOfRange(video, 299_000, 300_000), request("GET", videoPath, "bytes=299000-").body);
        assertArrayEquals(Arrays.copyOfRange(video, 299_990, 300_000), request("GET", videoPath, "bytes=-10").body);
        assertTrue(request("GET", videoPath, "bytes=300000-").head.startsWith("HTTP/1.1 416"));
    }

    @Test
    public void headHasLengthAndNoBody() throws Exception {
        Response r = request("HEAD", videoPath, null);
        assertTrue(r.head, r.head.contains("Content-Length: 300000"));
        assertEquals(0, r.body.length);
    }

    @Test
    public void rejectsUnknownPaths() throws Exception {
        assertTrue(request("GET", "/wrong", null).head.startsWith("HTTP/1.1 404"));
        assertTrue(request("GET", videoPath + "9", null).head.startsWith("HTTP/1.1 404"));
    }

    @Test
    public void shrinksLargePhotosToJpeg() throws Exception {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, "aircast-test.png");
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        try {
            try (OutputStream out = resolver.openOutputStream(uri)) {
                Bitmap.createBitmap(4000, 3000, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            Response r = request("GET", share(uri), null);
            assertTrue(r.head, r.head.contains("Content-Type: image/jpeg"));
            Bitmap served = BitmapFactory.decodeByteArray(r.body, 0, r.body.length);
            assertEquals(1920, served.getWidth());
            assertEquals(1440, served.getHeight());
        } finally {
            resolver.delete(uri, null, null);
        }
    }

    private static final class Response {
        String head;
        byte[] body;
    }

    private Response request(String method, String path, String range) throws Exception {
        String[] address = base.substring("http://".length()).split(":");
        try (Socket socket = new Socket(address[0], Integer.parseInt(address[1]))) {
            String request = method + " " + path + " HTTP/1.1\r\nHost: tv\r\n"
                    + (range == null ? "" : "Range: " + range + "\r\n") + "\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) all.write(buffer, 0, n);
            byte[] bytes = all.toByteArray();
            String text = new String(bytes, StandardCharsets.ISO_8859_1);
            int split = bytes.length == 0 ? 0 : text.indexOf("\r\n\r\n") + 4;
            Response r = new Response();
            r.head = text.substring(0, split);
            r.body = Arrays.copyOfRange(bytes, split, bytes.length);
            return r;
        }
    }
}
