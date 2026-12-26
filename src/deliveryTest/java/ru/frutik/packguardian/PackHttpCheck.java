package ru.frutik.packguardian;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.logging.Logger;

public final class PackHttpCheck {
    private static void require(boolean value) {
        if (!value) throw new AssertionError();
    }

    public static void main(String[] args) throws Exception {
        byte[] zip = new byte[2020259];
        new Random(123).nextBytes(zip);
        int offset = 527060;
        var directory = Files.createTempDirectory("guardian");
        var tmp = Files.write(directory.resolve("test"), zip);
        String hash = PackAssembler.sha1(tmp);
        var file = Files.move(tmp, directory.resolve(hash + ".zip"));
        var security = new PackSecurity(new PackSecurity.Settings(true, 600, 5, 2, 240, 100));
        var state = new PackDelivery(hash, zip.length, 1, true, System.nanoTime());
        require(state.id.equals(new PackDelivery(hash, zip.length, 1, true, 0).id));
        require(!state.id.equals(new PackDelivery(hash, zip.length, 2, true, 0).id));
        require(!state.id.equals(new PackDelivery(hash, zip.length, 1, true, 0, false).id));
        var owner = UUID.randomUUID();
        try (var server = new PackHttpServer("127.0.0.1", 0, directory, security, "", Logger.getAnonymousLogger());
             var client = HttpClient.newHttpClient()) {
            String address = "http://127.0.0.1:" + server.port() + "/" + hash + ".zip";
            URI uri = URI.create(security.issue(address, hash, owner, state.transfer));
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10));
            var data = HttpResponse.BodyHandlers.ofByteArray();
            var health = HttpRequest.newBuilder(uri.resolve("/healthz")).timeout(Duration.ofSeconds(5));
            require(client.send(health.build(), data).statusCode() == 200);
            require(client.send(health.method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), data).statusCode() == 200);
            require(client.send(health.uri(uri.resolve("/")).GET().build(), data).statusCode() == 404);
            var throughProxy = HttpRequest.newBuilder(uri).version(HttpClient.Version.HTTP_1_1)
                    .timeout(Duration.ofSeconds(5));
            var empty = HttpRequest.BodyPublishers.ofInputStream(java.io.InputStream::nullInputStream);
            var proxied = client.send(throughProxy.method("GET", empty).build(), data);
            require(proxied.statusCode() == 200 && Arrays.equals(zip, proxied.body()));
            var body = HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(new byte[]{1}));
            require(client.send(throughProxy.method("GET", body).build(), data).statusCode() == 400);
            require(client.send(throughProxy.method("GET", HttpRequest.BodyPublishers.ofString("x")).build(), data)
                    .statusCode() == 400);
            var full = client.send(request.build(), data);
            require(full.statusCode() == 200 && Arrays.equals(zip, full.body()));
            require(full.headers().firstValue("Accept-Ranges").orElseThrow().equals("bytes"));
            var partial = client.send(request.header("Range", "bytes=" + offset + "-")
                    .header("If-Range", "\"" + hash + "\"").build(), data);
            require(partial.statusCode() == 206);
            require(partial.headers().firstValue("Content-Range").orElseThrow().equals("bytes 527060-2020258/2020259"));
            require(Arrays.equals(zip, offset, zip.length, partial.body(), 0, partial.body().length));
            require(client.send(request.setHeader("If-Range", "\"different\"").build(), data).statusCode() == 200);
            require(client.send(request.setHeader("If-Range", "\"" + hash + "\"")
                    .setHeader("Range", "bytes=" + zip.length + "-").build(), data).statusCode() == 416);
            security.revoke(owner);
            require(client.send(request.setHeader("Range", "bytes=1-").build(), data).statusCode() == 404);
            require(!state.loaded());
            System.out.println("PASS health, empty chunked GET, body rejection, full GET, resume, validator, bounds, revoked token and cache identity");
        } finally {
            Files.delete(file);
            Files.delete(directory);
        }
    }
}
