package ru.frutik.packguardian;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.channel.*;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.HttpChunkedInput;
import io.netty.handler.stream.ChunkedNioFile;
import io.netty.handler.stream.ChunkedWriteHandler;
import java.nio.channels.FileChannel;
import io.netty.util.concurrent.ImmediateEventExecutor;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Streams generated ZIP files over HTTP. Bearer tokens are never written to logs. */
final class PackHttpServer implements AutoCloseable {
    private static final Pattern PUBLIC_PATH = Pattern.compile("^/([a-f0-9]{40})\\.zip$");
    private static final Pattern PROTECTED_PATH = Pattern.compile("^/download/([a-f0-9]{64})/([a-f0-9]{40})\\.zip$");
    private static final Pattern RESUME = Pattern.compile("bytes=([0-9]{1,18})-");
    private static final int BUFFER_SIZE = 32 * 1024;

    record ProbeResult(long bytes, int entries, String sha1) {}

    private final Channel server;
    private final EventLoopGroup loops;
    private final ChannelGroup channels = new DefaultChannelGroup(ImmediateEventExecutor.INSTANCE, true);
    private final long writeIdleNanos;
    private final Path generated;
    private final PackSecurity security;
    private final String mountPath;
    private final Logger logger;

    PackHttpServer(String host, int port, Path generated, PackSecurity security,
                   String mountPath, Logger logger) throws IOException {
        this(host, port, generated, security, mountPath, logger, 30);
    }

    PackHttpServer(String host, int port, Path generated, PackSecurity security,
                   String mountPath, Logger logger, int writeIdleSeconds) throws IOException {
        this.generated = generated;
        this.security = security;
        this.mountPath = normalizeBasePath(mountPath);
        this.logger = logger;
        writeIdleNanos = TimeUnit.SECONDS.toNanos(Math.max(1, writeIdleSeconds));
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "PackGuardian-HTTP");
            thread.setDaemon(true);
            return thread;
        };
        loops = new MultiThreadIoEventLoopGroup(2, factory, NioIoHandler.newFactory());
        try {
            ChannelFuture bind = new ServerBootstrap().group(loops).channel(NioServerSocketChannel.class)
                    .option(ChannelOption.SO_BACKLOG, 128)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override protected void initChannel(SocketChannel channel) {
                            channels.add(channel);
                            channel.pipeline().addLast(new ProtocolCheck(), new HttpServerCodec(), new ChunkedWriteHandler(), new Download());
                        }
                    }).bind(host, port).awaitUninterruptibly();
            if (!bind.isSuccess()) throw new IOException("Pack HTTP bind failed", bind.cause());
            server = bind.channel();
        } catch (IOException | RuntimeException | Error failure) {
            channels.close();
            loops.shutdownGracefully(0, 2, TimeUnit.SECONDS);
            throw failure;
        }
    }


    /** Accepts only simple URL path segments so proxy mount paths cannot introduce ambiguous routing. */
    static String normalizeBasePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank() || rawPath.equals("/")) return "";
        String path = rawPath.replaceAll("/+$", "");
        if (!path.matches("/(?:[A-Za-z0-9._~-]+)(?:/[A-Za-z0-9._~-]+)*")) {
            throw new IllegalArgumentException("public-url path may contain only simple ASCII path segments");
        }
        for (String segment : path.substring(1).split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                throw new IllegalArgumentException("public-url path cannot contain . or .. segments");
            }
        }
        return path;
    }

    /** Classify proxy protocol mismatches without printing raw headers, paths or TLS data. */
    private final class ProtocolCheck extends ByteToMessageDecoder {
        @Override protected void decode(ChannelHandlerContext ctx, ByteBuf input, java.util.List<Object> out) {
            if (input.readableBytes() < 5) return;
            int pos = input.readerIndex();
            String hint = null;
            if (input.getUnsignedShort(pos) == 0x1603) {
                hint = "TLS on HTTP port. Set the internal target and health check to HTTP, keep public HTTPS.";
            } else if (input.getInt(pos) == 0x50524920) {
                hint = "HTTP/2 preface on HTTP/1.1 port. Use HTTP/1.1 for the internal target.";
            } else if (input.getInt(pos) == 0x50524f58 || input.getInt(pos) == 0x0d0a0d0a) {
                hint = "Unexpected connection prefix. Disable PROXY protocol for the HTTP target.";
            }
            if (hint == null) {
                // Removing this decoder forwards the full buffered request to HttpServerCodec.
                ctx.pipeline().remove(this);
                return;
            }
            InetSocketAddress peer = (InetSocketAddress) ctx.channel().remoteAddress();
            if (security.allowRemote(peer)) logger.warning("Pack HTTP from " + peer.getAddress().getHostAddress() + " " + hint);
            input.skipBytes(input.readableBytes());
            ctx.close();
        }
    }

    /** One request per connection, including HEAD. All mutable fields belong to its event loop. */
    private final class Download extends SimpleChannelInboundHandler<HttpObject> {
        private PackSecurity.Permit permit;
        private ScheduledFuture<?> deadline;
        private String method = "request", path = "/<unknown>", remote = "unknown", tag = "";
        private boolean handled, writing, finished;
        private io.netty.handler.codec.http.HttpRequest pending;
        private long size, bytes, offset, start, lastWrite;
        private String stopped;

        @Override public void channelActive(ChannelHandlerContext ctx) {
            InetSocketAddress peer = (InetSocketAddress) ctx.channel().remoteAddress();
            remote = peer.getAddress().getHostAddress();
            deadline = ctx.executor().schedule(() -> ctx.close(), 10, TimeUnit.SECONDS);
        }

        @Override protected void channelRead0(ChannelHandlerContext ctx, HttpObject msg) {
            if (handled) return;
            if (msg instanceof io.netty.handler.codec.http.HttpRequest request) {
                if (!security.allowRemote((InetSocketAddress) ctx.channel().remoteAddress())) {
                    reject(ctx, 429, "per-IP request limit reached");
                    return;
                }
                if (pending != null || !request.decoderResult().isSuccess()) {
                    reject(ctx, 400, "malformed HTTP request headers");
                    return;
                }
                if (HttpUtil.getContentLength(request, 0) != 0) {
                    reject(ctx, 400, "unexpected Content-Length on pack request");
                    return;
                }
                var encodings = request.headers().getAll(HttpHeaderNames.TRANSFER_ENCODING);
                if (!encodings.isEmpty() && (encodings.size() != 1 || !"chunked".equalsIgnoreCase(encodings.get(0)))) {
                    reject(ctx, 400, "unsupported Transfer-Encoding");
                    return;
                }
                pending = request;
            }
            // HttpServerCodec emits LastHttpContent even for ordinary bodyless GETs.
            // A proxy may frame the same empty message with a terminating zero chunk.
            if (!(msg instanceof HttpContent part)) return;
            if (pending == null || !part.decoderResult().isSuccess() || part.content().isReadable()) {
                reject(ctx, 400, "unexpected body or malformed HTTP content");
                return;
            }
            if (!(part instanceof LastHttpContent last)) return;
            if (!last.trailingHeaders().isEmpty()) {
                reject(ctx, 400, "unexpected HTTP trailers");
                return;
            }
            handled = true;
            ctx.channel().config().setAutoRead(false);
            var request = pending;
            pending = null;
            boolean get = request.method().equals(io.netty.handler.codec.http.HttpMethod.GET);
            if (!get && !request.method().equals(io.netty.handler.codec.http.HttpMethod.HEAD)) {
                respond(ctx, 405, "unsupported method");
                return;
            }
            method = get ? "GET" : "HEAD";
            String raw = request.uri();
            int query = raw.indexOf('?');
            if (query >= 0) raw = raw.substring(0, query);
            path = diagnosticPath(raw);
            String relative = relativePath(raw);
            if (relative == null) {
                respond(ctx, 404, "outside configured URL path");
                return;
            }
            if (relative.equals("/healthz")) {
                var response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
                headers(response, 0);
                ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
                return;
            }
            Matcher matcher = (security.enabled() ? PROTECTED_PATH : PUBLIC_PATH).matcher(relative);
            if (!matcher.matches()) {
                respond(ctx, 404, "route not found");
                return;
            }
            String hash = matcher.group(security.enabled() ? 2 : 1);
            if (security.enabled()) {
                try {
                    permit = security.enter(matcher.group(1), hash, get, () -> ctx.executor().execute(() -> {
                        if (!finished) {
                            stopped = "REVOKED";
                            ctx.close();
                        }
                    }));
                    if (permit != null) tag = permit.tag();
                } catch (PackSecurity.AccessDenied denied) {
                    respond(ctx, denied.reason == PackSecurity.Deny.BUSY ? 429 : 404,
                            "protected URL denied: " + denied.reason.name().toLowerCase(java.util.Locale.ROOT));
                    return;
                }
            }
            Path file = generated.resolve(hash + ".zip");
            try {
                size = Files.size(file);
            } catch (IOException e) {
                respond(ctx, 404, "generated ZIP unavailable");
                return;
            }
            if (size <= 0 || !Files.isRegularFile(file)) {
                respond(ctx, 500, "generated ZIP is empty or not a regular file");
                return;
            }
            String etag = "\"" + hash + "\"";
            String range = request.headers().get(HttpHeaderNames.RANGE);
            String validator = request.headers().get(HttpHeaderNames.IF_RANGE);
            // Only serve an open-ended range. Other range forms fall back to a normal full GET.
            Matcher resume = RESUME.matcher(range == null ? "" : range);
            boolean partial = get && resume.matches() && (validator == null || validator.equals(etag));
            if (partial) {
                offset = Long.parseLong(resume.group(1));
                if (offset >= size) {
                    respond(ctx, 416, "unsatisfiable offset");
                    return;
                }
            }
            var status = partial ? HttpResponseStatus.PARTIAL_CONTENT : HttpResponseStatus.OK;
            var response = get ? new DefaultHttpResponse(HttpVersion.HTTP_1_1, status)
                    : new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status);
            headers(response, size - offset);
            if (partial) response.headers().set(HttpHeaderNames.CONTENT_RANGE,
                    "bytes " + offset + "-" + (size - 1) + "/" + size);
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/zip")
                    .set(HttpHeaderNames.ACCEPT_RANGES, "bytes")
                    .set(HttpHeaderNames.ETAG, etag)
                    .set(HttpHeaderNames.CONTENT_DISPOSITION, "attachment; filename=pack.zip");
            if (!get) {
                ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
                log(Level.FINE, "200 headers sent bytes=" + size);
                return;
            }

            // Stream bounded chunks under Netty backpressure. Keep Content-Length for vanilla.
            ChunkedNioFile chunks;
            try {
                FileChannel channel = FileChannel.open(file);
                try {
                    chunks = new ChunkedNioFile(channel, offset, size - offset, BUFFER_SIZE);
                } catch (Exception failure) {
                    channel.close();
                    throw failure;
                }
            } catch (IOException failure) {
                respond(ctx, 404, "cannot open generated ZIP");
                return;
            }
            writing = true;
            start = lastWrite = System.nanoTime();
            deadline.cancel(false);
            deadline = ctx.executor().schedule(() -> checkWriter(ctx), writeIdleNanos, TimeUnit.NANOSECONDS);
            log(Level.INFO, "START size=" + size + " offset=" + offset);
            // Netty streams the file to a nonblocking socket. The progressive promise reports real
            // writes to the local socket, not reads from disk or an estimate of client-side receipt.
            ChannelProgressivePromise progress = ctx.newProgressivePromise();
            progress.addListener(new ChannelProgressiveFutureListener() {
                @Override public void operationProgressed(ChannelProgressiveFuture f, long sent, long total) {
                    if (sent > bytes && !finished) {
                        bytes = sent;
                        lastWrite = System.nanoTime();
                        if (permit != null) permit.progress(offset + sent);
                    }
                }
                @Override public void operationComplete(ChannelProgressiveFuture f) {
                    boolean complete = f.isSuccess() && chunks.progress() == size - offset;
                    if (complete) {
                        bytes = size - offset;
                        if (permit != null) permit.progress(size);
                    }
                    finish(complete, f.cause());
                    ctx.close();
                }
            });
            ctx.write(response).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
            ctx.writeAndFlush(new HttpChunkedInput(chunks), progress);
        }

        private void checkWriter(ChannelHandlerContext ctx) {
            if (finished) return;
            long remaining = writeIdleNanos - (System.nanoTime() - lastWrite);
            if (remaining > 0) {
                deadline = ctx.executor().schedule(() -> checkWriter(ctx), remaining, TimeUnit.NANOSECONDS);
                return;
            }
            stopped = "WRITE_STALL";
            if (permit != null) permit.stalled();
            ctx.close();
        }

        private void finish(boolean success, Throwable failure) {
            if (finished) return;
            finished = true;
            if (deadline != null) deadline.cancel(false);
            if (permit != null) {
                if (success) permit.completed();
                permit.close();
            }
            if (!writing) return;
            long now = System.nanoTime();
            String outcome = success ? (offset == 0 ? "200" : "206") : stopped != null ? stopped
                    : errorCode(failure);
            log(success || "REVOKED".equals(stopped) ? Level.INFO : Level.WARNING,
                    outcome + " bytes=" + bytes + "/" + (size - offset) + " offset=" + offset
                    + " elapsedMs=" + TimeUnit.NANOSECONDS.toMillis(now - start)
                    + " writeIdleMs=" + TimeUnit.NANOSECONDS.toMillis(now - lastWrite));
        }

        private void reject(ChannelHandlerContext ctx, int code, String reason) {
            handled = true;
            ctx.channel().config().setAutoRead(false);
            respond(ctx, code, reason);
        }

        private void respond(ChannelHandlerContext ctx, int code, String reason) {
            var response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(code));
            headers(response, 0);
            if (code == 416) response.headers().set(HttpHeaderNames.CONTENT_RANGE, "bytes */" + size);
            if (code == 405) response.headers().set(HttpHeaderNames.ALLOW, "GET, HEAD");
            ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
            log(code == 404 && !reason.startsWith("protected") && permit == null ? Level.FINE : Level.WARNING,
                    code + " " + reason);
        }

        private void log(Level level, String detail) {
            logger.log(level, "Pack HTTP " + method + " " + path + " -> " + detail + " from " + remote + tag);
        }

        @Override public void channelInactive(ChannelHandlerContext ctx) { finish(false, null); }

        @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            if (!writing) log(Level.WARNING, "request failed " + cause.getClass().getSimpleName());
            finish(false, cause);
            ctx.close();
        }

        private String errorCode(Throwable error) {
            if (error == null) return "DISCONNECTED";
            // Only classify known socket messages. Raw exception text may include a private URL.
            for (Throwable t = error; t != null; t = t.getCause()) {
                String detail = String.valueOf(t.getMessage()).toLowerCase(java.util.Locale.ROOT);
                if (detail.contains("connection reset") || detail.contains("forcibly closed")
                        || detail.contains("принудительно разорвал")) return "CONNECTION_RESET";
                if (detail.contains("broken pipe")) return "BROKEN_PIPE";
            }
            return error.getClass().getSimpleName();
        }
    }

    private static void headers(io.netty.handler.codec.http.HttpResponse response, long length) {
        response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE)
                .set(HttpHeaderNames.CACHE_CONTROL, "private, no-store")
                .set("X-Content-Type-Options", "nosniff")
                .set("Referrer-Policy", "no-referrer");
        HttpUtil.setContentLength(response, length);
    }

    private String relativePath(String requestPath) {
        if (mountPath.isEmpty()) return requestPath;
        if (requestPath.equals(mountPath)) return "/";
        if (!requestPath.startsWith(mountPath + "/")) return null;
        return requestPath.substring(mountPath.length());
    }

    private String diagnosticPath(String requestPath) {
        String relative = relativePath(requestPath);
        if (relative == null) {
            Matcher elsewhere = PROTECTED_PATH.matcher(requestPath);
            if (elsewhere.matches()) return "/download/<token>/" + elsewhere.group(2) + ".zip (wrong mount prefix)";
            return mountPath + "/<outside-mount>";
        }
        Matcher protectedMatch = PROTECTED_PATH.matcher(relative);
        if (protectedMatch.matches()) return mountPath + "/download/<token>/" + protectedMatch.group(2) + ".zip";
        Matcher publicMatch = PUBLIC_PATH.matcher(relative);
        if (publicMatch.matches()) return mountPath + "/" + publicMatch.group(1) + ".zip";
        return mountPath + "/<unmatched-path>";
    }

    int port() { return ((InetSocketAddress) server.localAddress()).getPort(); }

    /** Verifies the real local HTTP route, auth token, headers, byte count, SHA-1, and ZIP contents. */
    ProbeResult probe(String hash, Path file) throws Exception {
        if (!hash.matches("[0-9a-f]{40}")) throw new IOException("Current pack has an invalid SHA-1 value");
        if (!Files.isRegularFile(file)) throw new IOException("Generated ZIP is missing: " + file.getFileName());
        long expectedBytes = Files.size(file);
        UUID owner = UUID.randomUUID();
        String localBase = localBaseUrl();
        String packUrl = localBase + "/" + hash + ".zip";
        String url = security.issue(packUrl, hash, owner);
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            HttpRequest headRequest = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(15)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
            HttpResponse<Void> head = client.send(headRequest, HttpResponse.BodyHandlers.discarding());
            if (head.statusCode() != 200) throw new IOException("Local HTTP HEAD returned " + head.statusCode());
            String headLength = head.headers().firstValue("Content-Length").orElse("");
            if (!Long.toString(expectedBytes).equals(headLength)) {
                throw new IOException("Local HTTP HEAD Content-Length mismatch: expected " + expectedBytes + ", got " + headLength);
            }
            String headType = head.headers().firstValue("Content-Type").orElse("");
            if (!headType.toLowerCase(java.util.Locale.ROOT).startsWith("application/zip")) {
                throw new IOException("Local HTTP HEAD Content-Type is not application/zip: " + headType);
            }

            HttpRequest getRequest = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(2)).GET().build();
            HttpResponse<InputStream> get = client.send(getRequest, HttpResponse.BodyHandlers.ofInputStream());
            if (get.statusCode() != 200) {
                try (InputStream ignored = get.body()) { /* release the response stream */ }
                throw new IOException("Local HTTP GET returned " + get.statusCode());
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            long received = 0;
            try (InputStream in = get.body()) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    received += count;
                    if (received > expectedBytes) throw new IOException("Local HTTP GET returned more bytes than Content-Length");
                    digest.update(buffer, 0, count);
                }
            }
            String receivedHash = HexFormat.of().formatHex(digest.digest());
            if (received != expectedBytes) throw new IOException("Local HTTP GET byte count mismatch: expected " + expectedBytes + ", got " + received);
            if (!hash.equals(receivedHash)) throw new IOException("Local HTTP GET SHA-1 mismatch: expected " + hash + ", got " + receivedHash);

            int entries = verifyZip(file);
            return new ProbeResult(received, entries, receivedHash);
        } finally {
            security.revoke(owner);
        }
    }

    private String localBaseUrl() {
        InetSocketAddress address = (InetSocketAddress) server.localAddress();
        InetAddress bound = address.getAddress();
        String host;
        if (bound == null || bound.isAnyLocalAddress()) host = bound instanceof Inet6Address ? "[::1]" : "127.0.0.1";
        else host = bound instanceof Inet6Address ? "[" + bound.getHostAddress() + "]" : bound.getHostAddress();
        return "http://" + host + ":" + address.getPort() + mountPath;
    }

    private static int verifyZip(Path file) throws IOException {
        boolean hasMeta = false;
        boolean hasAssets = false;
        int entries = 0;
        try (ZipFile zip = new ZipFile(file.toFile())) {
            Enumeration<? extends ZipEntry> items = zip.entries();
            byte[] buffer = new byte[BUFFER_SIZE];
            while (items.hasMoreElements()) {
                ZipEntry entry = items.nextElement();
                entries++;
                String name = entry.getName();
                if (name.equals("pack.mcmeta")) hasMeta = true;
                if (name.startsWith("assets/")) hasAssets = true;
                if (!entry.isDirectory()) {
                    try (InputStream in = zip.getInputStream(entry)) {
                        while (in.read(buffer) != -1) { /* read to validate decompression and CRC */ }
                    }
                }
            }
        } catch (IOException e) {
            throw new IOException("Generated ZIP is unreadable or has a CRC error: " + e.getMessage(), e);
        }
        if (!hasMeta) throw new IOException("Generated ZIP is missing pack.mcmeta");
        if (!hasAssets) throw new IOException("Generated ZIP is missing assets/");
        return entries;
    }

    @Override public void close() {
        server.close().awaitUninterruptibly();
        channels.close();
        loops.shutdownGracefully(0, 2, TimeUnit.SECONDS);
    }
}
