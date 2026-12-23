package org.emrick.project;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Byte-for-byte check of what the programming server sends each unit, against replies captured
 * before the Wi-Fi fix (src/test/resources/golden, see its README). The units parse these bytes,
 * so they must never change.
 */
class GetHandlerGoldenTest {
    private static final Path GOLDEN = Paths.get("src", "test", "resources", "golden");
    private static final boolean UPDATE = "1".equals(System.getenv("EMRICK_GOLDEN_UPDATE"));

    @TempDir
    Path work;

    @TestFactory
    Stream<DynamicTest> repliesMatchTheGoldenFiles() throws IOException {
        List<DynamicTest> tests = new ArrayList<>();
        try (Stream<Path> shows = Files.list(GOLDEN)) {
            for (Path show : shows.filter(Files::isDirectory).sorted().toList()) {
                Path pkt = show.resolve("show.pkt");
                Path expectedDir = show.resolve("expected");
                assertTrue(Files.isRegularFile(pkt), "missing " + pkt);

                // Unpack the way runServer() does, then list the units in the export
                Path unpacked = work.resolve(show.getFileName().toString());
                Unzip.unzip(pkt.toString(), unpacked.toString() + "/");
                List<String> ids;
                try (Stream<Path> units = Files.list(unpacked)) {
                    ids = units.map(p -> p.getFileName().toString()).sorted().toList();
                }
                assertFalse(ids.isEmpty(), "no units in " + pkt);

                for (String id : ids) {
                    tests.add(DynamicTest.dynamicTest(show.getFileName() + " unit " + id,
                            () -> checkUnit(unpacked, expectedDir, id)));
                }
            }
        }
        return tests.stream();
    }

    private void checkUnit(Path unpacked, Path expectedDir, String id) throws Exception {
        List<Integer> completed = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 250);
        server.createContext("/", new GetHandler(unpacked.toString() + "/", completed::add));
        server.setExecutor(new ServerExecutor());
        server.start();
        try {
            FirmwareHttpClient.Reply r = FirmwareHttpClient.get(server.getAddress().getPort(), "/?id=" + id);
            assertEquals(200, r.status());
            assertEquals(String.valueOf(r.body().length), r.headers().get("content-length"),
                    "Content-Length must be the body's byte count");
            // the handler reports the unit after closing the reply, so the client can finish first
            long deadline = System.currentTimeMillis() + 2000;
            while (completed.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(List.of(Integer.parseInt(id)), List.copyOf(completed));

            Path expected = expectedDir.resolve(id + ".body");
            if (UPDATE) {
                Files.createDirectories(expectedDir);
                Files.write(expected, r.body());
            }
            assertTrue(Files.isRegularFile(expected), "no golden file " + expected);
            assertArrayEquals(Files.readAllBytes(expected), r.body(), "reply body for unit " + id);
        } finally {
            server.stop(0);
        }
    }
}
