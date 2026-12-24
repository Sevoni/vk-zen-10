package app.morphe.extension.vk.upload;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

/**
 * Runtime fixes for VK upload RequestBody implementations.
 *
 * VK's UploadEntity (xsna.p661) and FilePartRequestBody (xsna.vhx) terminate their copy loop
 * when InputStream.available() returns 0. Content provider streams (SAF, MediaStore, FUSE, pipes)
 * frequently report 0 even when data is still available, so the multipart body is truncated after
 * the first few chunks while Content-Length still advertises the full file size.
 *
 * This helper streams until read() returns -1 and resolves file sizes through
 * AssetFileDescriptor / OpenableColumns.SIZE / File.length() with a counting fallback.
 */
@SuppressWarnings("unused")
public final class UploadFix {
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final long LARGE_UPLOAD_THRESHOLD = 10L * 1024L * 1024L;

    private UploadFix() {
    }

    // ---------------------------------------------------------------------------------------------
    // xsna.p661 (UploadEntity.java) - legacy multipart upload used by DocumentUploadTask
    // ---------------------------------------------------------------------------------------------

    public static void p661WriteTo(Object entity, Object sink) throws IOException {
        OutputStream out;
        try {
            out = obtainOutputStream(sink);
        } catch (Throwable t) {
            throw asIOException("Cannot obtain upload sink", t);
        }

        Context context = getAppContext();
        String uriString = (String) getField(entity, "c");
        if (uriString == null) {
            throw new IOException("UploadEntity has no uri");
        }
        Uri uri = parseUri(uriString);
        byte[] header = (byte[]) getField(entity, "d");
        String footerString = (String) getField(entity, "g");
        byte[] footer = footerString != null ? footerString.getBytes(StandardCharsets.UTF_8) : new byte[0];
        Object callback = getField(entity, "e");

        if (header != null && header.length > 0) {
            out.write(header);
        }

        AssetFileDescriptor afd = null;
        InputStream in = null;
        try {
            if (context != null) {
                try {
                    afd = context.getContentResolver().openAssetFileDescriptor(uri, "r");
                } catch (Throwable ignored) {
                }
            }
            if (afd != null) {
                in = afd.createInputStream();
            } else if (context != null) {
                in = context.getContentResolver().openInputStream(uri);
            } else {
                throw new IOException("Application context unavailable");
            }
            if (in == null) {
                throw new FileNotFoundException("Cannot open uri: " + uri);
            }

            long total = -1L;
            try {
                if (afd != null) total = afd.getLength();
            } catch (Throwable ignored) {
            }
            if (total < 0 && context != null) {
                total = queryOpenableSize(context.getContentResolver(), uri);
            }
            int chunksTotal = total > 0 ? (int) Math.ceil(total / 1024.0d) : 0;

            byte[] buffer = new byte[BUFFER_SIZE];
            long bytesReadTotal = 0L;
            long lastProgress = 0L;
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (read == 0) continue;
                out.write(buffer, 0, read);
                out.flush();
                bytesReadTotal += read;
                long now = System.currentTimeMillis();
                if (now - lastProgress >= 150L) {
                    reportProgress(callback, (int) (bytesReadTotal / 1024L), chunksTotal, false);
                    lastProgress = now;
                }
            }
            reportProgress(callback, 10, 10, true);
            if (footer.length > 0) {
                out.write(footer);
            }
            out.flush();
        } catch (IOException e) {
            throw e;
        } catch (Throwable t) {
            throw asIOException("UploadEntity read failed", t);
        } finally {
            closeQuietly(in);
            closeQuietly(afd);
        }
    }

    public static long p661ContentLength(Object entity) {
        byte[] header = (byte[]) getField(entity, "d");
        String footerString = (String) getField(entity, "g");
        int overhead = (header != null ? header.length : 0)
                + (footerString != null ? footerString.getBytes(StandardCharsets.UTF_8).length : 0);

        Context context = getAppContext();
        String uriString = (String) getField(entity, "c");
        if (uriString == null) return overhead;
        Uri uri = parseUri(uriString);
        long size = resolveUriSize(context, uri, true);
        if (size < 0) return -1L;
        return size + overhead;
    }

    // ---------------------------------------------------------------------------------------------
    // xsna.vhx (FilePartRequestBody.kt) - ranged file part (same available() bug)
    // ---------------------------------------------------------------------------------------------

    public static void filePartWriteTo(Object entity, Object sink) throws IOException {
        OutputStream out;
        try {
            out = obtainOutputStream(sink);
        } catch (Throwable t) {
            throw asIOException("Cannot obtain upload sink", t);
        }

        Context context = (Context) getField(entity, "c");
        Uri uri = (Uri) getField(entity, "d");
        long start = getLongField(entity, "f");
        long end = getLongField(entity, "g");
        long length = end - start + 1L;
        if (length < 0) {
            throw new IOException("Invalid range: start=" + start + ", end=" + end);
        }

        AssetFileDescriptor afd = null;
        InputStream in = null;
        try {
            if (context != null) {
                try {
                    afd = context.getContentResolver().openAssetFileDescriptor(uri, "r");
                } catch (Throwable ignored) {
                }
            }
            if (afd != null) {
                in = afd.createInputStream();
            } else if (context != null) {
                in = context.getContentResolver().openInputStream(uri);
            }
            if (in == null) {
                throw new FileNotFoundException("Cannot open uri: " + uri);
            }

            long skipped = 0L;
            byte[] buffer = new byte[BUFFER_SIZE];
            while (skipped < start) {
                long s = in.skip(start - skipped);
                if (s > 0) {
                    skipped += s;
                } else {
                    int r = in.read(buffer, 0, (int) Math.min(buffer.length, start - skipped));
                    if (r == -1) break;
                    skipped += r;
                }
            }

            long remaining = length;
            while (remaining > 0) {
                int toRead = (int) Math.min(buffer.length, remaining);
                int read = in.read(buffer, 0, toRead);
                if (read == -1) break;
                if (read == 0) continue;
                out.write(buffer, 0, read);
                out.flush();
                remaining -= read;
            }
            if (remaining != 0) {
                throw new IOException("Unexpected end of file part, remaining=" + remaining);
            }
        } catch (IOException e) {
            throw e;
        } catch (Throwable t) {
            throw asIOException("FilePart read failed", t);
        } finally {
            closeQuietly(in);
            closeQuietly(afd);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // xsna.wgx (FileFullRequestBody.kt) - whole-file part used by IM/OkHttpExecutor uploads
    // ---------------------------------------------------------------------------------------------

    public static long fullFileContentLength(Object entity) {
        Context context = (Context) getField(entity, "c");
        Uri uri = (Uri) getField(entity, "d");
        return resolveUriSize(context, uri, false);
    }

    /**
     * Replacement for xsna.wgx.writeTo(FileFullRequestBody.kt): streams the whole file through
     * the OkHttp sink until EOF using a 64 KB buffer.
     */
    public static void wgxWriteTo(Object entity, Object sink) throws IOException {
        OutputStream out;
        try {
            out = obtainOutputStream(sink);
        } catch (Throwable t) {
            throw asIOException("Cannot obtain upload sink", t);
        }
        Context context = (Context) getField(entity, "c");
        Uri uri = (Uri) getField(entity, "d");
        if (context == null || uri == null) {
            throw new IOException("FileFullRequestBody missing context/uri: " + uri);
        }
        AssetFileDescriptor afd = null;
        InputStream in = null;
        try {
            try {
                afd = context.getContentResolver().openAssetFileDescriptor(uri, "r");
            } catch (Throwable ignored) {
            }
            if (afd != null) {
                in = afd.createInputStream();
            } else {
                in = context.getContentResolver().openInputStream(uri);
            }
            if (in == null) throw new FileNotFoundException("Cannot open uri: " + uri);
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (read == 0) continue;
                out.write(buffer, 0, read);
            }
            out.flush();
        } catch (IOException e) {
            throw e;
        } catch (Throwable t) {
            throw asIOException("FileFullRequestBody read failed", t);
        } finally {
            closeQuietly(in);
            closeQuietly(afd);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // OkHttp client/request hardening for uploads: force HTTP/1.1
    // ---------------------------------------------------------------------------------------------

    /**
     * Called from OkHttpClient.newCall(Request) for every request. Upload requests are switched
     * from HTTP/2 to HTTP/1.1 so uploads do not depend on HTTP/2 flow control / Knet's HTTP/2 path.
     */
    public static void prepareUploadRequest(Object client, Object request) {
        try {
            if (client == null || request == null) return;
            if (!isUploadRequest(request)) return;
            sanitizeMultipartFilename(request);
            long contentLength = getBodyContentLength(request);
            // VK already sends uploads larger than 10 MiB through OkHttp without Knet; keep
            // OkHttp's default protocols (HTTP/2) for them. Only small uploads are forced to
            // HTTP/1.1, which avoids Knet/Cronet issues without breaking large uploads.
            if (contentLength > LARGE_UPLOAD_THRESHOLD) return;
            forceHttp11(client);
        } catch (Throwable ignored) {
        }
    }

    /**
     * VK's upload frontend (upload_doc.php) rejects/truncates multipart requests when the
     * URL-encoded filename in Content-Disposition is too long (observed >36 chars raw /
     * >130-200 chars encoded header line), returning "no_file" or 504 and making the client
     * retry forever. Shorten the multipart filename to a safe ASCII name while keeping the
     * extension. The final document title is sent separately in docs.save (title = original
     * filename), so the user-visible name stays intact.
     */
    private static void sanitizeMultipartFilename(Object request) {
        try {
            Object body = getField(request, "d");
            sanitizeMultipartBody(body, 0);
        } catch (Throwable ignored) {
        }
    }

    private static void sanitizeMultipartBody(Object body, int depth) {
        if (body == null || depth > 5) return;
        String name = body.getClass().getName();
        if (name.equals("okhttp3.n")) {
            java.util.ArrayList<Object[]> changedParts = new java.util.ArrayList<>();
            Object parts = getField(body, "d");
            if (parts instanceof Iterable) {
                for (Object part : (Iterable<?>) parts) {
                    if (part == null) continue;
                    Object headers = getField(part, "a");
                    if (headers == null) continue;
                    try {
                        String disposition = (String) headers.getClass()
                                .getMethod("a", String.class)
                                .invoke(headers, "Content-Disposition");
                        if (disposition == null) continue;
                        String newDisposition = shortenContentDisposition(disposition);
                        if (newDisposition == null || newDisposition.equals(disposition)) continue;
                        Object builder = headers.getClass().getMethod("d").invoke(headers);
                        builder.getClass().getMethod("h", String.class, String.class)
                                .invoke(builder, "Content-Disposition", newDisposition);
                        Object newHeaders = builder.getClass().getMethod("e").invoke(builder);
                        Field headersField = findField(part.getClass(), "a");
                        if (headersField != null) {
                            headersField.setAccessible(true);
                            headersField.set(part, newHeaders);
                            changedParts.add(new Object[]{part, headers, newHeaders});
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (!changedParts.isEmpty()) {
                // Reset cached contentLength in MultipartBody (field f) after header size changed.
                // If the cache cannot be reset and verified, roll back header changes so the body
                // length can never disagree with its headers.
                boolean resetOk = false;
                try {
                    Field f = findField(body.getClass(), "f");
                    if (f != null) {
                        f.setAccessible(true);
                        f.setLong(body, -1L);
                        resetOk = f.getLong(body) == -1L;
                    }
                } catch (Throwable ignored) {
                }
                if (!resetOk) {
                    for (Object[] entry : changedParts) {
                        try {
                            Field headersField = findField(entry[0].getClass(), "a");
                            if (headersField != null) {
                                headersField.setAccessible(true);
                                headersField.set(entry[0], entry[1]);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            return;
        }
        if (name.equals("xsna.azq0")) {
            sanitizeMultipartBody(getField(body, "c"), depth + 1);
            return;
        }
        Object inner = getField(body, "c");
        if (inner != null && inner != body) {
            String innerName = inner.getClass().getName();
            if (innerName.equals("okhttp3.n") || innerName.startsWith("xsna.")) {
                sanitizeMultipartBody(inner, depth + 1);
            }
        }
    }

    private static String shortenContentDisposition(String value) {
        String marker = "filename=\"";
        int idx = value.indexOf(marker);
        if (idx < 0) return null;
        int start = idx + marker.length();
        int end = value.indexOf('"', start);
        if (end < 0) return null;
        String filename = value.substring(start, end);
        // VK's frontend handles normal filenames; only very long URL-encoded names (Cyrillic
        // names expand ~6x) trigger no_file. Leave shorter names untouched to avoid changing
        // requests that already work.
        if (filename.length() <= 96) return null;
        String safe = makeSafeFilename(filename);
        if (safe.equals(filename)) return null;
        return value.substring(0, start) + safe + value.substring(end);
    }

    private static String makeSafeFilename(String encoded) {
        String ext = "";
        String stem = encoded;
        int dot = encoded.lastIndexOf('.');
        if (dot > 0 && dot < encoded.length() - 1) {
            String rawExt = encoded.substring(dot + 1);
            if (rawExt.length() <= 10) {
                boolean ok = true;
                for (int i = 0; i < rawExt.length(); i++) {
                    char c = rawExt.charAt(i);
                    if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'))) {
                        ok = false;
                        break;
                    }
                }
                if (ok) {
                    ext = rawExt.toLowerCase(java.util.Locale.ROOT);
                    stem = encoded.substring(0, dot);
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < stem.length() && sb.length() < 20; i++) {
            char c = stem.charAt(i);
            if (c == '%' && i + 2 < stem.length()
                    && isHex(stem.charAt(i + 1)) && isHex(stem.charAt(i + 2))) {
                i += 2; // skip percent-encoded non-ASCII byte
                continue;
            }
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_') {
                sb.append(c);
            } else if (c == '+' || c == ' ') {
                sb.append('_');
            }
        }
        String stemSafe = sb.toString();
        while (stemSafe.startsWith("_") || stemSafe.startsWith("-")) {
            stemSafe = stemSafe.substring(1);
        }
        while (stemSafe.endsWith("_") || stemSafe.endsWith("-")) {
            stemSafe = stemSafe.substring(0, stemSafe.length() - 1);
        }
        if (stemSafe.isEmpty()) stemSafe = "file";
        int maxStem = 28 - (ext.isEmpty() ? 0 : ext.length() + 1);
        if (maxStem < 4) maxStem = 4;
        if (stemSafe.length() > maxStem) stemSafe = stemSafe.substring(0, maxStem);
        return ext.isEmpty() ? stemSafe : stemSafe + "." + ext;
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static long getBodyContentLength(Object request) {
        try {
            Object body = getField(request, "d");
            if (body != null) {
                Object len = body.getClass().getMethod("contentLength").invoke(body);
                if (len instanceof Long) return (Long) len;
            }
        } catch (Throwable ignored) {
        }
        return -1L;
    }

    private static boolean isUploadRequest(Object request) {
        try {
            Object body = getField(request, "d");
            if (isUploadBody(body, 0)) return true;
        } catch (Throwable ignored) {
        }
        try {
            Object urlObj = getField(request, "a");
            if (urlObj != null) {
                String url = urlObj.toString();
                URI uri = new URI(url);
                String host = uri.getHost();
                if (host != null) {
                    host = host.toLowerCase();
                    if (host.startsWith("pu.") || host.startsWith("upload.") || host.contains(".upload.")) {
                        return true;
                    }
                    // Never treat API method calls like /method/docs.getUploadServer as file uploads.
                    String path = uri.getPath();
                    if (path != null && !path.startsWith("/method/")
                            && path.toLowerCase().contains("upload") && host.endsWith("vk.com")) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isUploadBody(Object body, int depth) {
        if (body == null || depth > 5) return false;
        String className = body.getClass().getName();
        if (className.equals("xsna.p661")
                || className.equals("xsna.vhx")
                || className.equals("xsna.wgx")
                || className.equals("xsna.azq0")
                || className.equals("xsna.vpt0$a")) {
            // azq0 is a progress-reporting wrapper around an inner RequestBody (field c).
            if (className.equals("xsna.azq0")) {
                Object inner = getField(body, "c");
                if (inner != null) return isUploadBody(inner, depth + 1);
            }
            return true;
        }
        if (className.equals("okhttp3.n")) {
            Object parts = getField(body, "d");
            if (parts instanceof Iterable) {
                for (Object part : (Iterable<?>) parts) {
                    if (part == null) continue;
                    Object partBody = getField(part, "b");
                    if (partBody == null) partBody = getField(part, "a");
                    if (isUploadBody(partBody, depth + 1)) return true;
                }
            }
        }
        // Unknown wrapper with an inner RequestBody field c
        Object inner = getField(body, "c");
        if (inner != null && inner != body) {
            String innerName = inner.getClass().getName();
            if (innerName.startsWith("xsna.") || innerName.equals("okhttp3.n")) {
                return isUploadBody(inner, depth + 1);
            }
        }
        return false;
    }

    private static void forceHttp11(Object client) {
        try {
            Class<?> protocolClass = Class.forName("okhttp3.Protocol");
            Object http11 = protocolClass.getField("HTTP_1_1").get(null);
            List<Object> protocols = Collections.singletonList(http11);
            Field t = findField(client.getClass(), "t");
            if (t == null) return;
            t.setAccessible(true);
            Object current = t.get(client);
            if (current instanceof List) {
                List<?> list = (List<?>) current;
                if (list.size() == 1 && list.get(0) == http11) return;
            }
            t.set(client, protocols);
        } catch (Throwable ignored) {
        }
    }

    private static Field findField(Class<?> clazz, String name) {
        Class<?> current = clazz;
        while (current != null) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * Called from VK's HttpExecutorInterceptor (xsna.us20). Returns true for upload requests so
     * the interceptor falls back to OkHttp (chain.proceed) instead of routing them through
     * Knet/Cronet (Cronet HTTP/2 upload path hangs on some networks).
     */
    public static boolean shouldBypassHttpExecutor(Object chain) {
        try {
            if (chain == null) return false;
            Object request = null;
            try {
                request = Class.forName("okhttp3.Interceptor$a")
                        .getMethod("request")
                        .invoke(chain);
            } catch (Throwable ignored) {
                try {
                    request = chain.getClass().getMethod("request").invoke(chain);
                } catch (Throwable ignored2) {
                }
            }
            if (request == null) return false;
            return isUploadRequest(request);
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private static OutputStream obtainOutputStream(Object sink) throws Exception {
        Method w4;
        try {
            w4 = sink.getClass().getMethod("w4");
        } catch (NoSuchMethodException e) {
            w4 = Class.forName("xsna.sga").getMethod("w4");
        }
        w4.setAccessible(true);
        Object result = w4.invoke(sink);
        if (!(result instanceof OutputStream)) {
            throw new IOException("Sink.w4() did not return OutputStream");
        }
        return (OutputStream) result;
    }

    private static void reportProgress(Object callback, int current, int total, boolean done) {
        if (callback == null) return;
        try {
            Field taskField = callback.getClass().getDeclaredField("a");
            taskField.setAccessible(true);
            Object task = taskField.get(callback);
            if (task == null) return;
            Method c0 = task.getClass().getMethod("c0", int.class, int.class, boolean.class);
            c0.setAccessible(true);
            c0.invoke(task, current, total, done);
        } catch (Throwable ignored) {
        }
    }

    private static Context getAppContext() {
        try {
            Class<?> ys3 = Class.forName("xsna.ys3");
            Field a = ys3.getDeclaredField("a");
            a.setAccessible(true);
            Object ctx = a.get(null);
            if (ctx instanceof Context) return (Context) ctx;
        } catch (Throwable ignored) {
        }
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object app = activityThread.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {
        }
        try {
            Class<?> appGlobals = Class.forName("android.app.AppGlobals");
            Object app = appGlobals.getMethod("getInitialApplication").invoke(null);
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Uri parseUri(String value) {
        Uri uri = Uri.parse(value);
        if (uri.getScheme() == null && value.startsWith("/")) {
            return Uri.fromFile(new File(value));
        }
        return uri;
    }

    private static long resolveUriSize(Context context, Uri uri, boolean allowCount) {
        if (uri == null) return -1L;
        try {
            if ("file".equals(uri.getScheme())) {
                File f = new File(uri.getPath());
                if (f.exists()) return f.length();
            }
        } catch (Throwable ignored) {
        }
        if (context == null) return -1L;
        ContentResolver resolver = context.getContentResolver();

        AssetFileDescriptor afd = null;
        try {
            afd = resolver.openAssetFileDescriptor(uri, "r");
            if (afd != null) {
                long len = afd.getLength();
                if (len >= 0) return len;
                try {
                    ParcelFileDescriptor pfd = afd.getParcelFileDescriptor();
                    if (pfd != null) {
                        long stat = pfd.getStatSize();
                        if (stat >= 0) return stat;
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(afd);
        }

        long query = queryOpenableSize(resolver, uri);
        if (query >= 0) return query;

        try {
            File f = new File(uri.getPath());
            if (f.exists()) return f.length();
        } catch (Throwable ignored) {
        }

        if (allowCount) {
            return countUriBytes(context, uri);
        }
        return -1L;
    }

    private static long queryOpenableSize(ContentResolver resolver, Uri uri) {
        Cursor cursor = null;
        try {
            cursor = resolver.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (index >= 0 && !cursor.isNull(index)) {
                    long value = cursor.getLong(index);
                    if (value >= 0) return value;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(cursor);
        }
        return -1L;
    }

    private static long countUriBytes(Context context, Uri uri) {
        InputStream in = null;
        AssetFileDescriptor afd = null;
        try {
            try {
                afd = context.getContentResolver().openAssetFileDescriptor(uri, "r");
            } catch (Throwable ignored) {
            }
            if (afd != null) {
                in = afd.createInputStream();
            } else {
                in = context.getContentResolver().openInputStream(uri);
            }
            if (in == null) return -1L;
            byte[] buffer = new byte[BUFFER_SIZE];
            long total = 0L;
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (read > 0) total += read;
            }
            return total;
        } catch (Throwable ignored) {
            return -1L;
        } finally {
            closeQuietly(in);
            closeQuietly(afd);
        }
    }

    private static Object getField(Object target, String name) {
        if (target == null) return null;
        try {
            Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long getLongField(Object target, String name) {
        Object value = getField(target, name);
        return value instanceof Long ? (Long) value : 0L;
    }

    private static IOException asIOException(String message, Throwable cause) {
        if (cause instanceof IOException) return (IOException) cause;
        IOException io = new IOException(message + ": " + cause);
        io.initCause(cause);
        return io;
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (Throwable ignored) {
        }
    }
}
